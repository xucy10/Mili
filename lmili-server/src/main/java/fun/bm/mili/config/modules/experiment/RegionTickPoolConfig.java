package fun.bm.mili.config.modules.experiment;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.config.flags.HotReloadUnsupported;
import fun.bm.mili.lmili.enums.EnumChunkParallelMode;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

/**
 * RegionTickPool 配置 —— Mili 统一调度器的并行 chunk tick 子系统。
 *
 * <p>RegionTickPool 已永久启用，无需配置开关。以下参数仅用于微调性能。
 */
@ConfigClassInfo(category = EnumConfigCategory.EXPERIMENT, name = "region_tick_pool")
public class RegionTickPoolConfig implements IConfigModule {

    @ConfigInfo(name = "chunk-parallel-mode", comments = """
            region 内 chunk tick 的并行模式 —— 两种服务器定位的切换点。
            parallel（默认）：region 内 chunk 切片并行，吞吐优先。
                注意：region 内不同 chunk 的 tick 时序与 Folia 原版不再严格一致，
                依赖跨 chunk 时序的玩法（典型：跨 chunk 红石信号同步）可能出现偏差，
                红石/技术服请改用 serial。
            serial：region 内所有 chunk 严格串行，tick 语义与 Folia 原版一致，
                同时保留共享 worker 池 / 工作窃取 / 虚拟线程的调度收益。""")
    public static EnumChunkParallelMode chunkParallelMode = EnumChunkParallelMode.PARALLEL;

    @HotReloadUnsupported
    @ConfigInfo(name = "use-unified-runtime", comments = """
            是否装配 P1 统一运行时（UnifiedRuntime）。
            装配后提供：每 region 切片成本预测（自适应切片学习）、platform 模式的
            work-stealing 执行、worker 利用率指标、长尾 Tick 诊断（§12）与
            RuntimeMetrics 全指标链（§15）。
            关闭后回退到旧贪心分发路径，且 P4 指标链保持断开（仅用于排查问题）。
            默认开启。""")
    public static boolean useUnifiedRuntime = true;

    @ConfigInfo(name = "entity-dependency-order", comments = """
            region 内实体按依赖图（载具→乘客链）拓扑排序后 tick。
            保证载具先于乘客，消除优先级排序路径下的 tick 顺序抖动。
            仅做同线程顺序重排，不引入跨线程实体并行（实体 tick 依赖
            Folia 线程本地 region 数据
            关闭后回退优先级调度器的原生顺序。""")
    public static boolean entityDependencyOrder = true;

    @HotReloadUnsupported
    @ConfigInfo(name = "worker-count", comments = """
            RegionTickPool 的 worker 线程总数。
            默认为 (CPU 核心数 - 1)，最小为 2。""")
    public static int workerCount = 0;

    @ConfigInfo(name = "max-workers-per-region", comments = """
            单个 region 最多可分配的 worker 数。
            默认为 worker-count 的一半，最小为 1。""")
    public static int maxWorkersPerRegion = 0;

    @ConfigInfo(name = "parallelism-threshold", comments = """
            region 拥有的 chunk 数量达到此阈值时才启用并行 tick。
            低于此值的 region 由单线程 tick，避免调度开销。""")
    public static int parallelismThreshold = 4;

    @ConfigInfo(name = "slice-size", comments = """
            每个 tick 切片包含的 chunk 数量。
            较小值 → 更好的负载均衡但更多调度开销
            较大值 → 更少调度开销但可能负载不均""")
    public static int sliceSize = 16;

    @ConfigInfo(name = "min-workers-per-region", comments = """
            每个 region 最少保留的 worker 线程数。
            确保多 region 并发时，每个 region 都能获得足够的并行度，
            不会因为贪心分配导致某些 region 被"饿死"。
            默认为 2，最小为 1。""")
    public static int minWorkersPerRegion = 2;

    @ConfigInfo(name = "use-virtual-threads", comments = """
            是否使用 virtual thread 作为 worker (JDK 24+)。
            启用后 worker-count 变为软上限，实际线程按需创建。""")
    public static boolean useVirtualThreads = true;

    @ConfigInfo(name = "per-entity-warn-ms", comments = """
            单个实体 tick 耗时超过此阈值（毫秒）时输出警告诊断信息。
            用于定位导致性能问题的慢实体。默认 100ms。""")
    public static long perEntityWarnMs = 100;

    @ConfigInfo(name = "virtual-thread-timeout-ms", comments = """
            virtual thread 并行 tick 的完成超时（毫秒）。
            超时后下一 tick 将跳过执行（避免堆积）。
            必须小于 Folia watchdog 超时（默认 5000ms），建议预留至少 1s 余量。
            默认 4000ms。""")
    public static long virtualThreadTimeoutMs = 4000;

    @ConfigInfo(name = "task-isolation-enabled", comments = """
            是否启用「任务隔离」。当某个 region 的任务连续多轮中慢速/超时，
            会被判定为污染并新建一条专属线程接管其后续任务；
            正在执行中的污染任务仍留在原线程跑完，不受打断。
            用于防止单个超大 region 把全服 TPS 拖垮。默认开启。""")
    public static boolean taskIsolationEnabled = true;

    @ConfigInfo(name = "task-isolation-slow-ms", comments = """
            单轮 region tick 耗时超过此值（毫秒）即视为一次「中慢速」样本。
            与超时同样计入连续污染计数。默认 50ms（一个 tick 周期）。""")
    public static long taskIsolationSlowMs = 50;

    @ConfigInfo(name = "task-isolation-after-slow-ticks", comments = """
            同一 region 连续多少次中慢速样本后触发隔离。
            零完成的轮次会使用更短的阈值（最多 2 次）。默认 3。""")
    public static int taskIsolationAfterSlowTicks = 3;

    @ConfigInfo(name = "task-isolation-idle-timeout-ms", comments = """
            隔离线程空闲多久（毫秒）后解绑并退出，让 region 回归全局线程池。
            防止污染消失后隔离线程长期滞留。默认 30000ms。""")
    public static long taskIsolationIdleTimeoutMs = 30000;

    @ConfigInfo(name = "stats-log-interval", comments = """
            ChunkTickDispatcher 统计日志的输出间隔（tick 数）。
            每执行 N 次 dispatch 输出一次统计信息。
            设为 0 禁用统计日志。默认 0（禁用）。""")
    public static int statsLogInterval = 0;

    public static int getWorkerCount() {
        int cores = Runtime.getRuntime().availableProcessors();
        if (workerCount > 0) return Math.max(2, workerCount);
        return Math.max(2, cores - 1);
    }

    public static int getMaxWorkersPerRegion() {
        if (maxWorkersPerRegion > 0) return Math.max(1, maxWorkersPerRegion);
        return Math.max(1, getWorkerCount() / 2);
    }

    public static int getMinWorkersPerRegion() {
        return Math.max(1, minWorkersPerRegion);
    }
}
