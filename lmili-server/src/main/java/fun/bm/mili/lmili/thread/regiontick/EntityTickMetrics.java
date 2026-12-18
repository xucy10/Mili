package fun.bm.mili.lmili.thread.regiontick;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * 单 region 的实体 tick 指标 —— 现代化高并发实现（{@link LongAdder}，高竞争下性能远超 AtomicLong）。
 *
 * <p>统计：
 * <ul>
 *   <li>{@code ticked} —— 实际 tick 的实体数（含 Kaiiju limit / 时间预算通过的）</li>
 *   <li>{@code skipped} —— 因 Kaiiju limit skip 的实体数（降频分片）</li>
 *   <li>{@code removed} —— 因 Kaiiju removal 或世界级清理销毁的实体数</li>
 *   <li>{@code totalTickNanos} —— 所有 ticked 实体的 tick 耗时累计（用于算平均）</li>
 *   <li>{@code ticksCompleted} —— region tick 完成次数（含 budget exceeded）</li>
 *   <li>{@code budgetExceededTicks} —— region tick 触发了时间/shard 预算跳出的次数</li>
 *   <li>{@code lastTickElapsedNanos} / {@code lastTickTimestampMs} —— 最近一次 tick 的耗时与时间戳</li>
 * </ul>
 */
public final class EntityTickMetrics {

    private final LongAdder ticked = new LongAdder();
    private final LongAdder skipped = new LongAdder();
    private final LongAdder removed = new LongAdder();
    private final LongAdder totalTickNanos = new LongAdder();
    private final LongAdder ticksCompleted = new LongAdder();
    private final LongAdder budgetExceededTicks = new LongAdder();

    // Mili: 滚动预算（Layer 0）指标 —— 削峰调度是否生效、代价多大
    /** 因软预算顺延到后续 tick 的实体次数（累计）。 */
    private final LongAdder deferredEntities = new LongAdder();
    /** 触发轮转的 region tick 次数（累计）。 */
    private final LongAdder rolloutTicks = new LongAdder();
    /** 快照见到过的最大 ticking 实体数（用于评估门槛是否需要调整）。 */
    private final AtomicLong maxTickingEntities = new AtomicLong(0L);

    private volatile long lastTickElapsedNanos = 0L;
    private volatile long lastTickTimestampMs = 0L;

    public void recordTicked(final long entityNanos) {
        ticked.increment();
        totalTickNanos.add(entityNanos);
    }

    public void recordSkipped() {
        skipped.increment();
    }

    /**
     * 批量记录 skip 数（如 EntityPriorityScheduler 一次跳过 N 个超远实体）—— 比 recordSkipped()
     * 单次调用更高效（避免 LongAdder 多次 CAS）。
     */
    public void recordSkippedBatch(final int n) {
        if (n > 0) {
            skipped.add(n);
        }
    }

    public void recordRemoved() {
        removed.increment();
    }

    /**\n     * 记录本轮因滚动预算未 tick、顺延到后续 tick 的实体数。
     */
    public void recordDeferred(final int count) {
        if (count > 0) {
            deferredEntities.add(count);
        }
    }

    /**
     * 记录一次「因软预算暂停本 tick 剩余实体」的事件。
     */
    public void recordRolloutTick() {
        rolloutTicks.increment();
    }

    /**
     * 更新快照峰值（每 region 每次进入滚动路径时调用）。
     */
    public void recordSnapshotSize(final int size) {
        maxTickingEntities.accumulateAndGet(size, Math::max);
    }

    public void recordTickCompletion(final boolean budgetExceeded) {
        ticksCompleted.increment();
        if (budgetExceeded) {
            budgetExceededTicks.increment();
        }
    }

    public void recordLastTick(final long elapsedNanos) {
        lastTickElapsedNanos = elapsedNanos;
        lastTickTimestampMs = System.currentTimeMillis();
    }

    public Map<String, Object> snapshot() {
        final long tickedCount = ticked.sum();
        final long totalNanos = totalTickNanos.sum();
        final long avgNanos = tickedCount == 0L ? 0L : totalNanos / tickedCount;
        final Map<String, Object> map = new LinkedHashMap<>();
        map.put("ticked", tickedCount);
        map.put("skipped", skipped.sum());
        map.put("removed", removed.sum());
        map.put("ticks_completed", ticksCompleted.sum());
        map.put("budget_exceeded_ticks", budgetExceededTicks.sum());
        map.put("deferred_entities", deferredEntities.sum());
        map.put("rollout_ticks", rolloutTicks.sum());
        map.put("max_ticking_entities", maxTickingEntities.get());
        map.put("avg_entity_tick_nanos", avgNanos);
        map.put("last_tick_elapsed_ms", lastTickElapsedNanos / 1_000_000L);
        map.put("last_tick_timestamp_ms", lastTickTimestampMs);
        return map;
    }
}