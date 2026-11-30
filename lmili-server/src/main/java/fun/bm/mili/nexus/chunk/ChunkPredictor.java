package fun.bm.mili.nexus.chunk;

/**
 * 区块需求预测器 —— 纯数学，不依赖 Minecraft 类型，便于单元测试。
 *
 * <p>策略（保守）：只用水平速度向量外推；速度低于阈值（静止/走路抖动）
 * 时不预测，避免无意义的预取。预测 chunk 与当前 chunk 相同也不提交，
 * 由调用方做去重。
 *
 * <p>外推距离 {@code lookaheadChunks} 会被调用方夹在 {@code [0, 8]}；
 * 半径由调用方夹在配置上限内。
 */
public final class ChunkPredictor {

    /** 最小可预测水平速度（方块/tick）。 */
    public static final double MIN_SPEED_BPT = 0.01D;

    private ChunkPredictor() {
    }

    /** 预测结果。 */
    public record Prediction(int chunkX, int chunkZ, double speedBpt, boolean confident) {
    }

    /**
     * 基于当前速度与位置预测未来落点所在 chunk。
     *
     * @param posX 当前 X（方块）
     * @param posZ 当前 Z（方块）
     * @param velX 当前 X 速度（方块/tick）
     * @param velZ 当前 Z 速度（方块/tick）
     * @param lookaheadChunks 外推的 chunk 数
     * @return 预测结果；速度过低或参数非法时返回 {@code null}
     */
    public static Prediction predict(final double posX, final double posZ,
                                     final double velX, final double velZ,
                                     final int lookaheadChunks) {
        final int lookahead = Math.max(0, Math.min(8, lookaheadChunks));
        if (lookahead == 0) {
            return null;
        }
        final double speedSq = velX * velX + velZ * velZ;
        if (speedSq < MIN_SPEED_BPT * MIN_SPEED_BPT) {
            return null;
        }
        final double speed = Math.sqrt(speedSq);
        final double dirX = velX / speed;
        final double dirZ = velZ / speed;
        final double futureX = posX + dirX * lookahead * 16.0D;
        final double futureZ = posZ + dirZ * lookahead * 16.0D;
        final int chunkX = floorDiv(futureX, 16.0D);
        final int chunkZ = floorDiv(futureZ, 16.0D);
        return new Prediction(chunkX, chunkZ, speed, true);
    }

    /** 根据历史位置样本估算平均速度（末点减首点除以 tick 差）。 */
    public static double[] estimateVelocity(final double[] xs, final double[] zs, final long[] ticks) {
        if (xs == null || zs == null || ticks == null
                || xs.length < 2 || xs.length != zs.length || xs.length != ticks.length) {
            return null;
        }
        final int last = xs.length - 1;
        final long dt = ticks[last] - ticks[0];
        if (dt <= 0L) {
            return null;
        }
        return new double[]{(xs[last] - xs[0]) / dt, (zs[last] - zs[0]) / dt};
    }

    /** 负坐标安全的 floor division。 */
    public static int floorDiv(final double value, final double divisor) {
        return (int) Math.floor(value / divisor);
    }
}
