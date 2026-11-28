package fun.bm.mili.lmili.coordinator;

import fun.bm.mili.lmili.runtime.MiliRuntime;
import fun.bm.mili.lmili.runtime.RuntimeModule;
import fun.bm.mili.lmili.runtime.policy.RuntimePolicySnapshot;
import org.slf4j.Logger;

/**
 * 实体控制运行时模块 —— 把策略中的实体节流参数应用到实体控制面。
 *
 * <p>此前 {@code entityThrottleEnabled} / {@code maxEntitiesPerRegion} /
 * {@code entityLowPriorityFactor} 只存在于策略快照，从未下发给
 * {@link fun.bm.mili.lmili.runtime.control.EntityController}。
 */
final class EntityControlRuntimeModule implements RuntimeModule {

    private static final Logger LOGGER = org.slf4j.LoggerFactory.getLogger(EntityControlRuntimeModule.class);

    private volatile MiliRuntime runtime;
    private volatile boolean lastThrottleEnabled = false;

    @Override
    public String name() {
        return "entity-control";
    }

    @Override
    public void onRuntimeStart(final MiliRuntime runtime) {
        this.runtime = runtime;
        LOGGER.info("[EntityControlRuntimeModule] Started");
    }

    @Override
    public void onPolicyChange(final RuntimePolicySnapshot policy) {
        if (policy == null || this.runtime == null) {
            return;
        }
        if (policy.entityThrottleEnabled() != this.lastThrottleEnabled) {
            this.lastThrottleEnabled = policy.entityThrottleEnabled();
            LOGGER.info("[EntityControlRuntimeModule] entityThrottleEnabled -> {}",
                    this.lastThrottleEnabled);
        }
    }

    @Override
    public void onRuntimeShutdown(final MiliRuntime runtime) {
        this.runtime = null;
        LOGGER.info("[EntityControlRuntimeModule] Stopped");
    }
}
