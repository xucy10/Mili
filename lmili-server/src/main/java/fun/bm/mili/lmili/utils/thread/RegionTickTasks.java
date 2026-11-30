package fun.bm.mili.lmili.utils.thread;

import io.papermc.paper.threadedregions.RegionizedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.bukkit.craftbukkit.entity.CraftEntity;

/**
 * 把「必须在区块/实体属主 region tick 线程执行」的操作投递到正确的执行上下文。
 *
 * <p>背景：26.2 起 moonrise 对 {@code CraftWorld#unloadChunk0}、{@code CraftEntity#getHandle}
 * 等路径强制 {@code TickThread.ensureTickThread} 校验 —— 调用线程必须拥有目标区块的
 * region（{@code getCurrentRegion() != null}）。而 LMili 的全局 tick 队列（
 * {@code BukkitSchedulerBridge} 的 sync 语义）与协调器的 {@code HubTaskScheduler}
 * （独立虚拟线程）都不归属任何 region，在这些线程上直接做区块/实体状态访问会被拒绝
 * 并打印 ERROR + 完整栈。</p>
 *
 * <p>本类走 Folia/LMili 自己的区域任务队列（{@code queueOrExecuteTickTask}）：若当前线程
 * 已是属主线程则内联执行，否则排队到目标区块所属 region 的下一 tick 执行。</p>
 */
public final class RegionTickTasks {

    @FunctionalInterface
    public interface Dispatcher {
        void dispatch(ServerLevel level, int chunkX, int chunkZ, Runnable action);
    }

    /** 实体所属的区块坐标与所在维度（定位结果）。 */
    public record EntityChunkRef(ServerLevel level, int chunkX, int chunkZ) {}

    /**
     * 实体定位器（仅供单测替换；生产默认实现见 {@link #locate}）。
     *
     * <p>Minecraft 实体类无法在单测 JVM 中构造，因此把「实体 → 所属 chunk」这一步做成可注入，
     * 才能在无游戏运行时的环境下验证派发行为。</p>
     */
    @FunctionalInterface
    public interface EntityLocator {
        EntityChunkRef locate(org.bukkit.entity.Entity entity);
    }

    private static volatile Dispatcher dispatcher =
            (level, chunkX, chunkZ, action) ->
                    RegionizedServer.getInstance().taskQueue.queueOrExecuteTickTask(
                            level, chunkX, chunkZ, action);

    private static volatile EntityLocator locator = RegionTickTasks::locate;

    private RegionTickTasks() {}

    /**
     * 替换派发通道（仅供单测使用；生产永远走区域任务队列）。
     */
    public static void setDispatcher(final Dispatcher replacement) {
        dispatcher = replacement;
    }

    public static Dispatcher dispatcher() {
        return dispatcher;
    }

    /** 替换实体定位器（仅供单测使用；生产永远走 {@link #locate}）。 */
    public static void setLocator(final EntityLocator replacement) {
        locator = replacement;
    }

    public static EntityLocator locator() {
        return locator;
    }

    /**
     * 解析实体当前所属的区块。
     *
     * <p>只使用不受线程检查约束的 {@code CraftEntity#getHandleRaw()}（{@code getHandle()}
     * 在 moonrise 补丁下会强制属主线程校验，不能在这里用）。任何异常都返回 {@code null}，
     * 由调用方按「本轮跳过」处理。</p>
     */
    public static EntityChunkRef locate(final org.bukkit.entity.Entity entity) {
        try {
            if (!(entity instanceof CraftEntity craft)) return null;
            final Entity handle = craft.getHandleRaw();
            if (handle == null || !(handle.level() instanceof ServerLevel level)) return null;
            final BlockPos pos = handle.blockPosition();
            return new EntityChunkRef(level, pos.getX() >> 4, pos.getZ() >> 4);
        } catch (final Throwable t) {
            return null;
        }
    }

    /**
     * 把操作交给拥有该实体的 region tick 线程执行。
     *
     * @return true 表示已成功交付；false 表示定位不到归属，本轮已跳过（未执行任何操作）
     */
    public static boolean dispatch(final org.bukkit.entity.Entity entity, final Runnable action) {
        final EntityChunkRef ref;
        try {
            ref = locator.locate(entity);
        } catch (final Throwable t) {
            return false;
        }
        return ref != null && dispatch(ref.level(), ref.chunkX(), ref.chunkZ(), action);
    }

    /**
     * 把操作交给拥有该区块的 region tick 线程执行。
     *
     * <p>失败（调度设施不可用、region 已销毁等）时静默放弃本次操作 —— 调用方必须把
     * 这种情况视为「本轮跳过」，而不是回退到当前线程执行。</p>
     *
     * @return true 表示已成功交付；false 表示未交付（也未执行）
     */
    public static boolean dispatch(final ServerLevel level, final int chunkX, final int chunkZ,
                                  final Runnable action) {
        try {
            dispatcher.dispatch(level, chunkX, chunkZ, action);
            return true;
        } catch (final Throwable t) {
            // 尽力而为：拿不到属主线程上下文时不能冒险在错误线程执行区块/实体操作
            return false;
        }
    }
}
