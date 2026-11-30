package fun.bm.mili.lmili.coordinator;

import com.mojang.logging.LogUtils;
import fun.bm.mili.lmili.api.LMili;
import org.slf4j.Logger;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 协调器引导器 —— 在 server 启动路径上装配并启动 {@link MiliCoordinator}。
 *
 * <p><b>为什么放在这里</b>：此前组件生命周期由多处各自驱动
 * （{@code MiliOptimizations.init} 是死代码、{@code MiliRuntime.registerModule} 零调用），
 * 导致"看起来有架构、实际上没接线"。本类把<b>唯一</b>的接线点固定下来：
 *
 * <pre>
 *   ConfigManager.loadConfigFiles()   → 配置就绪
 *        └─ MiliCoordinatorBootstrap.install()   ← 组件注册（此时不启动）
 *   RegionTickBootstrap.init()        → 调度器就绪
 *        └─ MiliCoordinatorBootstrap.start()     ← 依赖序启动全部组件
 *   MinecraftServer.stopServer()      → 关服
 *        └─ MiliCoordinatorBootstrap.shutdown()  ← 逆序停止
 * </pre>
 *
 * <p><b>幂等</b>：install / start / shutdown 均可重复调用。
 */
public final class MiliCoordinatorBootstrap {

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final AtomicBoolean installed = new AtomicBoolean(false);
    private static final AtomicBoolean started = new AtomicBoolean(false);
    private static final AtomicBoolean shutDown = new AtomicBoolean(false);

    private MiliCoordinatorBootstrap() {
    }

    /**
     * 创建协调器并注册全部内置组件（幂等；<b>不</b>启动）。
     *
     * <p>此时配置已就绪但调度器可能尚未创建 —— 组件通过
     * {@link MiliComponent#dependencies()} 声明顺序，由协调器在启动时保证次序。
     */
    public static void install() {
        if (!installed.compareAndSet(false, true)) {
            return;
        }
        try {
            final MiliCoordinator coordinator = MiliCoordinatorHolder.getOrCreate();
            BuiltInComponents.registerAll(coordinator);

            // 暴露给插件侧
            LMili.installCoordinator(new CoordinatorBridge(coordinator));

            // Mili start - fix: 注册资源包事件派发器（早于 loadPlugins，保证第一次
            // PlayerResourcePackStatusEvent 时监听已就位）。失败仅降级不阻断启动。
            try {
                fun.bm.mili.lmili.thread.resourcepack.ResourcePackBootstrap.install();
            } catch (Throwable t) {
                LOGGER.warn("[CoordinatorBootstrap] resource-pack dispatcher install failed (degraded)", t);
            }
            // Mili end

            LOGGER.info("[CoordinatorBootstrap] Coordinator installed with {} components",
                    coordinator.components().size());
        } catch (Throwable t) {
            LOGGER.warn("[CoordinatorBootstrap] Coordinator install failed (degraded)", t);
        }
    }

    /**
     * 启动协调器（幂等）。
     *
     * <p>必须在调度器就绪后调用 —— 依赖 {@code scheduler} 能力的组件会校验该能力。
     */
    public static void start() {
        if (!installed.get()) {
            install();
        }
        if (!started.compareAndSet(false, true)) {
            return;
        }
        try {
            final MiliCoordinator coordinator = MiliCoordinatorHolder.get();
            if (coordinator == null) {
                LOGGER.warn("[CoordinatorBootstrap] No coordinator to start");
                return;
            }
            coordinator.start();
        } catch (Throwable t) {
            LOGGER.warn("[CoordinatorBootstrap] Coordinator start failed (degraded)", t);
        }
    }

    /**
     * 停止协调器（幂等；关服路径）。
     */
    public static void shutdown() {
        if (!shutDown.compareAndSet(false, true)) {
            return;
        }
        try {
            final MiliCoordinator coordinator = MiliCoordinatorHolder.get();
            if (coordinator != null) {
                coordinator.stop();
            }
            LOGGER.info("[CoordinatorBootstrap] Coordinator stopped");
        } catch (Throwable t) {
            LOGGER.warn("[CoordinatorBootstrap] Coordinator shutdown failed", t);
        }
    }

    /** 协调器是否已启动 */
    public static boolean isStarted() {
        return started.get();
    }

    /** 测试用：重置引导状态 */
    public static void resetForTest() {
        installed.set(false);
        started.set(false);
        shutDown.set(false);
    }
}
