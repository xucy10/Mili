package fun.bm.mili.lmili.enums;

/**
 * 空世界剥离模式 —— 无玩家世界进入「剥离」状态后的处理强度。
 *
 * <ul>
 *   <li>{@link #SKIP}：完全跳过该世界的 chunk 随机 tick / 实体 tick / 方块实体 tick。
 *       冻结程度最高、收益最大；适合「人走茶凉」的纯资源世界。</li>
 *   <li>{@link #THROTTLE}：不每 tick 全量执行，而是按固定间隔执行一次完整 tick
 *       （例如间隔 10 tick ≈ 每秒 2 次）。适合希望空世界里刷怪塔/作物仍缓慢运转的场景。</li>
 * </ul>
 *
 * <p>配置项：{@code lmili_config.toml → experiment.empty_world_stripper.mode}。</p>
 */
public enum EnumEmptyWorldStripMode {
    SKIP,
    THROTTLE
}
