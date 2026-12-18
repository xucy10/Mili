package fun.bm.mili.api;

import org.bukkit.World;
import org.jetbrains.annotations.NotNull;

import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 面向插件的区块调度门面（Mili start - fix：统一管理的开放能力之一）。
 *
 * <p>语义与 {@link Scheduler#runAt} 对齐，但参数是明确的 {@link World} 与区块坐标，
 * 任务会在目标区块所属区域的 tick 上下文执行，因此可以直接读写该区域的世界状态。
 * 实现不引入任何插件侧线程：任务要么落在区域 tick 线程，要么被拒绝，调用方永远不会
 * 拿到线程或队列引用。</p>
 *
 * <h2>隔离约定</h2>
 * <p>每次提交都必须能被归因到一个已注册且允许调度的插件身份，并消耗该身份的并发、
 * 在途与提交预算额度；超出即被拒绝（抛出 {@code SecurityException}），绝不排队等待。
 * 任务体内不得同步等待其他区域的计算结果，跨区域访问请使用既有的挂起语义。</p>
 *
 * <h2>Noop</h2>
 * <p>{@link #NOOP} 用于调度器未就绪或世界未注册的场景：所有方法静默丢弃请求，
 * 不抛异常。调用方应以 {@link Mili#isSupported()} 与 {@link Scheduler#version()}
 * 判断可用性，不要把静默丢弃误认为执行成功。</p>
 */
public interface BlockScheduler {

    /**
     * 静默丢弃的占位实现。提交被丢弃时不抛异常、不返回句柄（可取消变体返回
     * {@link CancellableTask#NONE}，同步变体返回失败结果）。
     */
    BlockScheduler NOOP = new BlockScheduler() {
        @Override
        public void runAt(@NotNull final World world, final int chunkX, final int chunkZ,
                          @NotNull final Consumer<BlockTaskContext> task) {
        }

        @Override
        public @NotNull CancellableTask runAtCancellable(@NotNull final World world, final int chunkX, final int chunkZ,
                                                         @NotNull final Consumer<BlockTaskContext> task) {
            runAt(world, chunkX, chunkZ, task);
            return CancellableTask.NONE;
        }

        @Override
        public <T> @NotNull SyncTaskResult<T> runAtSync(@NotNull final World world, final int chunkX, final int chunkZ,
                                                        @NotNull final Supplier<T> task) {
            return SyncTaskResult.failure("block scheduler unavailable (noop)");
        }
    };

    /**
     * 在指定区块所属区域执行一次任务。
     *
     * @param world  目标世界（必须已注册）
     * @param chunkX 区块 X
     * @param chunkZ 区块 Z
     * @param task   任务体；收到只读上下文
     * @throws org.bukkit.SecurityException 身份不可调度、超配额或提交被守卫拒绝
     */
    void runAt(@NotNull World world, int chunkX, int chunkZ,
               @NotNull Consumer<BlockTaskContext> task);

    /**
     * 同上，但返回可取消句柄；提交被拒绝时返回一个「已取消」句柄而不是抛异常。
     */
    default @NotNull CancellableTask runAtCancellable(@NotNull World world, int chunkX, int chunkZ,
                                                      @NotNull Consumer<BlockTaskContext> task) {
        runAt(world, chunkX, chunkZ, task);
        return CancellableTask.NONE;
    }

    /**
     * 在区域上下文同步执行并取回结果。约束与超时沿用 {@link SyncTaskConstraints} 的语义。
     */
    <T> @NotNull SyncTaskResult<T> runAtSync(@NotNull World world, int chunkX, int chunkZ,
                                             @NotNull Supplier<T> task);
}
