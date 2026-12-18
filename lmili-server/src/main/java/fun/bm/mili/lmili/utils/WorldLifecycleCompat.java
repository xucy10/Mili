package fun.bm.mili.lmili.utils;

import ca.spottedleaf.concurrentutil.completable.Completable;
import io.papermc.paper.threadedregions.RegionizedServer;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * LMili 世界生命周期兼容层 —— 修复 Folia 对 {@code CraftServer#createWorld} /
 * {@code CraftServer#unloadWorld} 的无条件禁用。
 *
 * <p><b>问题</b>：Folia 在这两个方法开头直接 {@code throw new UnsupportedOperationException()}
 * （注释为 "not implemented properly yet"），而完整实现就留在下方。任何按 Paper/Bukkit
 * 语义编写、在运行期创建或卸载世界的插件都会立刻崩溃，即便只是生成一张副本地图或
 * 做世界池轮换。</p>
 *
 * <p><b>策略</b>（与 {@link TeleportCompat} 同构的两段式）：</p>
 * <ol>
 *   <li><b>无区域上下文的 tick 线程内联</b>：即全局 tick 线程（以及启动期主线程），此时
 *       {@code currentTickingRegion} 为空，直接执行原逻辑，保持 Paper 原有的同步语义。</li>
 *   <li><b>其余线程串行</b>：经 {@link RegionizedServer#addTask(Runnable)} 提交到
 *       <b>全局 tick 线程</b>执行并<b>有界等待</b>结果，从而保证世界的注册/注销与
 *       所有区域 tick 互斥（Folia 禁用的真正原因正是并发修改世界集合）。
 *       异步语义对调用方不可见，返回值与异常都按原样传递。</li>
 * </ol>
 *
 * <p><b>为什么持有 region 的 tick 线程也必须走队列</b>：这类线程的
 * {@code currentTickingRegion} 指向的是「另一个世界」。创建世界时新等级尚未注册任何 region，
 * moonrise 的 {@code ChunkHolderManager#getCurrentRegionData()} 会拿线程当前的 region 与目标
 * 世界做校验，不匹配就抛 {@code IllegalStateException: World check failed}——内联必然踩中。
 * 关闭流程的 shutdown 线程仍保持内联，其 region 就是正在关闭的那个世界。</p>
 *
 * <p>超时（默认 60s，可用系统属性 {@code lmili.world.syncTimeoutMs} 覆盖）时抛出
 * {@link IllegalStateException}，而不是静默返回 {@code null}/{@code false} 让插件误判
 * 「世界没创建成功」——因为任务仍会被全局 tick 线程执行，结果只是未知。</p>
 */
public final class WorldLifecycleCompat {

    /** 跨线程世界创建/卸载的默认等待上限：保存大世界可能耗时较长，故给足余量。 */
    private static final long DEFAULT_TIMEOUT_MS = 60_000L;

    private static final long TIMEOUT_MS = Long.getLong("lmili.world.syncTimeoutMs", DEFAULT_TIMEOUT_MS);

    private WorldLifecycleCompat() {}

    /**
     * 在正确的线程上下文中执行带返回值的世界操作。
     *
     * @param action 原始世界操作（例如 {@code CraftServer#createWorld} 的完整实现体）
     * @return 操作的原始返回值
     * @throws IllegalStateException 若在超时时间内未能取得结果
     */
    public static <T> T sync(final @NotNull Supplier<T> action) {
        // Mili start - region 线程不得内联：其 currentTickingRegion 属于另一个世界，
        // 会让新世界初始化时的 moonrise 世界校验失败（World check failed）。
        if (ca.spottedleaf.moonrise.common.util.TickThread.isTickThread()
                && (io.papermc.paper.threadedregions.TickRegionScheduler.getCurrentRegion() == null
                    || ca.spottedleaf.moonrise.common.util.TickThread.isShutdownThread())) {
            return action.get();
        }
        // Mili end
        final AtomicReference<T> result = new AtomicReference<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final Completable<Void> task = Completable.suppliedAsync(() -> {
            try {
                result.set(action.get());
            } catch (final Throwable t) {
                error.set(t);
            }
            return null;
        }, RegionizedServer.getInstance()::addTask);

        try {
            task.toFuture().get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for world operation on the global tick thread", e);
        } catch (final Exception e) {
            throw new IllegalStateException("Timed out after " + TIMEOUT_MS + "ms waiting for world operation on the global tick thread", e);
        }

        final Throwable t = error.get();
        if (t != null) {
            if (t instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (t instanceof Error error1) {
                throw error1;
            }
            throw new RuntimeException(t);
        }
        return result.get();
    }

    /**
     * 在正确的线程上下文中执行无返回值的世界操作。
     */
    public static void syncRun(final @NotNull Runnable action) {
        sync(() -> {
            action.run();
            return null;
        });
    }

    /**
     * 供诊断使用：当前配置的等待上限。
     */
    public static long timeoutMillis() {
        return TIMEOUT_MS;
    }

    /**
     * 供诊断使用：返回不可变的说明字符串。
     */
    public static @NotNull String describe() {
        return "WorldLifecycleCompat{timeoutMs=" + TIMEOUT_MS + "}";
    }
}
