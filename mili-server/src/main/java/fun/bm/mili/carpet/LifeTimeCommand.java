package fun.bm.mili.carpet;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.jetbrains.annotations.NotNull;
import org.leavesmc.leaves.command.CommandContext;
import org.leavesmc.leaves.command.RootNode;

/**
 * {@code /lifetime} - show how long entities of each type have been living
 * (Carpet TIS {@code commandLifeTime}, condensed to a summary view).
 */
public class LifeTimeCommand extends RootNode {
    private final String PERM_BASE;

    public LifeTimeCommand() {
        super("lifetime", "mili.commands.lifetime");
        this.PERM_BASE = "mili.commands.lifetime";
    }

    @Override
    protected boolean execute(@NotNull CommandContext context) throws CommandSyntaxException {
        CommandSender sender = context.getSender();
        if (!LifeTimeTracker.enabled) {
            sender.sendMessage(Component.join(JoinConfiguration.noSeparators(),
                    Component.text("Lifetime tracker: ", NamedTextColor.GRAY),
                    Component.text(false, NamedTextColor.GRAY)));
            return true;
        }
        if (LifeTimeTracker.stats().isEmpty()) {
            sender.sendMessage(Component.text("No entities recorded yet.", NamedTextColor.GRAY));
            return true;
        }
        for (var entry : LifeTimeTracker.stats().entrySet()) {
            LifeTimeTracker.Stats stats = entry.getValue();
            if (stats.count == 0L) {
                continue;
            }
            sender.sendMessage(Component.text().append(
                    Component.text(entry.getKey().name(), NamedTextColor.AQUA),
                    Component.text(String.format(java.util.Locale.US,
                            ": n=%d avg=%.1f gt max=%d min=%d",
                            stats.count, stats.average(), stats.maxTicks,
                            stats.minTicks == Long.MAX_VALUE ? 0L : stats.minTicks))
            ).build());
        }
        return true;
    }

    public boolean hasPermission(@NotNull CommandSender sender, String... subcommand) {
        return hasPermission(PERM_BASE, sender, subcommand);
    }
}
