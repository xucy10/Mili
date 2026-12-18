package fun.bm.mili.lmili.thread.regiontick;

import com.mojang.logging.LogUtils;
import fun.bm.mili.api.Mili;
import fun.bm.mili.api.internal.PublicSchedulerAdapter;
import fun.bm.mili.lmili.observability.JmxRegistrar;
import fun.bm.mili.lmili.observability.RuntimeMetricsAdapter;
import fun.bm.mili.lmili.runtime.MiliRuntime;
import fun.bm.mili.lmili.runtime.MiliRuntimeHolder;
import fun.bm.mili.lmili.runtime.diagnostics.DiagnosticsHolder;
import fun.bm.mili.lmili.thread.runtime.UnifiedRuntime;
import fun.bm.mili.lmili.thread.runtime.UnifiedRuntimeHolder;
import fun.bm.mili.lmili.thread.runtime.diagnostics.LongTailTickDiagnostics;
import fun.bm.mili.lmili.thread.runtime.metrics.RuntimeMetrics;
import fun.bm.mili.lmili.thread.scheduler.MiliSchedulerHolder;
import fun.bm.mili.lmili.thread.scheduler.api.MiliScheduler;
import org.slf4j.Logger;

/**
 * RegionTickBootstrap —— 统一 scheduler 引导器（单 runtime 修复后）。
 *
 * <p><b>背景</b>：本类历史上会自行创建一个独立的 {@code region-scheduler}，与
 * {@code MiliTickRegionScheduler} 内部的 {@code tick-region-scheduler} 并存，造成
 * 双 runtime 问题（两套 Worker Pool、两套 WorkStealing、两套阻塞任务隔离）。</p>
 *
 * <p><b>当前行为</b>：不再独立创建 MiliScheduler；改为从
 * {@link MiliSchedulerHolder#get()} 取得共享实例（由 Folia 区域 tick 路径首先创建）。
 * 如果共享实例尚未初始化（例如非 Folia 环境直接调用），则懒构造一个 tickThreads=false 的实例。</p>
 *
 * <p>另外把 DAG 系统的节点路由接入按 regionId 路由的 {@code NodeScheduler}，
 * 确保跨 region 节点重新走 Folia 的 acquire 路径（不会绕过 region acquire 直接执行）。</p>
 *
 * <p>关闭顺序（由 {@code TickRegions.shutdown} 调用）：
 * <ol>
 *   <li>关闭公共 API：注销 {@code Mili.scheduler()} 引用</li>
 *   <li>关闭 RegionTickDispatcher（DAG + entity dispatcher）</li>
 *   <li>实际关闭 MiliScheduler 的工作由 {@code MiliTickRegionScheduler.halt()} 负责（唯一所有者）</li>
 * </ol>
 * </p>
 */
public final class RegionTickBootstrap {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static volatile boolean initialized;
    private static volatile MiliScheduler scheduler;

    private RegionTickBootstrap() {}

    public static synchronized void init() {
        if (initialized) return;
        try {
            RegionTickDispatcher.init();

            // 不再独立创建 MiliScheduler —— 复用 Holder 单例。
            // 正常路径下，MiliTickRegionScheduler 已在 TickRegions.init() 中创建了共享 scheduler。
            // 如果还未创建（例如独立运行 RegionTickBootstrap），懒构造一个非 tick 的实例。
            MiliScheduler shared = MiliSchedulerHolder.get();
            if (shared == null) {
                LOGGER.warn("[RegionTickPool] Shared MiliScheduler not yet initialized; "
                        + "creating fallback instance lazily");
                shared = MiliSchedulerHolder.getOrCreate(
                        Runtime.getRuntime().availableProcessors(),
                        false,
                        "RegionTickBootstrap-fallback");
            }
            scheduler = shared;

            // 把 RegionTickDispatcher 的 DAG executor 节点执行接入共享 scheduler
            RegionTickDispatcher dispatcher = RegionTickDispatcher.getInstance();
            if (dispatcher != null) {
                dispatcher.attachScheduler(shared);
            }

            // P1/P4 接入：装配 UnifiedRuntime + 长尾诊断 + RuntimeMetrics 链。
            // 此前这三个组件全部"已实现、未装配"（全仓无 new UnifiedRuntime /
            // 无 new RuntimeMetrics / DiagnosticsHolder.install 无调用点）。
            installUnifiedRuntime();

            // 注册公共 API —— 让 Mili.scheduler() 可用
            Mili.registerScheduler(new PublicSchedulerAdapter(scheduler));

            initialized = true;

            // Mili start - fix: 接入 MiliOptimizations 死代码入口（配置门控子系统）。
            // 历史缺陷：MiliOptimizations.init(Plugin) 需要 Plugin 实例，而 Mili 是服务端
            // 核心（无 plugin.yml）→ 全仓零调用者 → VillagerOptimizer / MiliChunkSystem /
            // ChunkRegionBridge / EntityTickPerformanceConfig 注入永远不执行。
            // 修复：调用无参重载 init()（借用宿主插件 + 仅接线配置门控子系统；
            // LagRemover/NetworkOptimizer 刻意不在此初始化 —— 由下方协调器组件经
            // Folia 兼容的 HubTaskScheduler 路径接管，见 BuiltInComponents）。
            // 放在 initialized=true 之后：MiliOptimizations 内部的
            // RegionTickBootstrap.init() 兜底调用会立即短路，无递归。
            try {
                fun.bm.mili.MiliOptimizations.init();
            } catch (Throwable t) {
                LOGGER.warn("[RegionTickPool] MiliOptimizations init failed (gated subsystems degraded)", t);
            }
            // Mili end - fix: 接入 MiliOptimizations 死代码入口

            // Mili start - empty world stripper: 无玩家世界的 tick 剥离门控（默认关闭）。
            try {
                EmptyWorldStripper.init();
            } catch (Throwable t) {
                LOGGER.warn("[RegionTickPool] EmptyWorldStripper init failed (stays disabled)", t);
            }
            // Mili end

            // Mili start - coordinator: 共享调度器已就绪 —— 启动全部协调器组件。
            // 组件按依赖拓扑序启动（scheduler → runtime → olinear-io / observability），
            // 此前这些组件由 MiliOptimizations.init() 负责，但那是死代码（无人调用），
            // 导致整个控制面（TPS 采集、IO 反馈环、策略广播）从未真正生效。
            try {
                fun.bm.mili.lmili.coordinator.MiliCoordinatorBootstrap.start();
            } catch (Throwable t) {
                LOGGER.warn("[RegionTickPool] Coordinator start failed (degraded)", t);
            }
            // Mili end

            LOGGER.info("[RegionTickPool] Initialization complete "
                    + "(shared scheduler={}, owner={}, DAG wired)",
                    scheduler.getClass().getSimpleName(),
                    String.valueOf(MiliSchedulerHolder.getOwner()));
        } catch (Throwable throwable) {
            LOGGER.error("[RegionTickPool] Initialization failed", throwable);
        }
    }

    /**
     * 关闭 RegionTick 子系统（不关闭共享 MiliScheduler —— 由唯一所有者负责）。
     *
     * <p>本方法在 {@code TickRegions.shutdown} 中先于
     * {@code MiliTickRegionScheduler.halt()} 调用，确保：
     * <ul>
     *   <li>公共 API 引用已注销（{@code Mili.scheduler()} 回到 Noop）</li>
     *   <li>RegionTickDispatcher 内部的 worker 池与 DAG 已停止</li>
     * </ul>
     * 之后唯一所有者调用 Holder.shutdown() 即可干净退出。</p>
     */
    public static synchronized void shutdown() {
        if (!initialized) return;
        initialized = false;
        try {
            RegionTickDispatcher dispatcher = RegionTickDispatcher.getInstance();
            if (dispatcher != null) {
                dispatcher.shutdown();
            }
            // P1/P4：dispatcher 停止提交后，再关闭 UnifiedRuntime 的 worker 池
            UnifiedRuntimeHolder.shutdown();
            // 不关闭 scheduler —— 它由 MiliTickRegionScheduler.halt() 关闭
            scheduler = null;
            Mili.resetScheduler();

            // Mili start - coordinator: 逆序停止全部组件（被依赖者先停）
            try {
                fun.bm.mili.lmili.coordinator.MiliCoordinatorBootstrap.shutdown();
            } catch (Throwable t) {
                LOGGER.warn("[RegionTickPool] Coordinator shutdown failed", t);
            }
            // Mili end

            // Mili start - empty world stripper: 清理残留世界状态
            try {
                EmptyWorldStripper.shutdown();
            } catch (Throwable t) {
                LOGGER.warn("[RegionTickPool] EmptyWorldStripper shutdown failed", t);
            }
            // Mili end

            LOGGER.info("[RegionTickPool] Shutdown complete (scheduler still alive, owned by MiliTickRegionScheduler)");
        } catch (Throwable throwable) {
            LOGGER.error("[RegionTickPool] Shutdown error", throwable);
        }
    }

    public static boolean isInitialized() { return initialized; }

    /**
     * 装配 P1 统一运行时与 P4 指标链（幂等；失败仅降级，不阻断启动）。
     *
     * <p>装配内容：</p>
     * <ol>
     *   <li>{@link UnifiedRuntimeHolder#install(int)} —— work-stealing worker 池、
     *       每 region 切片成本预测器、DeadlineScheduler；</li>
     *   <li>{@link DiagnosticsHolder#install} —— 长尾 Tick 诊断（§12），
     *       soft = 50ms（单 tick 目标帧时间），hard = 250ms；</li>
     *   <li>RuntimeMetrics → MiliRuntime 控制面面板
     *       （{@code MetricsController.wireRuntimeMetrics}，控制面未装配时跳过）；</li>
     *   <li>{@link RuntimeMetricsAdapter} → JMX（spark 接管后由其覆盖注册）。</li>
     * </ol>
     */
    private static void installUnifiedRuntime() {
        try {
            if (!fun.bm.mili.config.modules.experiment.RegionTickPoolConfig.useUnifiedRuntime) {
                LOGGER.info("[RegionTickPool] UnifiedRuntime disabled by config (legacy greedy path)");
                return;
            }

            final UnifiedRuntime unified = UnifiedRuntimeHolder.install(
                    fun.bm.mili.config.modules.experiment.RegionTickPoolConfig.getWorkerCount());

            if (DiagnosticsHolder.get() == null) {
                DiagnosticsHolder.install(new LongTailTickDiagnostics(
                        50_000_000L /* soft: 50ms */, 250_000_000L /* hard: 250ms */));
            }

            final RuntimeMetrics metrics = UnifiedRuntimeHolder.metrics();
            if (metrics != null) {
                // 控制面可能尚未装配（装配顺序：config → flusher → scheduler），
                // 两侧都做幂等接线：此处接一次，RuntimeBootstrap.onFlusherCreated 再补一次
                final MiliRuntime rt = MiliRuntimeHolder.get();
                if (rt != null) {
                    rt.metrics().wireRuntimeMetrics(metrics);
                }
                JmxRegistrar.register(new RuntimeMetricsAdapter(metrics, () -> {
                    final UnifiedRuntime u = UnifiedRuntimeHolder.get();
                    if (u == null) {
                        return new RuntimeMetricsAdapter.WorkerSnapshot(0, 0, 0, 0L, 0L, 0.0);
                    }
                    return new RuntimeMetricsAdapter.WorkerSnapshot(
                            u.getWorkerCount(), u.getActiveWorkerCount(), u.getIdleWorkerCount(),
                            u.getTotalSteals(), u.getTotalStealFailures(), u.getAverageUtilization());
                }));
            }
            LOGGER.info("[RegionTickPool] UnifiedRuntime wired (workers={}, slicing/stealing/long-tail/metrics live)",
                    unified.getWorkerCount());
        } catch (Throwable t) {
            // §6.2 fail-safe：P1/P4 装配失败不阻断数据面，回退旧路径
            LOGGER.warn("[RegionTickPool] UnifiedRuntime install failed (degraded to legacy path)", t);
        }
    }
}