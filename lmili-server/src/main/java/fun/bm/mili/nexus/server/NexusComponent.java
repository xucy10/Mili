package fun.bm.mili.nexus.server;

import com.mojang.logging.LogUtils;
import fun.bm.mili.lmili.coordinator.CoordinatorContext;
import fun.bm.mili.lmili.coordinator.HubTaskScheduler;
import fun.bm.mili.lmili.coordinator.MiliComponent;
import org.slf4j.Logger;

import java.util.Set;

/**
 * Nexus 协调器组件 —— 把会话管理器挂进 LMili 统一生命周期。
 *
 * <p>依赖 {@code tasks}（HubTaskScheduler）：计算任务与看门狗走该设施，
 * 不触碰 Bukkit 调度器。停止顺序由协调器保证（被依赖者后停）。
 */
public final class NexusComponent implements MiliComponent {

    /** 能力标识：Nexus 管理器实例。 */
    public static final String CAP_NEXUS = "nexus";

    private static final Logger LOGGER = LogUtils.getLogger();

    private final NexusManager manager = new NexusManager();

    /**
     * Nexus 专用调度器（Mili start - fix）。
     *
     * <p>改造前 Nexus 的计算任务/看门狗/清理器与 LagRemover、NetworkOptimizer、reaper
     * 共用同一条单线程 {@code HubTaskScheduler}：任一慢任务都会阻塞其余组件（互相污染）。
     * 现在 Nexus 持有独立实例，与公共 hub 隔离；关闭时先停会话再停调度器。</p>
     */
    private HubTaskScheduler computeScheduler;

    @Override
    public String id() {
        return "nexus";
    }

    @Override
    public Set<String> dependencies() {
        return Set.of("tasks");
    }

    /** {@link #requires()} 的能力标识；与 coordinator 包内 {@code BuiltInComponents.CAP_TASKS} 同值。 */
    private static final String CAP_TASKS = "tasks";

    @Override
    public Set<String> requires() {
        return Set.of(CAP_TASKS);
    }

    @Override
    public Set<String> provides() {
        return Set.of(CAP_NEXUS);
    }

    @Override
    public void onStart(final CoordinatorContext ctx) {
        // Mili start - fix: 使用 Nexus 专用调度器，不再与公共 hub 共享单线程
        this.computeScheduler = new HubTaskScheduler("Mili-NexusCompute");
        this.manager.start(this.computeScheduler);
        ctx.provide(CAP_NEXUS, this.manager);
        if (this.manager.isEnabled()) {
            LOGGER.info("[Nexus] coordinator component ready");
        } else {
            LOGGER.info("[Nexus] coordinator component installed but disabled by config");
        }
    }

    /**
     * Mili start - fix（S-34）：onStart 中途失败时的资源回滚。
     *
     * <p>改造前 {@code computeScheduler} 先创建、随后 {@code manager.start} 可能抛异常，
     * 而协调器对启动失败组件不一定调 onStop —— 专用调度器与已建会话会残留。
     * 这里把「停止会话 + 关闭调度器」做成可重入的回滚路径。</p>
     */
    @Override
    public void onRollback(final CoordinatorContext ctx) {
        rollbackResources();
    }

    private void rollbackResources() {
        try {
            this.manager.shutdown();
        } catch (final Throwable t) {
            LOGGER.warn("[Nexus] rollback: manager shutdown failed: {}", t.toString());
        }
        if (this.computeScheduler != null) {
            try {
                this.computeScheduler.close();
            } catch (final Throwable t) {
                LOGGER.warn("[Nexus] rollback: scheduler close failed: {}", t.toString());
            }
            this.computeScheduler = null;
        }
    }

    @Override
    public void onStop(final CoordinatorContext ctx) {
        // 与会话关闭、调度器关闭共用同一可重入路径（manager.shutdown 自身幂等）
        rollbackResources();
    }

    @Override
    public String healthDetail() {
        return this.manager.isEnabled()
                ? "running, " + this.manager.diagnostics()
                : "disabled/stopped";
    }

    public NexusManager manager() {
        return this.manager;
    }
}
