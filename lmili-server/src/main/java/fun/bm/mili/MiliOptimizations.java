package fun.bm.mili;

import fun.bm.mili.bridge.ChunkRegionBridge;
import fun.bm.mili.chunk.MiliChunkSystem;
import fun.bm.mili.lmili.i18n.I18nManager;
import fun.bm.mili.lmili.thread.regiontick.RegionTickBootstrap;
import fun.bm.mili.config.modules.function.LanguageConfig;
import fun.bm.mili.config.modules.optimizations.ChunkSystemConfig;
import fun.bm.mili.config.modules.optimizations.NetworkOptimizerConfig;
import fun.bm.mili.config.modules.optimizations.VillagerOptimizerConfig;
import fun.bm.mili.utils.performance.LagRemover;
import fun.bm.mili.utils.network.AsyncKeepaliveManager;
import fun.bm.mili.utils.network.NetworkOptimizer;
import fun.bm.mili.villager.VillagerOptimizer;
import org.bukkit.plugin.Plugin;

import java.util.logging.Logger;

/**
 * Mili 优化系统总初始化入口
 * 管理所有优化子系统的生命周期:
 * - 区块系统 (ChunkSystem)
 * - 实体优化 (VillagerOptimizer)
 * - 网络优化 (NetworkOptimizer)
 * - 延迟缓解 (LagRemover)
 * - 调度器 (RegionTickPool — 永久启用)
 * - 国际化 (I18n)
 *
 * 历史上曾有 RegionBalancer / SmartRegionManager 两套独立均衡器，均已在本次配置清理中移除，
 * 相关职责统一收敛到 RegionTickPool（Mili 统一调度器）。
 */
public final class MiliOptimizations {
    private static final Logger LOGGER = Logger.getLogger("LMili");

    private MiliOptimizations() {}

    /**
     * 无插件初始化（服务器核心路径 —— 消除死代码入口）。
     *
     * <p><b>为什么需要</b>：LMili 是服务端核心（无 plugin.yml），进程里不存在
     * "Mili" Bukkit 插件，历史上 {@link #init(Plugin)} 因此<b>零调用者</b>。
     * 本重载借用任意已启用插件作为 listener 宿主（与
     * {@code EntityTickPerformanceConfig.onLoaded} 的既有回退模式一致），
     * 只接线「真正未被协调器覆盖且被配置门控」的子系统：</p>
     * <ul>
     *   <li>{@code EntityTickPerformanceConfig.setMiliPlugin} —— plugin 引用注入；</li>
     *   <li>{@code VillagerOptimizer.init} —— 门控 {@code VillagerOptimizerConfig.enabled}
     *       （默认 false，默认行为不变）；</li>
     *   <li>{@code MiliChunkSystem.init + ChunkRegionBridge.init} —— 门控
     *       {@code ChunkSystemConfig.enabled}（默认 false）。</li>
     * </ul>
     *
     * <p><b>刻意不接</b>（由协调器经 Folia 兼容路径接管，见
     * {@code BuiltInComponents}）：{@code LagRemover}（走 HubTaskScheduler 重载，
     * 若在此走插件路径会触发 Folia 不支持的 Bukkit 调度器）与
     * {@code NetworkOptimizer}（同上，见 BuiltInComponents 的 network 组件）。
     * 全部步骤 try-catch fail-safe（§6.2），任何一步失败仅日志不阻断启动。</p>
     */
    public static void init() {
        final Plugin host = resolveHostPlugin();
        initOptimizations(host, /* lagRemover= */ false, /* networkOptimizer= */ false);
    }

    /**
     * 解析可借用的 listener 宿主插件（best-effort，可为 null）。
     *
     * <p>优先 "Mili"（若未来以插件形态分发），否则任一已启用插件。
     * 服务器完全 headless / 无插件时返回 null（调用方需自行容忍）。</p>
     */
    public static Plugin resolveHostPlugin() {
        try {
            final Plugin mili = org.bukkit.Bukkit.getPluginManager().getPlugin("Mili");
            if (mili != null && mili.isEnabled()) {
                return mili;
            }
            for (final Plugin p : org.bukkit.Bukkit.getPluginManager().getPlugins()) {
                if (p.isEnabled()) {
                    return p;
                }
            }
        } catch (Throwable ignored) {
            // headless / 早期启动阶段 —— 无宿主可用
        }
        return null;
    }

    public static void init(Plugin plugin) {
        initOptimizations(plugin, /* lagRemover= */ true, /* networkOptimizer= */ true);
    }

    /**
     * 统一初始化体：{@link #init()}（服务器核心路径）与 {@link #init(Plugin)}
     * （插件形态分发）共用。{@code lagRemover}/{@code networkOptimizer} 标记控制
     * 这两个子系统是否在本路径初始化（协调器路径为 false，避免与 Folia 兼容
     * 初始化竞争 / 触发 Folia 不支持的 Bukkit 调度器）。
     */
    private static void initOptimizations(final Plugin plugin,
                                          final boolean lagRemover,
                                          final boolean networkOptimizer) {
        // 初始化国际化系统（使用 LanguageConfig.lang 配置）
        try {
            I18nManager.init(LanguageConfig.lang);
        } catch (Throwable t) {
            LOGGER.warning("[Mili] I18n init failed (degraded to default locale): " + t.getMessage());
        }

        // Mili: 提供 Mili plugin 实例给 EntityTickPerformanceConfig 的 Bukkit listener
        // 这样 listener 注册时不用走 Bukkit.getPluginManager().getPlugin("Mili") 间接查找
        if (plugin != null) {
            fun.bm.mili.config.modules.optimizations.EntityTickPerformanceConfig.setMiliPlugin(plugin);
        }

        // 核心延迟缓解 —— 仅插件形态路径（服务器核心路径由协调器经 HubTaskScheduler 接管）
        if (lagRemover) {
            LagRemover.init(plugin);
        }

        // 村民优化（配置门控，默认 false —— 默认行为不变）
        if (VillagerOptimizerConfig.enabled && plugin != null) {
            VillagerOptimizer.init(plugin);
        }

        // 区块系统（配置门控，默认 false —— 默认行为不变）
        // Mili start - fix: ChunkRegionBridge 不依赖 Bukkit plugin 宿主，此前与
        // MiliChunkSystem 一起被 `&& plugin != null` 门控，导致完全 headless 的核心路径
        // 即使开启 ChunkSystemConfig 也不会建立区块桥。
        if (ChunkSystemConfig.enabled) {
            if (plugin != null) {
                MiliChunkSystem.init(plugin);
            }
            ChunkRegionBridge.init();
        }
        // Mili end

        // Mili 统一调度器（RegionTickPool — 永久启用）
        //
        // 注意：单 runtime 修复后，RegionTickBootstrap.init() 也可由 TickRegions.start() 调用
        // （更早的时机，且 worker 线程已就绪）。此处调用仍保留作为兜底路径：init() 是幂等的。
        RegionTickBootstrap.init();

        // §11 P2-2 / §15 观测面：自动捕获 BukkitScheduler 上的外部 plugin 任务（修复
        // spark 等"看不到调度次数/处理次数"问题）。需 plugin owner；幂等，失败仅日志。
        try {
            fun.bm.mili.lmili.observability.AutoSchedulerCapture auto =
                    new fun.bm.mili.lmili.observability.AutoSchedulerCapture();
            auto.registerSelf(plugin);
        } catch (Throwable t) {
            LOGGER.warning("[Mili] AutoSchedulerCapture register failed: " + t.getMessage());
        }

        // 网络优化 —— 仅插件形态路径（服务器核心路径由协调器经 HubTaskScheduler 接管）
        if (networkOptimizer && NetworkOptimizerConfig.enabled) {
            NetworkOptimizer.init();
        }

        // 修复：使用 I18nManager.getCurrentLocale() 替换未定义的 locale 变量
        LOGGER.info("[LMili] Optimizations initialized (v5.0 — unified scheduler, locale=" + I18nManager.getCurrentLocale() + ")");
    }

    public static void shutdown() {
        AsyncKeepaliveManager.shutdown();
        if (ChunkSystemConfig.enabled) {
            MiliChunkSystem.shutdown();
            ChunkRegionBridge.shutdown();
        }
        if (VillagerOptimizerConfig.enabled) {
            VillagerOptimizer.shutdown();
        }
        LagRemover.shutdown();
        if (NetworkOptimizerConfig.enabled) {
            NetworkOptimizer.shutdown();
        }

        // Mili 统一调度器关闭
        RegionTickBootstrap.shutdown();

        // Mili start - fix: 受管内部执行器统一兜底收尾 —— 改造前若干后台/清理
        // scheduler（如区域任务 ID 注册表）不在任何关闭路径上，关服后仍残留线程。
        try {
            fun.bm.mili.lmili.runtime.exec.ManagedExecutors.shutdownAll();
        } catch (Throwable t) {
            LOGGER.warning("[Mili] ManagedExecutors shutdown failed: " + t.getMessage());
        }
        // Mili end

        LOGGER.info("[LMili] All optimizations shutdown");
    }
}
