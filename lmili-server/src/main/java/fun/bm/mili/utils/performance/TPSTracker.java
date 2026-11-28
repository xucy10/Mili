package fun.bm.mili.utils.performance;

import org.bukkit.scheduler.BukkitRunnable;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * TPS tracker based on LaggRemover's implementation.
 * Provides accurate TPS calculation and formatting.
 * <p>
 * Rust-style optimization: uses AtomicLong running sum to avoid O(n) scan
 * on every TPS calculation, and ring buffer with modulo-free indexing.
 *
 * <p><b>数据源变更</b>：Folia 下 {@code Bukkit.getScheduler()} 已禁用
 * （{@code CraftScheduler.handle()} 直接抛 {@code UnsupportedOperationException}），
 * 旧的 {@code BukkitRunnable} 采样路径<b>永远无法工作</b>，导致本类恒定返回 20.0，
 * 令整个控制面读到假 TPS。现改为读取 {@link RealTpsSampler} —— 由 Mili 调度器的
 * 真实全局 tick 流驱动。
 */
public final class TPSTracker {
    // Mili start - fix: TICK_HISTORY_SIZE must be power of 2 for mask-based ring buffer indexing (600 & 599 = 592, not 0)
    private static final int TICK_HISTORY_SIZE = 1024;
    // Mili end
    private static final int TICK_HISTORY_MASK = TICK_HISTORY_SIZE - 1;
    private static final AtomicLongArray ticks = new AtomicLongArray(TICK_HISTORY_SIZE);
    private static final AtomicLong runningSum = new AtomicLong(0);
    // Mili start - fix: use AtomicLong to prevent overflow after ~24 days at 20 TPS
    private static final AtomicLong tickCount = new AtomicLong(0);
    // Mili end
    private static volatile double currentTPS = 20.0;

    private TPSTracker() {}

    /**
     * 旧版初始化入口（保留兼容）—— Folia 下<b>不再</b>注册 BukkitRunnable。
     *
     * <p>原实现会调用 {@code BukkitRunnable#runTaskTimer}，在 Folia 下必定抛
     * {@link UnsupportedOperationException}，且由于没人调用它，真实 TPS 长期为假值 20.0。
     * 现改为依赖 {@link RealTpsSampler}（由 Mili 调度器喂入真实 tick），本方法仅保留
     * 签名兼容，不再做任何调度动作。
     */
    public static void init(org.bukkit.plugin.Plugin plugin) {
        // Folia 下不可使用 Bukkit 全局调度器；真实 TPS 由 RealTpsSampler 提供。
        // 保留此方法仅为兼容既有调用点（LagRemover）。
    }

    public static double getTPS() {
        // Mili start - fix: read the real tick-driven sampler instead of the never-updated constant
        final double real = RealTpsSampler.currentTps();
        currentTPS = real;
        return real;
        // Mili end
    }

    public static double getTPS(int ticks) {
        return calculateTPS(ticks);
    }

    private static double calculateTPS(int requestedTicks) {
        long count = tickCount.get();
        // Mili start - fix: use <= to correctly handle boundary when count equals requestedTicks
        if (count <= requestedTicks) {
            // 没有本地采样历史时回落到真实采样器
            return RealTpsSampler.currentTps();
        }
        // Mili end
        int target = (int) (((count - 1) - requestedTicks) & TICK_HISTORY_MASK);
        long elapsed = System.currentTimeMillis() - ticks.get(target);
        if (elapsed <= 0) {
            return RealTpsSampler.currentTps();
        }
        return Math.min(20.0, requestedTicks / (elapsed / 1000.0));
    }

    public static String formatTPS() {
        double tps = getTPS();
        String color;
        if (tps > 18.0) {
            color = "\u00a7a";
        } else if (tps > 15.0) {
            color = "\u00a7e";
        } else if (tps > 10.0) {
            color = "\u00a7c";
        } else {
            color = "\u00a74";
        }
        return color + String.format("%.2f", tps);
    }

    public static boolean isLagging() {
        return getTPS() < 18.0;
    }

    public static boolean isSeverelyLagging() {
        return getTPS() < 15.0;
    }
}