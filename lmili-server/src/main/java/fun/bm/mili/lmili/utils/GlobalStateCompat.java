package fun.bm.mili.lmili.utils;

import ca.spottedleaf.concurrentutil.completable.Completable;
import io.papermc.paper.threadedregions.RegionizedServer;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * LMili 全局状态序列化兼容层 —— 为<b>服务器级共享状态</b>（记分板、主世界表等）
 * 提供统一的「在全局 tick 线程执行」语义，修复 Folia 对这些 API 的无条件禁用。
 *
 * <p><b>与 {@link WorldLifecycleCompat} 的差别</b>：后者面向「世界集合」这类
 * 可由任意 tick 线程内联的操作；本类的目标状态（NMS {@code Scoreboard} /
 * {@code ServerScoreboard}）被全局 tick 与各区域 tick 共同读写，
 * 因此只在<b>全局 tick 线程</b>内联，其余线程一律排队串行。</p>
 *
 * <p><b>两段式</b>：</p>
 * <ol>
 *   <li><b>全局 tick 线程内联</b>：直接执行原逻辑，无队列开销。</li>
 *   <li><b>其余线程串行</b>：经 {@link RegionizedServer#addTask(Runnable)} 提交到
 *       全局 tick 队列并<b>有界等待</b>，保证与全局 tick 及其自身之间的互斥。
 *       返回值与异常按原样传递。</li>
 * </ol>
 *
 * <p>超时（默认 10s，可用系统属性 {@code lmili.globalstate.syncTimeoutMs} 覆盖）时抛出
 * {@link IllegalStateException}，而非静默返回空值让调用方误判操作未生效——任务仍会被
 * 全局 tick 线程执行，结果只是未知。</p>
 */
public final class GlobalStateCompat {

    /** 跨线程全局状态操作的默认等待上限：操作本身极快，瓶颈只在排队。 */
    private static final long DEFAULT_TIMEOUT_MS = 10_000L;

    private static final long TIMEOUT_MS = Long.getLong("lmili.globalstate.syncTimeoutMs", DEFAULT_TIMEOUT_MS);

    private GlobalStateCompat() {}

    /**
     * 在全局 tick 线程上下文中执行带返回值的操作。
     *
     * @param action 原始操作（例如记分板的完整实现体）
     * @return 操作的原始返回值
     * @throws IllegalStateException 若在超时时间内未能取得结果
     */
    public static <T> T sync(final @NotNull Supplier<T> action) {
        if (RegionizedServer.isGlobalTickThread()) {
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
            throw new IllegalStateException("Interrupted while waiting for global state operation on the global tick thread", e);
        } catch (final Exception e) {
            throw new IllegalStateException("Timed out after " + TIMEOUT_MS + "ms waiting for global state operation on the global tick thread", e);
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
     * 在全局 tick 线程上下文中执行无返回值的操作。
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
        return "GlobalStateCompat{timeoutMs=" + TIMEOUT_MS + "}";
    }
}
