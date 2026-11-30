package fun.bm.mili.lmili.utils;

import ca.spottedleaf.moonrise.common.util.TickThread;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.portal.TeleportTransition;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * LMili 同步传送兼容层 —— 修复 Folia 对 {@code Entity#teleport} / {@code Player#teleport}
 * 的无条件禁用。
 *
 * <p><b>问题</b>：Folia 在 {@code CraftEntity#teleport0}、{@code CraftPlayer#teleport0}
 * 以及 NMS {@code Entity#teleport(TeleportTransition)} /
 * {@code ServerPlayer#teleport(TeleportTransition)} 开头直接
 * {@code throw new UnsupportedOperationException("Must use teleportAsync while in region threading")}。
 * 任何按 Paper/Bukkit 语义编写、调用同步 {@code teleport} 的插件都会立刻崩溃，
 * 而 {@code teleportAsync} 返回 {@code CompletableFuture}，无法直接替代同步调用点。</p>
 *
 * <p><b>策略</b>（两段式）：</p>
 * <ol>
 *   <li><b>属地内联</b>：当前线程同时是「实体属主 region」与「目标位置属主 region」
 *       的 tick 线程时，直接执行原版同步传送逻辑 —— 与 vanilla/Paper 行为完全一致，
 *       无跨 region 数据竞争。</li>
 *   <li><b>跨线程 / 跨 region</b>：把任务提交到实体自己的 {@code EntityScheduler}
 *       （保证在属主线程执行），改走 Folia 的 {@code teleportAsync} 通道
 *       （由它负责跨 region / 跨维度的实体迁移），随后<b>有界等待</b>完成，
 *       从而对调用方保持 Bukkit 的同步语义与布尔返回值。</li>
 * </ol>
 *
 * <p>超时（默认 5s）或调度失败时返回 {@code false}，与「传送未发生」的既有约定一致；
 * 不会无限阻塞调用线程。超时时间可通过系统属性
 * {@code lmili.teleport.syncTimeoutMs} 覆盖，便于在极端环境下诊断。</p>
 */
public final class TeleportCompat {

    /** 跨线程同步传送的默认等待上限。 */
    private static final long DEFAULT_TIMEOUT_MS = 5_000L;

    private static final long TIMEOUT_MS = Long.getLong("lmili.teleport.syncTimeoutMs", DEFAULT_TIMEOUT_MS);

    private TeleportCompat() {}

    /**
     * 执行同步语义的传送。
     *
     * @param entity     目标实体（NMS）
     * @param transition 已经构造好的传送描述（含目标世界/位置/相对标记/事件 cause）
     * @return 传送是否成功生效
     */
    public static boolean teleport(@NotNull final Entity entity, @NotNull final TeleportTransition transition) {
        if (canRunInline(entity, transition)) {
            // 属地内联：原版同步路径即为正确路径
            return entity.teleport(transition) != null;
        }
        return teleportOffThread(entity, transition);
    }

    /**
     * 判断能否在当前线程内联执行原版同步传送。
     *
     * <p>必须同时满足：当前线程拥有「源实体」与「目标位置」——否则会与目标 region 的
     * tick 产生数据竞争，必须改走异步迁移通道。</p>
     */
    public static boolean canRunInline(@NotNull final Entity entity, @NotNull final TeleportTransition transition) {
        if (!TickThread.isTickThreadFor(entity)) {
            return false;
        }
        final Level targetLevel = transition.newLevel();
        return targetLevel == null || TickThread.isTickThreadFor(targetLevel, transition.position());
    }

    /**
     * 跨线程路径：在实体属主 region 上通过 {@code teleportAsync} 完成迁移，有界等待结果。
     */
    private static boolean teleportOffThread(@NotNull final Entity entity, @NotNull final TeleportTransition transition) {
        final CompletableFuture<Boolean> result = new CompletableFuture<>();

        final CraftEntity bukkitEntity = entity.getBukkitEntity();
        if (bukkitEntity == null) {
            return false;
        }

        // 复用实体自身的调度器：run/retired 都保证在实体所属 region 的 tick 线程执行
        final boolean scheduled = bukkitEntity.taskScheduler.schedule(
            // run：teleportAsync 内部会再次校验属主线程
            (final Entity nms) -> {
                try {
                    final boolean accepted = nms.teleportAsync(
                        transition,
                        Entity.TELEPORT_FLAG_LOAD_CHUNK | Entity.TELEPORT_FLAG_TELEPORT_PASSENGERS,
                        (final Entity teleported) -> result.complete(Boolean.TRUE)
                    );
                    if (!accepted) {
                        result.complete(Boolean.FALSE);
                    }
                } catch (final Throwable t) {
                    result.complete(Boolean.FALSE);
                }
            },
            // retired：实体在任务执行前已被移除
            (final Entity retired) -> result.complete(Boolean.FALSE),
            1L
        );

        if (!scheduled) {
            return false;
        }

        try {
            return Boolean.TRUE.equals(result.get(TIMEOUT_MS, TimeUnit.MILLISECONDS));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (final TimeoutException e) {
            return false;
        } catch (final Exception e) {
            return false;
        }
    }

    /**
     * 供诊断使用：当前配置的下等待上限。
     */
    public static long timeoutMillis() {
        return TIMEOUT_MS;
    }

    /**
     * 供诊断使用：返回不可变的说明字符串。
     */
    @Nullable
    public static String describe() {
        return "TeleportCompat{timeoutMs=" + TIMEOUT_MS + "}";
    }
}
