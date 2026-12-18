package fun.bm.mili.lmili.coordinator;

import com.mojang.logging.LogUtils;
import fun.bm.mili.api.PluginThreadMonitor;
import fun.bm.mili.api.SchedulerSecurityManager;
import fun.bm.mili.api.SecurityPolicy;
import fun.bm.mili.api.UnifiedSchedulerAPI;
import fun.bm.mili.config.modules.function.RegionFormatConfig;
import fun.bm.mili.lmili.enums.EnumRegionFormat;
import fun.bm.mili.lmili.observability.JmxRegistrar;
import fun.bm.mili.lmili.observability.LongTailEventBridge;
import fun.bm.mili.lmili.observability.RuntimeMetricsAdapter;
import fun.bm.mili.lmili.observability.SparkSamplerBridge;
import fun.bm.mili.lmili.runtime.MiliRuntime;
import fun.bm.mili.lmili.runtime.MiliRuntimeHolder;
import fun.bm.mili.lmili.runtime.RuntimeBootstrap;
import fun.bm.mili.lmili.runtime.diagnostics.DiagnosticsHolder;
import fun.bm.mili.lmili.runtime.io.FlushPriority;
import fun.bm.mili.lmili.runtime.io.IOState;
import fun.bm.mili.lmili.runtime.io.IOStateProbe;
import fun.bm.mili.lmili.thread.runtime.UnifiedRuntimeHolder;
import fun.bm.mili.lmili.thread.runtime.diagnostics.LongTailTickDiagnostics;
import fun.bm.mili.lmili.thread.scheduler.MiliSchedulerHolder;
import fun.bm.mili.lmili.thread.scheduler.api.MiliScheduler;
import org.slf4j.Logger;

import java.util.Set;

/**
 * 内置组件集合 —— 把 server 内部真实子系统注册到 {@link MiliCoordinator}。
 *
 * <p>组件清单与能力：
 * <table border="1">
 *   <caption>组件与能力</caption>
 *   <tr><th>组件 id</th><th>职责</th><th>提供能力</th><th>依赖</th></tr>
 *   <tr><td>{@code scheduler}</td><td>共享 MiliScheduler 生命周期</td>
 *       <td>{@code scheduler}</td><td>—</td></tr>
 *   <tr><td>{@code runtime}</td><td>自适应运行时 + 策略控制面</td>
 *       <td>{@code runtime} / {@code policy}</td><td>{@code scheduler}</td></tr>
 *   <tr><td>{@code olinear-io}</td><td>OLinear region 文件 IO 反馈环</td>
 *       <td>{@code io.probe}</td><td>{@code runtime}</td></tr>
 *   <tr><td>{@code observability}</td><td>JMX / 观测面 / 线程后端</td>
 *       <td>{@code observability}</td><td>{@code runtime}</td></tr>
 * </table>
 *
 * <p><b>能力机制的价值</b>：此前各子系统只能靠静态单例互相调用
 * （{@code MiliRuntimeHolder.get()} / {@code MiliSchedulerHolder.get()}），
 * 装配顺序一错就 NPE。改为能力注册后，依赖关系被<b>显式声明</b>，
 * 协调器在启动前校验，缺失即 fail-fast 报错而非运行期空指针。
 */
final class BuiltInComponents {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 能力标识：共享调度器 */
    static final String CAP_SCHEDULER = "scheduler";
    /** 能力标识：自适应运行时 */
    static final String CAP_RUNTIME = "runtime";
    /** 能力标识：策略控制器 */
    static final String CAP_POLICY = "policy";
    /** 能力标识：IO 状态探针 */
    static final String CAP_IO_PROBE = "io.probe";
    /** 能力标识：观测面 */
    static final String CAP_OBSERVABILITY = "observability";
    /** 能力标识：协调器周期任务调度器（Folia 下真正可用的定时任务原语） */
    static final String CAP_TASKS = "tasks";

    private BuiltInComponents() {
    }

    /**
     * 能力缺口诊断（fail-open）—— 启动时用 {@link CoordinatorContext#hasCapability}
     * 校验依赖能力，缺失仅记录告警，不阻断启动。
     *
     * <p>与 {@link MiliComponent#requires()} 的 fail-fast 校验互补：requires 保证
     * 关键能力在场（缺失即 FAILED），本方法覆盖"软依赖"场景 —— 缺失时组件照常
     * 启动，只是相关功能降级，由日志暴露装配问题。
     */
    private static void warnMissingCapabilities(final CoordinatorContext ctx,
                                                final String componentId,
                                                final String... capabilities) {
        for (final String capability : capabilities) {
            if (!ctx.hasCapability(capability)) {
                LOGGER.warn("[Coordinator] component '{}' missing capability '{}' (degraded, fail-open)",
                        componentId, capability);
            }
        }
    }

    /** 注册全部内置组件（幂等由调用方保证） */
    static void registerAll(final MiliCoordinator coordinator) {
        registerTasks(coordinator);
        registerScheduler(coordinator);
        registerRuntime(coordinator);
        registerOLinearIo(coordinator);
        registerObservability(coordinator);
        registerPerformance(coordinator);
        registerNetwork(coordinator);
        registerNexus(coordinator);
    }

    // ================= tasks =================

    /**
     * 周期任务调度器组件 —— Folia 下真正可用的定时任务原语。
     *
     * <p>项目里原有的两条周期任务路径都不可用：
     * {@code Bukkit.getScheduler()} 在 Folia 下直接抛异常，
     * {@code LMiliGlobalRegionScheduler.runAtFixedRate} 则是"仅执行一次"的简化实现。
     * 本组件提供的 {@link HubTaskScheduler} 基于独立虚拟线程，不依赖任何 Bukkit 调度器。
     */
    private static void registerTasks(final MiliCoordinator coordinator) {
        coordinator.register(new MiliComponent() {
            private HubTaskScheduler scheduler;

            @Override
            public String id() {
                return "tasks";
            }

            @Override
            public Set<String> provides() {
                return Set.of(CAP_TASKS);
            }

            @Override
            public void onStart(final CoordinatorContext ctx) {
                this.scheduler = new HubTaskScheduler("Mili-HubTask");
                ctx.provide(CAP_TASKS, this.scheduler);
                LOGGER.info("[Coordinator] tasks component ready");
            }

            @Override
            public void onStop(final CoordinatorContext ctx) {
                if (this.scheduler != null) {
                    this.scheduler.close();
                    this.scheduler = null;
                }
            }

            @Override
            public String healthDetail() {
                return this.scheduler == null || this.scheduler.isClosed() ? "closed" : "active";
            }
        });
    }

    // ================= scheduler =================

    private static void registerScheduler(final MiliCoordinator coordinator) {
        coordinator.register(new MiliComponent() {
            @Override
            public String id() {
                return "scheduler";
            }

            @Override
            public Set<String> dependencies() {
                return Set.of("tasks");
            }

            @Override
            public Set<String> provides() {
                return Set.of(CAP_SCHEDULER);
            }

            @Override
            public void onStart(final CoordinatorContext ctx) throws Exception {
                warnMissingCapabilities(ctx, "scheduler", CAP_TASKS);
                final MiliScheduler scheduler = MiliSchedulerHolder.get();
                if (scheduler == null) {
                    // 调度器尚未创建（极早期启动路径）—— 不失败，让依赖它的组件
                    // 通过 requires() 校验自然暴露问题，而不是在此处抛 NPE。
                    throw new IllegalStateException("Shared MiliScheduler not yet created");
                }
                ctx.provide(CAP_SCHEDULER, scheduler);
                LOGGER.info("[Coordinator] scheduler component ready (owner={})",
                        MiliSchedulerHolder.getOwner());
            }

            @Override
            public String healthDetail() {
                final MiliScheduler scheduler = MiliSchedulerHolder.get();
                return scheduler == null ? "not created" : "owner=" + MiliSchedulerHolder.getOwner();
            }
        });
    }

    // ================= runtime =================

    private static void registerRuntime(final MiliCoordinator coordinator) {
        coordinator.register(new MiliComponent() {
            @Override
            public String id() {
                return "runtime";
            }

            @Override
            public Set<String> dependencies() {
                return Set.of("scheduler");
            }

            @Override
            public Set<String> requires() {
                return Set.of(CAP_SCHEDULER);
            }

            @Override
            public Set<String> provides() {
                return Set.of(CAP_RUNTIME, CAP_POLICY);
            }

            @Override
            public void onStart(final CoordinatorContext ctx) throws Exception {
                warnMissingCapabilities(ctx, "runtime", CAP_SCHEDULER);
                // 解耦：此前 MiliRuntime 只在 OLinear region 格式下才被创建
                // （RegionFormatConfig.onLoaded → RuntimeBootstrap.onFlusherCreated），
                // 导致 MCA 用户完全没有控制面。此处无条件创建。
                final MiliRuntime runtime = MiliRuntimeHolder.getOrCreate();
                runtime.bindScheduler(ctx.requireCapability(CAP_SCHEDULER));

                ctx.provide(CAP_RUNTIME, runtime);
                ctx.provide(CAP_POLICY, runtime.policy());

                // 让 MiliRuntime 的模块机制真正生效（此前 registerModule 零调用）
                registerRuntimeModules(runtime, ctx);

                LOGGER.info("[Coordinator] runtime component ready (modules={})",
                        runtime.moduleNames().size());
            }

            @Override
            public void onStop(final CoordinatorContext ctx) {
                // MiliRuntime.shutdown() 此前生产代码零调用 —— IO 排水（drainForShutdown）
                // 与策略冻结从未执行，关服时可能有未落盘的 region 数据。
                // 现在由协调器在逆序停止阶段调用（组件停止先于 scheduler 关闭）。
                final MiliRuntime runtime = MiliRuntimeHolder.get();
                if (runtime == null) {
                    return;
                }
                try {
                    runtime.shutdown(java.time.Duration.ofSeconds(10));
                } catch (Throwable t) {
                    LOGGER.warn("[Coordinator] Runtime shutdown failed", t);
                }
            }

            @Override
            public String healthDetail() {
                final MiliRuntime runtime = MiliRuntimeHolder.get();
                return runtime == null ? "not created" : "modules=" + runtime.moduleNames().size();
            }
        });
    }

    /**
     * 注册真实的 RuntimeModule 实现 —— 让 {@code onPolicyChange} /
     * {@code onRuntimeStart} / {@code onRuntimeShutdown} 三个回调<b>真正被触发</b>。
     *
     * <p>此前 {@code RuntimeModule} 契约全仓零实现，模块表恒为空，
     * 意味着策略变更<b>从未</b>广播给任何组件。
     */
    private static void registerRuntimeModules(final MiliRuntime runtime,
                                               final CoordinatorContext ctx) {
        try {
            runtime.registerModule("olinear-io", new OLinearRuntimeModule());
            runtime.registerModule("scheduler-control", new SchedulerControlRuntimeModule());
            runtime.registerModule("entity-control", new EntityControlRuntimeModule());
        } catch (Throwable t) {
            LOGGER.warn("[Coordinator] Failed to register runtime modules", t);
        }
    }

    // ================= olinear-io =================

    private static void registerOLinearIo(final MiliCoordinator coordinator) {
        coordinator.register(new MiliComponent() {
            @Override
            public String id() {
                return "olinear-io";
            }

            @Override
            public Set<String> dependencies() {
                return Set.of("runtime");
            }

            @Override
            public Set<String> provides() {
                return Set.of(CAP_IO_PROBE);
            }

            @Override
            public void onStart(final CoordinatorContext ctx) throws Exception {
                warnMissingCapabilities(ctx, "olinear-io", CAP_RUNTIME);
                final MiliRuntime runtime = ctx.requireCapability(CAP_RUNTIME);
                // IO 探针能力：无论当前 region 格式是什么都可用。
                // MCA 格式下 bridge 没有 flusher，sample() 返回中性值 —— 这是正确的
                // fail-safe 语义（IO 反馈环在 MCA 下本就无意义）。
                final IOStateProbe probe = runtime.io().bridge();
                ctx.provide(CAP_IO_PROBE, probe);

                // 若 OLinear 格式已就绪，flusher 已在 RegionFormatConfig.onLoaded 中
                // 通过 RuntimeBootstrap.onFlusherCreated 晚绑定；此处补一次确保不漏。
                final fun.bm.mili.lmili.utils.OptimizedLinearRegionFileFlusher flusher =
                        RegionFormatConfig.olinearFlusher;
                if (flusher != null) {
                    runtime.io().attachFlusher(flusher);
                }

                LOGGER.info("[Coordinator] olinear-io component ready (format={}, flusher={})",
                        RegionFormatConfig.regionFormat,
                        flusher != null ? "bound" : "absent");
            }

            @Override
            public String healthDetail() {
                final MiliRuntime runtime = MiliRuntimeHolder.get();
                if (runtime == null) {
                    return "runtime absent";
                }
                final IOState state = runtime.io().latestState();
                return "format=" + RegionFormatConfig.regionFormat
                        + ", queue=" + state.queueDepth()
                        + ", level=" + state.level();
            }
        });
    }

    // ================= performance =================

    /**
     * 性能治理组件 —— 启用延迟缓解（LagRemover）与真实 TPS 采样。
     *
     * <p><b>修复的核心缺陷</b>：此前 {@code LagRemover.init(plugin)} 走
     * {@code BukkitRunnable#runTaskTimer} 路径，在 Folia 下<b>必然抛异常</b>，
     * 因此它连同 {@code TPSTracker} 一起从未启动 ⇒ 整个控制面读到恒定的假 TPS 20.0。
     *
     * <p>本组件走 Folia 兼容路径：用协调器的 {@link HubTaskScheduler}（独立虚拟线程）
     * 替代 Bukkit 调度器；TPS 数据由 Mili 调度器的真实全局 tick 流提供。
     */
    private static void registerPerformance(final MiliCoordinator coordinator) {
        coordinator.register(new MiliComponent() {
            @Override
            public String id() {
                return "performance";
            }

            @Override
            public Set<String> dependencies() {
                return Set.of("tasks", "scheduler");
            }

            @Override
            public Set<String> requires() {
                return Set.of(CAP_TASKS);
            }

            @Override
            public void onStart(final CoordinatorContext ctx) throws Exception {
                warnMissingCapabilities(ctx, "performance", CAP_TASKS);
                final HubTaskScheduler tasks = ctx.requireCapability(CAP_TASKS);
                // Folia 兼容初始化：不依赖 Bukkit 调度器
                try {
                    fun.bm.mili.utils.performance.LagRemover.init(tasks);
                    LOGGER.info("[Coordinator] performance component ready (Folia-safe path)");
                } catch (Throwable t) {
                    // 性能治理是可选增强，失败不影响其它组件
                    LOGGER.warn("[Coordinator] performance component degraded: " + t);
                }
            }

            @Override
            public void onStop(final CoordinatorContext ctx) {
                try {
                    fun.bm.mili.utils.performance.LagRemover.shutdown();
                } catch (Throwable t) {
                    LOGGER.warn("[Coordinator] performance shutdown failed", t);
                }
            }

            @Override
            public String healthDetail() {
                return String.format("tps=%.2f", fun.bm.mili.utils.performance.TPSTracker.getTPS());
            }
        });
    }

    // ================= network =================

    /**
     * 网络优化组件 —— 启用网络层节流与自适应压缩。
     *
     * <p>此前 {@code NetworkOptimizer.init()} 依赖
     * {@code JavaPlugin.getProvidingPlugin(...)}（在服务端核心里必然抛
     * {@link IllegalStateException}）与 {@code Bukkit.getScheduler()}（Folia 下抛异常），
     * 因此从未启动。
     */
    private static void registerNetwork(final MiliCoordinator coordinator) {
        coordinator.register(new MiliComponent() {
            @Override
            public String id() {
                return "network";
            }

            @Override
            public Set<String> dependencies() {
                return Set.of("tasks");
            }

            @Override
            public Set<String> requires() {
                return Set.of(CAP_TASKS);
            }

            @Override
            public void onStart(final CoordinatorContext ctx) throws Exception {
                warnMissingCapabilities(ctx, "network", CAP_TASKS);
                final HubTaskScheduler tasks = ctx.requireCapability(CAP_TASKS);
                try {
                    fun.bm.mili.utils.network.NetworkOptimizer.init(tasks);
                    LOGGER.info("[Coordinator] network component ready (Folia-safe path)");
                } catch (Throwable t) {
                    LOGGER.warn("[Coordinator] network component degraded: " + t);
                }
            }

            @Override
            public void onStop(final CoordinatorContext ctx) {
                try {
                    fun.bm.mili.utils.network.NetworkOptimizer.shutdown();
                } catch (Throwable t) {
                    LOGGER.warn("[Coordinator] network shutdown failed", t);
                }
            }
        });
    }

    // ================= observability =================

    private static void registerObservability(final MiliCoordinator coordinator) {
        coordinator.register(new MiliComponent() {
            @Override
            public String id() {
                return "observability";
            }

            @Override
            public Set<String> dependencies() {
                return Set.of("runtime");
            }

            @Override
            public Set<String> provides() {
                return Set.of(CAP_OBSERVABILITY);
            }

            @Override
            public void onStart(final CoordinatorContext ctx) throws Exception {
                warnMissingCapabilities(ctx, "observability", CAP_RUNTIME);
                // 装配 JMX / capture / threading backend（此前只在 OLinear 路径被触发）
                RuntimeBootstrap.installObservability();

                // 缺口接入 1：UnifiedSchedulerAPI.initialize 此前零调用 ——
                // securityManager / threadMonitor 恒 null，调度权限门禁失效。
                //
                // Mili start - fix: 默认启用强制策略（strict）。改造前此处固定 audit 模式，
                // 且 SecurityPolicy 全仓无引用（死配置），违规只记录不拦截，无法防止
                // 其他组件污染统一任务管理器。现在默认 enforce，并留一个明确的
                // 降级开关：-Dlmili.security.policy=permissive 回退到仅审计。
                try {
                    final boolean permissive = "permissive".equalsIgnoreCase(
                            System.getProperty("lmili.security.policy", "strict"));
                    final SecurityPolicy policy = permissive
                            ? SecurityPolicy.permissive() : SecurityPolicy.strict();
                    final SchedulerSecurityManager securityManager =
                            new SchedulerSecurityManager(policy.isEnforceMode());
                    securityManager.applyPolicy(policy);
                    UnifiedSchedulerAPI.initialize(securityManager, new PluginThreadMonitor(securityManager));
                    LOGGER.info("[Coordinator] UnifiedSchedulerAPI initialized (policy enforce={})",
                            policy.isEnforceMode());
                } catch (Throwable t) {
                    LOGGER.warn("[Coordinator] UnifiedSchedulerAPI initialize failed (permission gate stays passive)", t);
                }

                // 缺口接入 2：LongTailEventBridge 此前从未实例化 ——
                // 插件 API LMili.longTailEvents() 恒 null。诊断未装配时跳过
                // （bridge 对 null source 不会挂到 LMili，装了也拿不到数据）。
                try {
                    final LongTailTickDiagnostics diagnostics = DiagnosticsHolder.get();
                    if (diagnostics != null) {
                        new LongTailEventBridge(diagnostics);
                        LOGGER.info("[Coordinator] LongTailEventBridge installed (plugin API longTailEvents live)");
                    } else {
                        LOGGER.info("[Coordinator] LongTailEventBridge skipped: long-tail diagnostics not installed");
                    }
                } catch (Throwable t) {
                    LOGGER.warn("[Coordinator] LongTailEventBridge install failed", t);
                }

                // 缺口接入 3：SparkSamplerBridge.publish 此前零调用。UnifiedRuntime
                // 路径（RegionTickBootstrap）已注册带 worker 计数的更丰富 MXBean，
                // 仅在 JMX 尚未注册时兜底发布，避免用降级 adapter 覆盖它。
                try {
                    if (JmxRegistrar.registeredName() == null) {
                        final boolean published = SparkSamplerBridge.publish(
                                new RuntimeMetricsAdapter(UnifiedRuntimeHolder.metrics()));
                        LOGGER.info("[Coordinator] SparkSamplerBridge fallback publish ok={}", published);
                    }
                } catch (Throwable t) {
                    LOGGER.warn("[Coordinator] SparkSamplerBridge publish failed", t);
                }

                ctx.provide(CAP_OBSERVABILITY, Boolean.TRUE);
                LOGGER.info("[Coordinator] observability component ready");
            }
        });
    }

    // ================= nexus =================

    /**
     * Nexus 组件 —— 服务端—客户端协同基础设施（自定义负载通道 lmili:nexus）。
     *
     * <p>依赖 {@code tasks}（HubTaskScheduler）承载计算任务与超时看门狗；
     * 关闭时由协调器逆序调用 {@code onStop}，保证会话在调度器关闭前被清理。
     * 配置 {@code nexus.enabled=false} 时装配但不启动（fail-safe，不阻断服务器）。
     */
    private static void registerNexus(final MiliCoordinator coordinator) {
        coordinator.register(new fun.bm.mili.nexus.server.NexusComponent());
    }
}
