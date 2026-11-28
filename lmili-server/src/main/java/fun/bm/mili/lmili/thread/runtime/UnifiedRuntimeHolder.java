package fun.bm.mili.lmili.thread.runtime;

import com.mojang.logging.LogUtils;
import fun.bm.mili.lmili.thread.runtime.metrics.RuntimeMetrics;
import org.slf4j.Logger;

/**
 * UnifiedRuntime 单例 holder —— P1 统一运行时的装配点。
 *
 * <p><b>填补的缺口</b>：{@link UnifiedRuntime} 此前从未被任何代码构造
 * （全仓 0 处 {@code new UnifiedRuntime}），P1 层（DeadlineScheduler /
 * SliceWorkQueue / WorkerUtilization / RuntimeTask）整体处于"已实现、未接线"状态。
 * 本 holder 与 {@code MiliSchedulerHolder} 同构：装配方（RegionTickBootstrap）
 * 调用 {@link #install(int)}，关闭走 {@code RegionTickBootstrap.shutdown()}。</p>
 *
 * <p>holder 同时持有 P4 的 {@link RuntimeMetrics} 实例 —— 此前该类同样从未被构造，
 * {@code MetricsController.wireRuntimeMetrics} 与 {@code RuntimeMetricsAdapter}
 * 的注入链因此完全断开。指标实例与运行时同生命周期。</p>
 */
public final class UnifiedRuntimeHolder {

    private static final Logger LOGGER = LogUtils.getLogger();

    private static volatile UnifiedRuntime instance;
    private static volatile RuntimeMetrics metrics;

    private UnifiedRuntimeHolder() {}

    /**
     * 装配统一运行时（幂等；重复调用返回既有实例）。
     *
     * @param workerCount work-stealing worker 数（来自 RegionTickPoolConfig.getWorkerCount()）
     * @return 已装配的 UnifiedRuntime
     */
    public static synchronized UnifiedRuntime install(int workerCount) {
        if (instance != null) {
            return instance;
        }
        instance = new UnifiedRuntime(workerCount);
        metrics = new RuntimeMetrics();
        LOGGER.info("[UnifiedRuntimeHolder] installed (workers={}, metrics=enabled)", workerCount);
        return instance;
    }

    /** 当前实例；未装配时返回 null（调用方必须走降级路径）。 */
    public static UnifiedRuntime get() {
        return instance;
    }

    /** P4 指标实例；未装配时返回 null。 */
    public static RuntimeMetrics metrics() {
        return metrics;
    }

    /** 关闭并清空（幂等）。装配方在调度器关闭序列中调用。 */
    public static synchronized void shutdown() {
        final UnifiedRuntime rt = instance;
        if (rt != null) {
            rt.shutdown();
            instance = null;
            metrics = null;
        }
    }
}
