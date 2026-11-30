package fun.bm.mili.lmili.thread.runtime;

import com.mojang.logging.LogUtils;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@link RuntimeTask} 的切片实现 —— 把一个 chunk slice 的执行体接入 P1 统一运行时。
 *
 * <p><b>填补的缺口</b>：此前 {@link RuntimeTask} 没有任何实现类，
 * {@link UnifiedRuntime#submit(RuntimeTask)} 无任务可提交 —— 整个 P1 执行层处于
 * "已实现、未接线"状态。本类是缺口补齐的第一半（第二半是 {@link UnifiedRuntimeHolder}）。</p>
 *
 * <h3>状态机（对应 {@link RuntimeTask.TaskState} 文档契约）</h3>
 * <pre>
 * CREATED ──submit──▶ SCHEDULED ──worker pop──▶ RUNNING ──▶ COMPLETED / FAILED
 *    └────────────cancel──────────▶ CANCELLED（仅未开始执行时）
 * </pre>
 *
 * <h3>终态回调</h3>
 * <p>{@link #onTerminal(Runnable)} 注册的钩子在<b>任何终态</b>（完成 / 失败 / 取消）
 * 下都会恰好执行一次：execute 与 cancel 通过状态机 CAS 互斥，只有进入终态的一方负责回调。
 * 调用方用它把外部 Future 标记为完成（超时取消路径依赖它）。</p>
 */
public final class RegionSliceTask implements RuntimeTask {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final AtomicLong TASK_ID_GENERATOR = new AtomicLong(1);

    private final long taskId;
    private final long regionId;
    private final long generationId;
    private final long deadlineNanos;
    private final TaskPriority priority;
    private final Runnable body;
    private final AtomicReference<TaskState> state = new AtomicReference<>(TaskState.CREATED);

    /** 终态回调（完成/失败/取消都会执行恰好一次；null = 无回调） */
    private volatile Runnable terminalHook;

    public RegionSliceTask(long regionId, long generationId, long deadlineNanos,
                           @Nullable TaskPriority priority, @NotNull Runnable body) {
        this.taskId = TASK_ID_GENERATOR.getAndIncrement();
        this.regionId = regionId;
        this.generationId = generationId;
        this.deadlineNanos = deadlineNanos;
        this.priority = priority == null ? TaskPriority.NORMAL : priority;
        this.body = body;
    }

    /**
     * 注册终态回调。必须在 {@link UnifiedRuntime#submit(RuntimeTask)} 之前调用，
     * 否则任务可能在钩子挂上之前就已执行完毕。
     */
    public void onTerminal(@Nullable Runnable hook) {
        this.terminalHook = hook;
    }

    @Override public long taskId() { return taskId; }
    @Override public long regionId() { return regionId; }
    @Override public long generationId() { return generationId; }
    @Override public long deadlineNanos() { return deadlineNanos; }
    @Override public TaskPriority priority() { return priority; }
    @Override public TaskState state() { return state.get(); }

    @Override
    public void execute() throws Exception {
        // CI 修复：覆写时此前收窄了 throws 子句（合法），导致方法体内
        // `throw (Exception) t` 成为未报告的受检异常。恢复与接口一致的 throws。
        if (!state.compareAndSet(TaskState.CREATED, TaskState.RUNNING)
                && !state.compareAndSet(TaskState.SCHEDULED, TaskState.RUNNING)) {
            return;
        }
        try {
            body.run();
            state.set(TaskState.COMPLETED);
        } catch (Throwable t) {
            state.set(TaskState.FAILED);
            if (t instanceof Error err) {
                throw err;
            }
            throw (Exception) t;
        } finally {
            runTerminalHook();
        }
    }

    @Override
    public void cancel() {
        // 只能取消尚未开始执行的任务；已 RUNNING 的按 RuntimeTask 契约视为取消请求，
        // 不中断执行，也不在此回调（由 execute 的 finally 回调）
        if (state.compareAndSet(TaskState.CREATED, TaskState.CANCELLED)
                || state.compareAndSet(TaskState.SCHEDULED, TaskState.CANCELLED)) {
            runTerminalHook();
        }
    }

    private void runTerminalHook() {
        final Runnable hook = terminalHook;
        if (hook != null) {
            try {
                hook.run();
            } catch (Throwable t) {
                // Mili start - fix: terminal hook 通常承担配额归还/外部 Future 完成标记等收尾职责，
                // 原实现完全静默会让泄漏与“任务已终态但外部仍挂起”不可见。保留“回调失败不反向
                // 影响任务状态”的语义，仅把异常留痕到日志。
                LOGGER.warn("[RegionSliceTask #{}] terminal hook failed (task state preserved)", taskId, t);
                // Mili end
            }
        }
    }

    @Override
    public String toString() {
        return "RegionSliceTask{id=" + taskId + ", region=" + regionId
                + ", gen=" + generationId + ", state=" + state.get() + "}";
    }
}
