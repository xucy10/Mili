package fun.bm.mili.config.modules.optimizations;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

/**
 * 区块刻「 frontier 守卫」配置 —— 防止区域线程在随机刻路径上同步加载区块。
 *
 * <p><b>问题</b>：随机刻的方块行为（雪/草蔓延 {@code SpreadingSnowyBlock#randomTick}、
 * 火蔓延、作物生长等）会读取自身为中心的 3×3 邻域方块状态，而
 * {@code Level#getBlockState(BlockPos)} 经由 {@code ServerChunkCache#getChunk} 在
 * 邻块所属区块未加载时会触发<b>同步区块加载</b>（{@code managedBlock} 等待 chunk 系统）。
 * 于是区域 tick 线程被 chunk 生成/IO 反压阻塞：轻则该 region 的 mspt 冲高，
 * 重则连续慢 tick 触发任务隔离与 TPS 掉落 —— 正是「有人探索新土地就掉 tick」的形态。
 * 实测剖面中该链路（{@code getChunkAt → syncLoad → managedBlock}）占到区域 tick 时间的显著比例。
 *
 * <p><b>做法</b>：随机刻某个 chunk 前，先确认它周围 3×3 的邻居区块都已
 * {@code FULL} 加载（使用<b>不触发加载</b>的查询）；有任一缺失就跳过这个 chunk 本 tick
 * 的随机刻。被跳过的随机刻不会丢失 —— 下一 tick 会继续尝试，属于天然削峰而非功能裁剪。
 */
@ConfigClassInfo(category = EnumConfigCategory.OPTIMIZATIONS, name = "chunk_tick_frontier_guard")
public class ChunkTickFrontierGuardConfig implements IConfigModule {

    /**
     * 启用 frontier 守卫（邻居未 FULL 加载时跳过该 chunk 的随机刻）。
     *
     * <p>默认开启：随机刻本身是概率性的，偶发跳过对玩法影响可忽略，
     * 换来的是消除区域线程上的同步区块加载尖峰。
     * <p>false = 关闭（回退到原版行为，可能在探索前沿出现 tick 卡顿）。
     */
    public static boolean frontierGuardEnabled = true;

    /**
     * 是否把对角方向的 4 个邻居也纳入检查。
     *
     * <p>方块行为会读 3×3 邻域（含对角），因此默认检查全部 8 个邻居最稳妥；
     * 若希望减少查询次数（每 chunk 8→4 次）并允许对角未加载时仍执行，可关闭。
     */
    public static boolean frontierGuardCheckDiagonal = true;

    /**
     * slice 超出时间预算时，是否提前停止本 tick 剩余 chunk。
     *
     * <p>原来 {@code sliceTimeBudgetMs} 只测量并告警、不中断，于是一次慢 slice
     * （常见于卡在 chunk 加载）会把整个 region tick 拖长。开启后超出预算即跳出，
     * 剩余 chunk 留到下一 tick 继续（随机刻延迟 ≤1 tick，可接受）。
     * <p>保证每个 slice 至少执行 1 个 chunk，避免低预算下完全饿死。
     */
    public static boolean sliceBudgetStopEnabled = true;
}
