package fun.bm.mili.command.counter;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.format.NamedTextColor;
import net.minecraft.world.item.DyeColor;
import org.bukkit.command.CommandSender;
import org.jetbrains.annotations.NotNull;
import org.leavesmc.leaves.command.CommandContext;
import org.leavesmc.leaves.command.RootNode;
import org.leavesmc.leaves.util.XpCounter;

/**
 * {@code /xcounter} - display and manage the wool-hopper experience counters
 * (Carpet TIS {@code hopperXpCounters}).
 */
public class XpCounterCommand extends RootNode {
    private final String PERM_BASE;

    public XpCounterCommand() {
        super("xcounter", "mili.commands.xcounter");
        this.PERM_BASE = "mili.commands.xcounter";
    }

    @Override
    protected boolean execute(@NotNull CommandContext context) throws CommandSyntaxException {
        CommandSender sender = context.getSender();
        if (!XpCounter.isEnabled()) {
            sender.sendMessage(Component.join(JoinConfiguration.noSeparators(),
                    Component.text("XP Counter: ", NamedTextColor.GRAY),
                    Component.text(false, NamedTextColor.GRAY)));
            return true;
        }
        for (DyeColor color : DyeColor.values()) {
            for (Component line : XpCounter.format(color, false)) {
                sender.sendMessage(line);
            }
        }
        return true;
    }

    public boolean hasPermission(@NotNull CommandSender sender, String... subcommand) {
        return hasPermission(PERM_BASE, sender, subcommand);
    }
}
