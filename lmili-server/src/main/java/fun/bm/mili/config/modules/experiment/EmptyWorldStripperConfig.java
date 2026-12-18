package fun.bm.mili.config.modules.experiment;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;
import fun.bm.mili.lmili.enums.EnumEmptyWorldStripMode;

/**
 * 空世界剥离（Empty World Stripper）配置。
 *
 * <p><b>要解决的问题</b>：多世界插件（典型：Multiverse）里，玩家传送到 B 世界后，
 * A 世界仍然加载着大量实体并继续占用 region tick / worker 池，把全服 TPS 一起拖垮。
 * 本模块把「没有玩家的世界」从全局 tick 关键路径上剥离出去——无玩家且超过宽限期后，
 * 跳过其 chunk 随机 tick / 实体 tick / 方块实体 tick；一旦有玩家进入立刻恢复。
 *
 * <p><b>默认关闭</b>：冻结无玩家世界会改变玩法语义（刷怪塔停止、作物停止生长、
 * 红石机械停摆），因此不做默认行为变更，由服主按需开启。
 */
@ConfigClassInfo(category = EnumConfigCategory.EXPERIMENT, name = "empty_world_stripper")
public class EmptyWorldStripperConfig implements IConfigModule {

    @ConfigInfo(name = "enabled", comments = """
            启用空世界剥离。
            判定口径是「整个世界没有任何玩家」（不是单个 region）：
            世界内零玩家且持续超过 grace-period-seconds 后开始剥离，
            任意玩家进入该世界后下一轮 region tick 立即恢复。
            关闭时行为与原版完全一致。""")
    public static boolean enabled = true;

    @ConfigInfo(name = "mode", comments = """
            剥离强度：
            skip —— 完全跳过无玩家世界的 chunk 随机 tick / 实体 tick / 方块实体 tick；
            throttle —— 不每 tick 执行，按 throttle-interval-ticks 的间隔执行一次完整 tick，
                        让空世界的刷怪塔/作物仍缓慢运转。""")
    public static EnumEmptyWorldStripMode mode = EnumEmptyWorldStripMode.SKIP;

    @ConfigInfo(name = "grace-period-seconds", comments = """
            世界内零玩家多久后开始剥离（秒）。
            用于吸收「玩家在两个世界之间来回传送」造成的状态抖动；
            设为 0 表示一旦发现世界无玩家就立刻剥离。""", range = {0, 3600})
    public static int gracePeriodSeconds = 10;

    @ConfigInfo(name = "throttle-interval-ticks", comments = """
            throttle 模式下每隔多少个 tick 执行一次完整 tick。
            仅在 mode=throttle 时生效。""", range = {1, 72000})
    public static int throttleIntervalTicks = 10;

    @ConfigInfo(name = "strip-chunk-ticks", comments = """
            剥离时是否跳过 chunk 随机 tick（作物生长、火焰蔓延、树叶腐烂等）。""")
    public static boolean stripChunkTicks = true;

    @ConfigInfo(name = "strip-entity-ticks", comments = """
            剥离时是否跳过实体 tick（生物 AI / 移动 / 掉落物 etc.）。
            这是空世界开销的大头，通常应保持开启。""")
    public static boolean stripEntityTicks = true;

    @ConfigInfo(name = "strip-block-entities", comments = """
            剥离时是否跳过方块实体 tick（漏斗、熔炉、信标等）。
            关闭此项可让无玩家世界里的红石机械/传输系统继续运转，
            只冻结生物与作物。""")
    public static boolean stripBlockEntities = true;
}
