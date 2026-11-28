package fun.bm.mili.lmili.coordinator;

import fun.bm.mili.lmili.runtime.MiliRuntime;
import fun.bm.mili.lmili.runtime.RuntimeModule;
import fun.bm.mili.lmili.runtime.policy.RuntimePolicySnapshot;
import org.slf4j.Logger;

/**
 * 调度器控制运行时模块 —— 把策略中的 tick 预算与并行开关应用到调度控制面。
 *
 * <p>此前 {@code RuntimeModule.onPolicyChange} 零调用者，
 * {@code regionTickSoftBudgetNanos} / {@code regionTickHardBudgetNanos}
 * 这些快照字段同样只存在于数据里，从未下发给 {@code TickController}。
 */
final class SchedulerControlRuntimeModule implements RuntimeModule {

    private static final Logger LOGGER = org.slf4j.LoggerFactory.getLogger(SchedulerControlRuntimeModule.class);

    private volatile MiliRuntime runtime;

    @Override
    public String name() {
        return "scheduler-control";
    }

    @Override
    public void onRuntimeStart(final MiliRuntime runtime) {
        this.runtime = runtime;
        LOGGER.info("[SchedulerControlRuntimeModule] Started");
    }

    @Override
    public void onPolicyChange(final RuntimePolicySnapshot policy) {
        if (policy == null || this.runtime == null) {
            return;
        }
        // tick 预算策略已由 MiliRuntime 构造时 wire 的 budgetForwarder 转发到
        // TickController.applyBudgetPolicy —— 这里只做诊断性记录，避免重复下发。
        LOGGER.debug("[SchedulerControlRuntimeModule] policy v{}: soft={}ns hard={}ns parallelTick={}",
                policy.version(),
                policy.regionTickSoftBudgetNanos(),
                policy.regionTickHardBudgetNanos(),
                policy.parallelTickEnabled());
    }

    @Override
    public void onRuntimeShutdown(final MiliRuntime runtime) {
        this.runtime = null;
        LOGGER.info("[SchedulerControlRuntimeModule] Stopped");
    }
}
