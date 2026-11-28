package fun.bm.mili.utils.performance;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * 真实 TPS 采样器 —— 由 Mili 调度器的<b>真实 tick 流</b>驱动。
 *
 * <p><b>为什么不用 BukkitRunnable</b>：Folia 下 {@code Bukkit.getScheduler()} 已完全禁用
 * （{@code CraftScheduler.handle()} 直接抛 {@link UnsupportedOperationException}），
 * 因此任何依赖 {@code BukkitRunnable} 的 tick 采样在 Folia 下都<b>不可能</b>工作。
 * 旧实现正因如此从未被初始化，导致 {@link TPSTracker#getTPS()} 恒定返回 20.0，
 * 整个控制面（压力判定 / 预算分配 / 实体限流）读到的都是假值。
 *
 * <p><b>真实信号源</b>：{@link fun.bm.mili.lmili.thread.scheduler.MiliTickRegionScheduler}
 * 在每次 region tick 完成后回调 {@link #onRegionTick(long)}。采样器按<b>墙钟时间</b>
 * 计算最近窗口内的实际 tick 速率：
 *
 * <pre>
 *   TPS = 窗口内观测到的 tick 数 / 窗口实际经过的秒数
 * </pre>
 *
 * <p>该值受<b>活跃 region 数</b>影响 —— 多 region 并行时同一秒内会观测到多次 tick，
 * 因此需要按 region 归一。为避免多 region 放大，采样器只统计<b>全局唯一 tick 批次</b>：
 * 由调用方在<b>全局 region</b> tick 完成时喂入（见
 * {@link fun.bm.mili.lmili.thread.scheduler.MiliTickRegionScheduler} 的 global tick 路径）。
 *
 * <p><b>线程安全</b>：全部字段为原子类型；采样与喂入可并发。
 */
public final class RealTpsSampler {

    /** 采样窗口大小（tick 批次数；1024 = 2 的幂，便于掩码索引） */
    private static final int WINDOW_SIZE = 1024;
    private static final int WINDOW_MASK = WINDOW_SIZE - 1;

    /** 每个槽位记录该批 tick 的墙钟时间（毫秒） */
    private static final AtomicLongArray samples = new AtomicLongArray(WINDOW_SIZE);
    /** 已喂入的批次数 */
    private static final AtomicLong batches = new AtomicLong(0L);
    /** 最近一次喂入的墙钟时间（毫秒） */
    private static final AtomicLong lastSampleMillis = new AtomicLong(0L);
    /** 缓存的 TPS 值（避免每次采样都做除法） */
    private static volatile double cachedTps = 20.0;
    /** 缓存的采样时刻（纳秒） */
    private static final AtomicLong cachedAtNanos = new AtomicLong(0L);

    /** TPS 缓存有效期（毫秒）—— 控制周期 10Hz，100ms 足够新鲜 */
    private static final long CACHE_TTL_MILLIS = 100L;

    private RealTpsSampler() {
    }

    /**
     * 喂入一次<b>全局</b> tick 完成事件。
     *
     * @param tickCount 该 tick 的计数（仅用于诊断）
     */
    public static void onGlobalTick(final long tickCount) {
        final long now = System.currentTimeMillis();
        final long count = batches.getAndIncrement();
        final int idx = (int) (count & WINDOW_MASK);
        samples.set(idx, now);
        lastSampleMillis.set(now);
    }

    /**
     * 当前真实 TPS（0 ~ 20）。
     *
     * <p>样本不足（少于 2 个批次）或窗口时长为 0 时返回 20.0（视为满速）。
     */
    public static double currentTps() {
        final long nowNanos = System.nanoTime();
        final long cachedAt = cachedAtNanos.get();
        if (nowNanos - cachedAt < CACHE_TTL_MILLIS * 1_000_000L) {
            return cachedTps;
        }
        final double computed = compute();
        cachedTps = computed;
        cachedAtNanos.set(nowNanos);
        return computed;
    }

    /** 强制重算（测试 / 手动刷新用） */
    public static double recompute() {
        final double computed = compute();
        cachedTps = computed;
        cachedAtNanos.set(System.nanoTime());
        return computed;
    }

    private static double compute() {
        final long count = batches.get();
        if (count < 2L) {
            return 20.0;
        }
        // 取窗口内最早的样本（可能已被覆盖 ⇒ 视为满窗口）
        final int oldestIdx = (int) ((count - 1L) & WINDOW_MASK);
        final long oldest = samples.get(oldestIdx);
        final long newest = lastSampleMillis.get();
        if (oldest <= 0L || newest <= oldest) {
            return 20.0;
        }
        final long elapsedMillis = newest - oldest;
        if (elapsedMillis <= 0L) {
            return 20.0;
        }
        // 窗口内实际观测到的批次数（受环形缓冲容量限制）
        final long observed = Math.min(count, WINDOW_SIZE) - 1L;
        if (observed <= 0L) {
            return 20.0;
        }
        final double tps = observed * 1000.0 / elapsedMillis;
        // 上限 20.0（不可能超过目标 tick 率），下限 0
        return Math.max(0.0, Math.min(20.0, tps));
    }

    /** 已喂入的 tick 批次数（诊断用） */
    public static long sampleCount() {
        return batches.get();
    }

    /** 重置采样状态（测试 / 热重载用） */
    public static void reset() {
        for (int i = 0; i < WINDOW_SIZE; i++) {
            samples.set(i, 0L);
        }
        batches.set(0L);
        lastSampleMillis.set(0L);
        cachedTps = 20.0;
        cachedAtNanos.set(0L);
    }
}
