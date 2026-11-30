package fun.bm.mili.lmili.thread.scheduler.api;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.TimeUnit;

/**
 * 区域任务抽象 —— 表示一个需要在特定 region 上下文中执行的工作单元。
 *
 * <p>这是调度器的基本调度单位。每个 RegionTask 关联一个 regionId，
 * 调度器根据 regionId 将任务路由到对应的 RegionQueue。
 *
 * <h3>设计目标</h3>
 * <ul>
 *   <li>轻量级：对象池友好，避免大字段</li>
 *   <li>可组合：支持任务链和依赖关系</li>
 *   <li>可取消：支持超时和手动取消</li>
 * </ul>
 *
 * <h3>使用示例</h3>
 * <pre>{@code
 * RegionTask task = RegionTask.builder(regionId)
 *     .task(() -> { /* 执行逻辑 *\/ })
 *     .timeout(50, TimeUnit.MILLISECONDS)
 *     .build();
 *
 * TaskHandle handle = scheduler.submit(task);
 * }</pre>
 */
@FunctionalInterface
public interface RegionTask {

    /**
     * 保留的全局异步车道 ID（并发执行，不参与 region 单飞互斥）。
     *
     * <p>{@code -1} 是「全局任务」车道，同一时刻只允许一个执行者在跑；公共异步 API
     * 若复用 {@code -1}，当调用方本身就在全局车道里等待自己提交的异步子任务时，
     * 子任务永远拿不到执行令牌 —— 自死锁。该 ID 把这类任务分流到无令牌的并发通道，
     * 调用方无需关心其数值。</p>
     */
    long ASYNC_REGION_ID = -2L;

    /**
     * 执行此任务。
     *
     * <p>实现要求：
     * <ul>
     *   <li>不应长时间阻塞（>1ms），否则应使用 {@link #isBlocking()} 标记</li>
     *   <li>应处理 InterruptedException 并恢复中断状态</li>
     *   <li>异常会被调度器捕获并记录</li>
     * </ul>
     *
     * @throws Exception 执行过程中的异常
     */
    void execute() throws Exception;

    /**
     * 获取此任务关联的 region ID。
     *
     * <p>调度器使用此 ID 将任务路由到正确的 RegionQueue。
     * 返回 -1 表示任务不与特定 region 关联（全局任务）。
     */
    default long regionId() {
        return -1;
    }

    /**
     * 任务执行所需的 Folia 区域上下文（可选，默认 {@code null}）。
     *
     * <p>LMili 的 carrier worker 执行公共 API（{@code runAt} / {@code forEntity}）提交的任务时，
     * 默认没有 Folia 的区域线程上下文（{@code currentTickingRegion} 与
     * {@code currentTickingWorldRegionizedData}）。若任务体内调用
     * {@code Level#getCurrentWorldData()}（如 {@code getBlockState}）或触发实体线程检查，
     * 会因上下文缺失而抛 NPE / IllegalStateException。携带此上下文的任务会在执行前由
     * {@code SchedulerWorker} 绑定到当前 {@code MiliTickThread}，执行后清除。</p>
     *
     * <p>不触碰世界的纯异步 / 全局任务保持默认 {@code null}，行为不变。</p>
     */
    default @Nullable RegionContext regionContext() {
        return null;
    }

    /**
     * 区域上下文三元组：目标世界（NMS）与 chunk 坐标。
     *
     * @param level  任务目标世界
     * @param chunkX 任务所在 chunk 的 X 坐标
     * @param chunkZ 任务所在 chunk 的 Z 坐标
     */
    record RegionContext(@NotNull net.minecraft.server.level.ServerLevel level, int chunkX, int chunkZ) {
    }

    /**
     * 是否为阻塞型任务。
     *
     * <p>阻塞型任务会被路由到专用阻塞线程池，避免影响 virtual thread carrier。
     * 默认返回 false。
     */
    default boolean isBlocking() {
        return false;
    }

    /**
     * 获取任务超时时间。
     *
     * <p>返回 0 表示无超时限制。
     */
    default long timeoutMillis() {
        return 0;
    }

    /**
     * 获取任务名称（用于日志和诊断）。
     */
    default @NotNull String name() {
        return getClass().getSimpleName() + "@" + Long.toHexString(System.identityHashCode(this));
    }

    /**
     * 任务取消时的回调。
     *
     * <p>默认空实现。覆盖此方法以在任务被取消时执行清理逻辑。
     */
    default void onCancel() {
        // 默认无操作
    }

    /**
     * 创建任务构建器。
     *
     * @param regionId 关联的 region ID
     */
    static @NotNull Builder builder(final long regionId) {
        return new Builder(regionId);
    }

    /**
     * RegionTask 构建器。
     */
    final class Builder {
        private final long regionId;
        private Runnable task;
        private boolean blocking;
        private long timeoutMillis = 0;
        private String name;
        private RegionContext regionContext;

        Builder(final long regionId) {
            this.regionId = regionId;
        }

        /**
         * 设置任务执行所需的 Folia 区域上下文（可选）。
         *
         * @see RegionTask#regionContext()
         */
        public Builder regionContext(final @Nullable RegionContext regionContext) {
            this.regionContext = regionContext;
            return this;
        }

        public Builder task(@NotNull final Runnable task) {
            this.task = task;
            return this;
        }

        public Builder task(@NotNull final RegionTask task) {
            this.task = () -> {
                try {
                    task.execute();
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            };
            return this;
        }

        public Builder blocking(final boolean blocking) {
            this.blocking = blocking;
            return this;
        }

        public Builder timeout(final long timeout, @NotNull final TimeUnit unit) {
            this.timeoutMillis = unit.toMillis(timeout);
            return this;
        }

        public Builder name(@NotNull final String name) {
            this.name = name;
            return this;
        }

        public RegionTask build() {
            final Runnable effectiveTask = this.task;
            final long effectiveRegionId = this.regionId;
            final boolean effectiveBlocking = this.blocking;
            final long effectiveTimeout = this.timeoutMillis;
            final String effectiveName = this.name != null ? this.name : "RegionTask-" + effectiveRegionId;
            final RegionContext effectiveRegionContext = this.regionContext;

            return new RegionTask() {
                @Override
                public void execute() throws Exception {
                    effectiveTask.run();
                }

                @Override
                public long regionId() {
                    return effectiveRegionId;
                }

                @Override
                public boolean isBlocking() {
                    return effectiveBlocking;
                }

                @Override
                public long timeoutMillis() {
                    return effectiveTimeout;
                }

                @Override
                public @Nullable RegionContext regionContext() {
                    return effectiveRegionContext;
                }

                @Override
                public @NotNull String name() {
                    return effectiveName;
                }
            };
        }
    }
}
