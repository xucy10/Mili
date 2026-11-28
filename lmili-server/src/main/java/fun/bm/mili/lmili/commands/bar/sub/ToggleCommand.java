package fun.bm.mili.lmili.commands.bar.sub;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.command.brigadier.PaperCommands;
import fun.bm.mili.lmili.commands.bar.BarCommand;
import fun.bm.mili.lmili.enums.EnumBarType;
import fun.bm.mili.lmili.functions.bars.AbstractGlobalServerBar;
import fun.bm.mili.lmili.functions.bars.GlobalServerBarManager;
import fun.bm.mili.lmili.i18n.I18nManager;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.leavesmc.leaves.command.ArgumentNode;
import org.leavesmc.leaves.command.CommandContext;
import org.leavesmc.leaves.command.LiteralNode;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public class ToggleCommand extends LiteralNode {
    private final EnumBarType barType;

    public ToggleCommand(EnumBarType barType) {
        super("toggle");
        this.barType = barType;
        children(
                PlayerArg::new
        );
    }

    @Override
    protected boolean execute(@NotNull CommandContext context) throws CommandSyntaxException {
        if (!(context.getSender() instanceof Player player)) {
            context.getSender().sendMessage(Component.text(I18nManager.get("bar.error.player_only"))
                    .color(TextColor.color(255, 0, 0)));
            return true;
        }
        return execute0(context, player);
    }

    public boolean execute0(@NotNull CommandContext context, Player player) {
        AbstractGlobalServerBar bar;

        try {
            bar = GlobalServerBarManager.get(this.barType);
        } catch (IllegalArgumentException e) {
            context.getSender().sendMessage(Component.text(e.getMessage()).color(TextColor.color(255, 0, 0)));
            return true;
        }

        if (!bar.enabled()) {
            context.getSender().sendMessage(Component.text(
                    I18nManager.get("bar.toggle.already_disabled", this.barType.getName()))
                    .color(TextColor.color(255, 0, 0)));
            return true;
        }

        if (bar.isPlayerVisible(player)) {
            context.getSender().sendMessage(Component.text(
                    I18nManager.get("bar.toggle.disabled", this.barType.getName(), player.getName()))
                    .color(TextColor.color(0, 255, 0)));
            bar.setVisibilityForPlayer(player, false);
            return true;
        }

        context.getSender().sendMessage(Component.text(
                I18nManager.get("bar.toggle.enabled", this.barType.getName(), player.getName()))
                .color(TextColor.color(0, 255, 0)));
        bar.setVisibilityForPlayer(player, true);
        return true;
    }

    private class PlayerArg extends ArgumentNode<String> {
        protected PlayerArg() {
            super("player", StringArgumentType.string());
        }

        @Override
        protected CompletableFuture<Suggestions> getSuggestions(@NotNull CommandContext context, @NotNull SuggestionsBuilder builder) {
            Bukkit.getServer().getOnlinePlayers().forEach(player -> builder.suggest(player.getName()));
            return builder.buildFuture();
        }

        @Override
        protected boolean execute(@NotNull CommandContext context) {
            String name = context.getArgument(PlayerArg.class);
            Player player = Bukkit.getServer().getPlayer(name);
            if (player == null) {
                // 修复：非 UUID 字符串此前会抛出未捕获的 IllegalArgumentException
                try {
                    player = Bukkit.getServer().getPlayer(UUID.fromString(name));
                } catch (IllegalArgumentException ignored) {
                    // 输入不是合法 UUID，按未找到玩家处理
                }
                if (player == null) {
                    context.getSender().sendMessage(Component.text(
                            I18nManager.get("bar.error.player_not_found", name))
                            .color(TextColor.color(255, 0, 0)));
                    return true;
                }
            }
            return execute0(context, player);
        }
    }

    protected ArgumentBuilder<CommandSourceStack, ?> compile0() {
        ArgumentBuilder<CommandSourceStack, ?> builder = Commands.literal(this.barType.getCommandName()).requires(this::requires);

        if (canExecute()) {
            builder = builder.executes(mojangCtx -> {
                CommandContext ctx = new CommandContext(mojangCtx);
                return execute(ctx) ? 1 : 0;
            });
        }

        return builder;
    }

    @Override
    public boolean requires(@NotNull CommandSourceStack source) {
        return BarCommand.hasPermission(source.getSender(), this.barType.getName(), this.name);
    }

    @SuppressWarnings("unchecked")
    public void register() { // register for old version command
        PaperCommands.INSTANCE.setValid();
        PaperCommands.INSTANCE.getDispatcher().register((LiteralArgumentBuilder<io.papermc.paper.command.brigadier.CommandSourceStack>) compile0());
        PaperCommands.INSTANCE.invalidate();
        Bukkit.getOnlinePlayers().forEach(org.bukkit.entity.Player::updateCommands);
    }

    public void unregister() { // unregister for old version command
        PaperCommands.INSTANCE.setValid();
        PaperCommands.INSTANCE.getDispatcher().getRoot().removeCommand(this.barType.getCommandName());
        PaperCommands.INSTANCE.invalidate();
        Bukkit.getOnlinePlayers().forEach(org.bukkit.entity.Player::updateCommands);
    }
}