package fun.bm.mili;

import fun.bm.mili.bridge.ChunkRegionBridge;
import fun.bm.mili.chunk.MiliChunkSystem;
import fun.bm.mili.config.modules.experiment.RegionBalancerConfig;
import fun.bm.mili.config.modules.optimizations.ChunkSystemConfig;
import fun.bm.mili.config.modules.optimizations.NetworkOptimizerConfig;
import fun.bm.mili.config.modules.optimizations.TechnicalMCOptimizerConfig;
import fun.bm.mili.config.modules.optimizations.VillagerOptimizerConfig;
import fun.bm.mili.utils.*;
import fun.bm.mili.villager.VillagerOptimizer;
import org.bukkit.plugin.Plugin;

import java.util.logging.Logger;

/**
 * Mili 优化系统总初始化入口
 * 管理所有优化子系统的生命周期:
 * - 区块/区域管理 (ChunkSystem, RegionBalancer, SmartRegionManager)
 * - 实体优化 (VillagerOptimizer, EntityDirtyTracker)
 * - 网络优化 (NetworkOptimizer)
 * - 生电优化 (TechnicalMCOptimizer)
 * - 延迟缓解 (LagRemover)
 */
public final class MiliOptimizations {
    private static final Logger LOGGER = Logger.getLogger("Mili");

    private MiliOptimizations() {}

    public static void init(Plugin plugin) {
        // 核心延迟缓解
        initModule("LagRemover", () -> LagRemover.init(plugin));

        // 村民优化
        if (VillagerOptimizerConfig.enabled) {
            initModule("VillagerOptimizer", () -> VillagerOptimizer.init(plugin));
        }

        // 区块系统
        if (ChunkSystemConfig.enabled) {
            initModule("MiliChunkSystem", () -> MiliChunkSystem.init(plugin));
        }

        // Mili start - 跨区事件分发器：只要配置启用就必须启动，否则 submit 的事件
        // 只进不出（inboundQueue 无界）。不依赖 Rust 运行时是否启用。
        if (fun.bm.mili.config.modules.experiment.CrossRegionHelperConfig.enabled) {
            initModule("CrossRegionHelper", fun.bm.mili.utils.CrossRegionHelper::init);
        }
        // Mili end

        // 区域管理
        if (RegionBalancerConfig.enabled || ChunkSystemConfig.enabled) {
            initModule("ChunkRegionBridge", ChunkRegionBridge::init);
        }
        if (RegionBalancerConfig.enabled) {
            initModule("RegionBalancer", RegionBalancer::init);
            initModule("SmartRegionManager", SmartRegionManager::init);
        }

        // 网络优化
        if (NetworkOptimizerConfig.enabled) {
            initModule("NetworkOptimizer", NetworkOptimizer::init);
        }

        // 生电优化
        if (TechnicalMCOptimizerConfig.enabled) {
            initModule("TechnicalMCOptimizer", TechnicalMCOptimizer::init);
        }

        // Mili start - fix: 单个子系统初始化失败不得中断其余子系统（否则一个模块抛异常
        // 就会让整个优化栈静默不生效）。失败只 WARN，最后一行初始化日志必然可达。
        LOGGER.info("[Mili] Optimizations initialized (v3.1)");
        // Mili end
    }

    /** 逐模块隔离初始化：捕获 Throwable（含 Error），失败记 WARN 后继续。 */
    private static void initModule(String name, Runnable action) {
        try {
            action.run();
        } catch (Throwable t) {
            LOGGER.log(java.util.logging.Level.WARNING,
                    "[Mili] Optimization module failed to initialize: " + name, t);
        }
    }

    public static void shutdown() {
        AsyncKeepaliveManager.shutdown(); // Mili - graceful shutdown of async keepalive scheduler
        // Mili start - fix: only shutdown subsystems that were initialized (config enabled)
        if (ChunkSystemConfig.enabled) {
            MiliChunkSystem.shutdown();
        }
        if (VillagerOptimizerConfig.enabled) {
            VillagerOptimizer.shutdown();
        }
        LagRemover.shutdown();
        if (RegionBalancerConfig.enabled) {
            RegionBalancer.shutdown();
            SmartRegionManager.shutdown();
        }
        if (RegionBalancerConfig.enabled || ChunkSystemConfig.enabled) {
            ChunkRegionBridge.shutdown();
        }
        if (NetworkOptimizerConfig.enabled) {
            NetworkOptimizer.shutdown();
        }
        if (TechnicalMCOptimizerConfig.enabled) {
            TechnicalMCOptimizer.shutdown();
        }
        // Mili end

        LOGGER.info("[Mili] All optimizations shutdown");
    }
}