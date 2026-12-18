package fun.bm.mili.lmili.thread.regiontick;

import fun.bm.mili.config.modules.experiment.EmptyWorldStripperConfig;
import fun.bm.mili.lmili.enums.EnumEmptyWorldStripMode;

/**
 * Mili start - empty world stripper（空世界剥离判定核心）。
 *
 * <p>从 {@link EmptyWorldStripper} 里拆出的<b>纯判定逻辑</b>：不依赖任何 Minecraft 类型，
 * 只读取配置与传入的事实（世界里是否有玩家、当前时刻），因此可以脱离服务端单独单测。
 *
 * <p><b>判据</b>：整个世界没有任何玩家，且这种状态持续了超过宽限期 → 剥离；
 * 任意玩家存在 → 立即恢复并重新计算宽限起点。
 */
public final class EmptyWorldStripDecider {

    private EmptyWorldStripDecider() {
    }

    /**
     * 每个世界一份的判定状态。同一世界的 region tick 由其属主线程串行执行，
     * 但不同 region 之间仍可能并发评估；字段用 volatile 保证可见性，
     * 状态推进由 {@link #decide} 内的 synchronized 串行化。
     */
    public static final class WorldState {
        /** 最近一次观察到「世界内有玩家」的时刻；0 表示尚未观察过。 */
        volatile long lastPlayerPresentNanos;
        /** 最近一次被评估的时刻，用于惰性清理已卸载世界的残留状态。 */
        volatile long lastSeenNanos;
        /** 当前是否处于剥离态，供统计展示。 */
        volatile boolean stripped;
        /** 世界名（取 {@code ServerLevel#bukkitName}），仅用于诊断展示。 */
        volatile String worldName = "";
        /**
         * throttle 模式：最近一次放行完整 tick 的时刻；0 表示尚未放行过。
         *
         * <p>用时间而不是计数器：{@code evaluate} 是<b>按 region</b> 调用的，
         * 一个世界有 R 个 region 时每 tick 会评估 R 次，用计数器会让实际间隔变成
         * {@code interval / R} 个 tick，语义随区域数漂移。tick 时长固定 50ms，
         * 因此直接折算成纳秒判断。</p>
         *
         * <p><b>产品语义（S-12 明确）</b>：THROTTLE 的节流粒度是「世界」，不是「region」。
         * 每个间隔窗口内，整个空世界只放行<b>一个</b> region 的完整 tick（同一 tick 内
         * 最先被评估到的那个），其余 region 本窗口继续剥离。这样空世界的完整 tick 频率
         * 严格受 {@code throttleIntervalTicks} 控制，不会随 region 数量线性放大 CPU 开销。
         * 代价是同一窗口内单个 region 具有评估顺序优先权；若将来需要 region 间轮转公平，
         * 应把 {@code regionKey} 传入 {@link #decide} 并按 region 记住上次放行时刻。</p>
         */
        volatile long lastFullTickNanos;
    }

    /**
     * 纯判定：无玩家且超过宽限期 → 剥离；throttle 模式按间隔放行完整 tick。
     *
     * @param state      该世界的状态
     * @param hasPlayers 评估时刻世界里是否存在玩家
     * @param nowNanos   {@code System.nanoTime()} 时刻，由调用方统一提供以便测试
     * @return true 表示应当剥离（跳过 chunk/实体/方块实体 tick）
     */
    public static boolean decide(final WorldState state, final boolean hasPlayers, final long nowNanos) {
        // 同一世界的多个 region 可能并发评估：串行化到 state 上，保证同一时刻只有一个
        // 判定在推进状态，也避免不同 region 拿到互相矛盾的放行/剥离结论。
        synchronized (state) {
            if (hasPlayers) {
                // 有玩家：立刻恢复，并重置宽限起点。
                state.lastPlayerPresentNanos = nowNanos;
                state.stripped = false;
                return false;
            }

            long lastPresent = state.lastPlayerPresentNanos;
            if (lastPresent == 0L) {
                // 首次观察到这个空世界：从这一刻起算宽限，避免世界刚创建就被冻结。
                state.lastPlayerPresentNanos = nowNanos;
                return false;
            }

            final long graceNanos = (long) EmptyWorldStripperConfig.gracePeriodSeconds * 1_000_000_000L;
            if (nowNanos - lastPresent < graceNanos) {
                state.stripped = false;
                return false;
            }

            if (EmptyWorldStripperConfig.mode == EnumEmptyWorldStripMode.THROTTLE) {
                // 一个 tick 固定 50ms，把 tick 数折算成时间，避免受 region 数量影响。
                final long intervalNanos = Math.max(1L, EmptyWorldStripperConfig.throttleIntervalTicks) * 50_000_000L;
                final long lastFull = state.lastFullTickNanos;
                final boolean fullTick = lastFull == 0L || nowNanos - lastFull >= intervalNanos;
                if (fullTick) {
                    state.lastFullTickNanos = nowNanos;
                }
                state.stripped = !fullTick;
                return !fullTick;
            }

            state.stripped = true;
            return true;
        }
    }
}
