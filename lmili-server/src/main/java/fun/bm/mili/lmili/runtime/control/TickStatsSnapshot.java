package fun.bm.mili.lmili.runtime.control;

/**
 * Tick 治理统计快照（TickController.snapshot() 返回值，不可变）（ARCHITECTURE_AdaptiveRuntime.md §3.4）。
 */
public record TickStatsSnapshot(
        long tickCount,
        long avgNanos,
        long maxNanos,
        long budgetRejections,
        long agingPromotions,
        double tpsTarget,
        boolean parallelEnabled,
        // Mili start - fix(P0): 配置不可行导致的 fail-open 放行次数（与真实超支拒绝分开计数）
        long budgetStarveOpens
        // Mili end
) {
}
