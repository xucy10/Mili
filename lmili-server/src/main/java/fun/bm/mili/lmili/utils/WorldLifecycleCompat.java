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
 *   <li><b>tick 线程内联</b>：当前线程是任意 tick 线程（region 或全局）时直接执行原逻辑。
 *       不把任务排回全局队列再阻塞自己，避免「等一个不会轮转的线程」造成的死锁；
 *       同时保持 Paper 原有的同步语义。</li>
 *   <li><b>其余线程串行</b>：经 {@link RegionizedServer#addTask(Runnable)} 提交到
 *       <b>全局 tick 线程</b>执行并<b>有界等待</b>结果，从而保证世界的注册/注销与
 *       所有区域 tick 互斥（Folia 禁用的真正原因正是并发修改世界集合）。
 *       异步语义对调用方不可见，返回值与异常都按原样传递。</li>
 * </ol>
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
        if (ca.spottedleaf.moonrise.common.util.TickThread.isTickThread()) {
            return action.get();
        }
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
