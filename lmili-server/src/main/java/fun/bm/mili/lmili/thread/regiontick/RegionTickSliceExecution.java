package fun.bm.mili.lmili.thread.regiontick;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * 一次 slice 执行的完整运行时输入 —— 供 DAG 节点在执行时取回本次要处理的工作单元。
 *
 * <p><b>为什么需要它</b>：{@link RegionTickExecutor#executeSliceStage} 每次调用携带的
 * {@code worker / slice / context} 都是<b>随 tick 变化</b>的运行时数据，而 DAG 的系统
 * （{@code SystemProfile} + 执行体）是启动期注册、长期复用的。若执行体拿不到本次的
 * slice，DAG 只能做空转或旁路回退 —— 这正是本项目此前 DAG 被旁路的原因
 * （{@code systemCount()==0} 时直接走 fallback）。</p>
 *
 * <p>本对象由 {@code ModernDagTickExecutor#executeSliceAsync} 在提交时构造，经
 * {@code DagExecutionEngine} 放入节点的 {@code DagExecutionContext}，节点完成即失效；
 * 不可跨 tick 缓存或复用。</p>
 */
public record RegionTickSliceExecution(
        @Nullable RegionTickWorker worker,
        @NotNull RegionTickSlice slice,
        @NotNull RegionTickContext context
) {
    public RegionTickSliceExecution {
        java.util.Objects.requireNonNull(slice, "slice");
        java.util.Objects.requireNonNull(context, "context");
    }
}
