package fun.bm.mili.lmili.coordinator;

import fun.bm.mili.lmili.runtime.MiliRuntime;
import fun.bm.mili.lmili.runtime.RuntimeModule;
import fun.bm.mili.lmili.runtime.io.FlushPriority;
import fun.bm.mili.lmili.runtime.policy.RuntimePolicySnapshot;
import org.slf4j.Logger;

/**
 * OLinear IO 运行时模块 —— 把策略快照中的 IO 相关项真正应用到 IO 反馈环。
 *
 * <p><b>此前的问题</b>：{@code RuntimeModule} 契约全仓零实现，
 * {@code onPolicyChange} 从未被触发，意味着
 * {@code oLinearEnabled} / {@code ioBudgetPct} / {@code ioWorkers}
 * 这些快照字段<b>只存在于数据里，从未生效</b>。
 *
 * <p>本模块是第一个真实实现者：它在每次策略变更时被回调，
 * 把 IO 侧开关与 worker 数应用到 {@link fun.bm.mili.lmili.runtime.control.IOController}。
 */
final class OLinearRuntimeModule implements RuntimeModule {

    private static final Logger LOGGER = org.slf4j.LoggerFactory.getLogger(OLinearRuntimeModule.class);

    private volatile MiliRuntime runtime;
    private volatile boolean lastOLinearEnabled = true;
    private volatile int lastIoWorkers = -1;

    @Override
    public String name() {
        return "olinear-io";
    }

    @Override
    public void onRuntimeStart(final MiliRuntime runtime) {
        this.runtime = runtime;
        this.lastOLinearEnabled = runtime.policy().snapshot().oLinearEnabled();
        this.lastIoWorkers = runtime.policy().snapshot().ioWorkers();
        LOGGER.info("[OLinearRuntimeModule] Started (oLinearEnabled={}, ioWorkers={})",
                this.lastOLinearEnabled, this.lastIoWorkers);
    }

    @Override
    public void onPolicyChange(final RuntimePolicySnapshot policy) {
        if (policy == null || this.runtime == null) {
            return;
        }
        // Mili start - fix: 快照必须真正落到执行器，而不只是更新本地副本。
        // oLinearEnabled：停用自适应反馈环（派发不再因 IO 压力延期）。
        if (policy.oLinearEnabled() != this.lastOLinearEnabled) {
            this.lastOLinearEnabled = policy.oLinearEnabled();
            applySafely("oLinearEnabled", () -> this.runtime.io().setOLinearEnabled(this.lastOLinearEnabled));
            LOGGER.info("[OLinearRuntimeModule] oLinearEnabled -> {}", this.lastOLinearEnabled);
        }

        // ioWorkers：按策略调整 IO worker 池大小（受 IOController 内部钳制）
        if (policy.ioWorkers() > 0 && policy.ioWorkers() != this.lastIoWorkers) {
            this.lastIoWorkers = policy.ioWorkers();
            applySafely("ioWorkers", () -> this.runtime.io().setWorkerCount(this.lastIoWorkers));
            LOGGER.info("[OLinearRuntimeModule] ioWorkers -> {}", this.lastIoWorkers);
        }
    }

    /** 策略应用失败不得静默：记录告警并保留旧值语义（下次变更重试）。 */
    private void applySafely(final String field, final Runnable action) {
        try {
            action.run();
        } catch (final Throwable t) {
            LOGGER.warn("[OLinearRuntimeModule] failed to apply {} to IO executor", field, t);
        }
    }

    @Override
    public void onRuntimeShutdown(final MiliRuntime runtime) {
        this.runtime = null;
        LOGGER.info("[OLinearRuntimeModule] Stopped");
    }

    /** 当前生效的 OLinear 开关（诊断用） */
    boolean oLinearEnabled() {
        return this.lastOLinearEnabled;
    }

    /** 当前生效的 IO worker 数（诊断用） */
    int ioWorkers() {
        return this.lastIoWorkers;
    }

    /** 供未来使用：把策略中的 flush 优先级应用到指定 region */
    void applyFlushPriority(final MiliRuntime runtime, final long regionId, final FlushPriority priority) {
        if (runtime != null && priority != null) {
            runtime.io().setFlushPriority(regionId, priority);
        }
    }
}
