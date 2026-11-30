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
        final HubTaskScheduler tasks = ctx.requireCapability(CAP_TASKS);
        this.manager.start(tasks);
        ctx.provide(CAP_NEXUS, this.manager);
        if (this.manager.isEnabled()) {
            LOGGER.info("[Nexus] coordinator component ready");
        } else {
            LOGGER.info("[Nexus] coordinator component installed but disabled by config");
        }
    }

    @Override
    public void onStop(final CoordinatorContext ctx) {
        try {
            this.manager.shutdown();
        } catch (final Throwable t) {
            LOGGER.warn("[Nexus] shutdown failed: {}", t.toString());
        }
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
