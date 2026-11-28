package fun.bm.mili.lmili.commands.control;

import fun.bm.mili.lmili.api.coordinator.ComponentState;
import fun.bm.mili.lmili.api.coordinator.CoordinatorComponent;
import org.bukkit.command.CommandSender;
import org.jetbrains.annotations.NotNull;
import org.leavesmc.leaves.command.CommandContext;

/**
 * /lmili control components —— 中心协调器组件清单（只读；权限 lmili.control.read）。
 *
 * <p>回答一个此前无解的问题："server 里的内部子系统<b>到底哪些在跑</b>？"
 * 此前组件生命周期是死代码，既没有接线也没有可观测出口 ——
 * 组件失败或未启动都没有任何人知道。
 */
public class ComponentsSubcommand extends ControlSubcommand {

    public ComponentsSubcommand(ControlCommand parent) {
        super("components", parent);
    }

    @Override
    protected String requiredPermission() {
        return ControlCommand.PERM_READ;
    }

    @Override
    public boolean execute(@NotNull CommandContext context) {
        final CommandSender sender = context.getSender();
        final fun.bm.mili.lmili.coordinator.MiliCoordinator hub =
                fun.bm.mili.lmili.coordinator.MiliCoordinatorHolder.get();
        if (hub == null) {
            reply(sender, "[Control] Coordinator not installed", 255, 85, 0);
            return true;
        }
        try {
            final fun.bm.mili.lmili.api.coordinator.CoordinatorHealth health = hub.health();
            reply(sender, String.format("=== Mili Coordinator (%d components, %d started, %d failed) ===",
                    health.total(), health.started(), health.failed()), 85, 255, 255);
            if (health.total() == 0) {
                reply(sender, "  (no components registered)", 255, 255, 255);
                return true;
            }
            for (final CoordinatorComponent c : hub.components()) {
                final int r;
                final int g;
                final int b;
                if (c.state() == ComponentState.FAILED) {
                    r = 255;
                    g = 85;
                    b = 0;
                } else if (c.state().isActive()) {
                    r = 85;
                    g = 255;
                    b = 85;
                } else {
                    r = 255;
                    g = 255;
                    b = 255;
                }
                final StringBuilder sb = new StringBuilder();
                sb.append("  - ").append(c.id()).append("  ").append(c.state());
                if (c.dependsOn() != null && !c.dependsOn().isEmpty()) {
                    sb.append("  deps=").append(String.join(",", c.dependsOn()));
                }
                if (c.detail() != null && !c.detail().isEmpty()) {
                    sb.append("  ").append(c.detail());
                }
                reply(sender, sb.toString(), r, g, b);
            }
        } catch (Throwable t) {
            reply(sender, "[Control] components error: " + t, 255, 0, 0);
        }
        return true;
    }
}
