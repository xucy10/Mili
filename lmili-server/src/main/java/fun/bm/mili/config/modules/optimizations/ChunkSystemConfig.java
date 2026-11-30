package fun.bm.mili.config.modules.optimizations;

import fun.bm.mili.config.TomlConfigData;
import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;
import org.jetbrains.annotations.Nullable;

import java.util.Set;

/**
 * Mili 区块系统配置 —— 控制区块异步加载、热度统计与视距调整策略。
 *
 * <p>本类实现 {@link IConfigModule} 并标注 {@link ConfigClassInfo}，
 * 因此其字段会被 {@code ConfigsInstance} 反射写入 TOML，并在 reload 时
 * 由 TOML 回写到下方静态字段（此前这些字段只有硬编码默认值）。
 */
@ConfigClassInfo(category = EnumConfigCategory.OPTIMIZATIONS, name = "chunk-system")
public class ChunkSystemConfig implements IConfigModule {

    // Mili 修复：默认禁用以保留生电服务器的原版区块加载行为
    @ConfigInfo(name = "enabled", comments = """
            启用 Mili 区块系统（默认关闭以保留原版区块加载行为）""")
    public static boolean enabled = false;

    @ConfigInfo(name = "async-threads", comments = """
            区块异步处理线程数""", range = {1, 64})
    public static int asyncThreads = 2;

    @ConfigInfo(name = "max-async-queue-size", comments = """
            异步区块操作队列的最大长度""", range = {1, 50000})
    public static int maxAsyncQueueSize = 500;

    @ConfigInfo(name = "max-async-ops-per-cycle", comments = """
            每轮异步处理最多执行的操作数""", range = {1, 10000})
    public static int maxAsyncOpsPerCycle = 20;

    @ConfigInfo(name = "async-time-budget-ns", comments = """
            单轮异步处理的时间预算（纳秒）""")
    public static long asyncTimeBudgetNs = 10_000_000L;

    @ConfigInfo(name = "max-loaded-chunks", comments = """
            单世界允许同时加载的最大区块数""", range = {1, 50000})
    public static int maxLoadedChunks = 800;

    @ConfigInfo(name = "unload-safety-margin", comments = """
            卸载阈值的安全系数（实际卸载下限 = max-loaded-chunks × 该系数）""", range = {0.0, 1.0})
    public static double unloadSafetyMargin = 0.85;

    @ConfigInfo(name = "hot-chunk-radius", comments = """
            玩家周围的「热区块」判定半径（区块数）""", range = {0, 64})
    public static int hotChunkRadius = 6;

    @ConfigInfo(name = "dynamic-view-distance", comments = """
            启用按区块热度动态调整世界视距""")
    public static boolean dynamicViewDistance = false;

    @ConfigInfo(name = "min-view-distance", comments = """
            动态视距的最小值""", range = {2, 32})
    public static int minViewDistance = 4;

    @ConfigInfo(name = "max-view-distance", comments = """
            动态视距的最大值""", range = {2, 32})
    public static int maxViewDistance = 16;

    @ConfigInfo(name = "vd-decrease-threshold", comments = """
            平均负载高于该值时下调视距""", range = {0.0, 100.0})
    public static double vdDecreaseThreshold = 50.0;

    @ConfigInfo(name = "vd-increase-threshold", comments = """
            平均负载低于该值时上调视距""", range = {0.0, 100.0})
    public static double vdIncreaseThreshold = 10.0;

    @ConfigInfo(name = "unload-cooldown-ticks", comments = """
            两次卸载之间的冷却时间（tick）""", range = {0, 10000})
    public static int unloadCooldownTicks = 60;

    @ConfigInfo(name = "preload-radius", comments = """
            预加载区域的半径（区块数）""", range = {0, 64})
    public static int preloadRadius = 3;

    @ConfigInfo(name = "enable-metrics", comments = """
            采集区块系统指标（热区块数 / 活跃区块数等统计）""")
    public static boolean enableMetrics = true;

    @Override
    public void onLoaded(TomlConfigData configInstance, @Nullable Set<Exception> e) {
        // Mili start - fix: 从 TOML 显式回写静态字段，避免仅依赖框架的字段反射路径
        final String p = "optimizations.chunk-system.";
        enabled = get(p + "enabled", enabled, configInstance);
        asyncThreads = get(p + "async-threads", asyncThreads, configInstance);
        maxAsyncQueueSize = get(p + "max-async-queue-size", maxAsyncQueueSize, configInstance);
        maxAsyncOpsPerCycle = get(p + "max-async-ops-per-cycle", maxAsyncOpsPerCycle, configInstance);
        asyncTimeBudgetNs = get(p + "async-time-budget-ns", asyncTimeBudgetNs, configInstance);
        maxLoadedChunks = get(p + "max-loaded-chunks", maxLoadedChunks, configInstance);
        unloadSafetyMargin = get(p + "unload-safety-margin", unloadSafetyMargin, configInstance);
        hotChunkRadius = get(p + "hot-chunk-radius", hotChunkRadius, configInstance);
        dynamicViewDistance = get(p + "dynamic-view-distance", dynamicViewDistance, configInstance);
        minViewDistance = get(p + "min-view-distance", minViewDistance, configInstance);
        maxViewDistance = get(p + "max-view-distance", maxViewDistance, configInstance);
        vdDecreaseThreshold = get(p + "vd-decrease-threshold", vdDecreaseThreshold, configInstance);
        vdIncreaseThreshold = get(p + "vd-increase-threshold", vdIncreaseThreshold, configInstance);
        unloadCooldownTicks = get(p + "unload-cooldown-ticks", unloadCooldownTicks, configInstance);
        preloadRadius = get(p + "preload-radius", preloadRadius, configInstance);
        enableMetrics = get(p + "enable-metrics", enableMetrics, configInstance);
        // Mili end
    }
}
