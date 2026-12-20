package fun.bm.mili.command;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import fun.bm.mili.lmili.api.LMili;
import fun.bm.mili.lmili.api.identity.PluginId;
import fun.bm.mili.lmili.api.identity.PluginIdentity;
import fun.bm.mili.lmili.api.identity.PluginIdentityManager;
import fun.bm.mili.lmili.api.identity.PluginRuntimeContext;
import fun.bm.mili.lmili.api.identity.PluginStatus;
import fun.bm.mili.lmili.api.identity.ResourceQuota;
import fun.bm.mili.lmili.api.identity.conflict.PluginIdentityConflict;
import fun.bm.mili.lmili.command.identity.PluginIdentityAutoDiscovery;
import fun.bm.mili.lmili.i18n.I18nManager;
import fun.bm.mili.lmili.thread.scheduler.PluginSchedulerBridge;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.leavesmc.leaves.command.ArgumentNode;
import org.leavesmc.leaves.command.CommandContext;
import org.leavesmc.leaves.command.LiteralNode;
import org.leavesmc.leaves.command.RootNode;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Operator command for the LMili Identity System.
 *
 * <p>V2 §23 requires at least:</p>
 * <ul>
 *   <li>{@code /pluginid}           — list all identities</li>
 *   <li>{@code /pluginid info <id>}</li>
 *   <li>{@code /pluginid conflicts} — REQUIRED minimum</li>
 *   <li>{@code /pluginid observe <id>}</li>
 *   <li>{@code /pluginid enable <id>}</li>
 *   <li>{@code /pluginid disable <id>}</li>
 * </ul>
 *
 * <p>Note: we deliberately use the root name {@code pluginid} instead of
 * {@code plugins} because Paper's {@code PaperPluginsCommand} already owns
 * that literal. Using it would cause Paper's later registration to overwrite
 * ours during server startup.</p>
 *
 * <p>All user-visible strings are routed through {@link I18nManager} so that
 * the operator experience follows the server's current locale (configured via
 * {@code function.language.lang} in {@code mili.properties}). When the locale
 * is {@code zh_cn} / {@code zh_tw} / etc., operators see translated text;
 * otherwise they fall back to {@code en_us}.</p>
 */
public final class PluginIdCommand extends RootNode {

    private static final String PERM_BASE = "mili.admin.identity";

    /**
     * 简写别名：{@code /pld} 与 {@code /pluginid} 等价。
     *
     * <p>由 {@link #aliases()} 声明，{@link RootNode#register()} 会为每个别名注册一棵
     * 共享同名子树与执行入口的等价命令树。</p>
     */
    private static final List<String> ALIASES = List.of("pld");

    public PluginIdCommand() {
        super("pluginid", PERM_BASE);
        children(new ListCommand(),
                 new InfoCommand(),
                 new ConflictsCommand(),
                 new ObserveCommand(),
                 new EnableCommand(),
                 new DisableCommand(),
                 new TasksCommand(),
                 new StatusCommand(),
                 // Mili start - fix：服务端运行时插件加载（scan/load/run/reload）
                 new ScanCommand(),
                 new LoadCommand(),
                 new RunCommand(),
                 new ReloadCommand()
                 // Mili end
        );
    }

    @Override
    public List<String> aliases() {
        return ALIASES;
    }

    @Override
    protected boolean execute(@NotNull final CommandContext context) throws CommandSyntaxException {
        sendHelp(context.getSender());
        return true;
    }

    private static void sendHelp(final CommandSender sender) {
        sender.sendMessage(Component.text(I18nManager.get("pluginid.help.title"), NamedTextColor.GOLD));
        // Mili - 提示简写别名 /pld（仅提示文本，命令树注册见 aliases()）
        sender.sendMessage(Component.text("  /pld" + "                   "
                + I18nManager.get("pluginid.help.alias"), NamedTextColor.GRAY));
        sender.sendMessage(Component.text("  /pluginid list", NamedTextColor.GRAY)
                .append(Component.text("                 " + I18nManager.get("pluginid.help.list"), NamedTextColor.WHITE)));
        sender.sendMessage(Component.text("  /pluginid info <id>", NamedTextColor.GRAY)
                .append(Component.text("           " + I18nManager.get("pluginid.help.info"), NamedTextColor.WHITE)));
        sender.sendMessage(Component.text("  /pluginid conflicts", NamedTextColor.GRAY)
                .append(Component.text("              " + I18nManager.get("pluginid.help.conflicts"), NamedTextColor.WHITE)));
        sender.sendMessage(Component.text("  /pluginid observe <id>", NamedTextColor.GRAY)
                .append(Component.text("          " + I18nManager.get("pluginid.help.observe"), NamedTextColor.WHITE)));
        sender.sendMessage(Component.text("  /pluginid enable <id>", NamedTextColor.GRAY)
                .append(Component.text("           " + I18nManager.get("pluginid.help.enable"), NamedTextColor.WHITE)));
        sender.sendMessage(Component.text("  /pluginid disable <id>", NamedTextColor.GRAY)
                .append(Component.text("          " + I18nManager.get("pluginid.help.disable"), NamedTextColor.WHITE)));
        sender.sendMessage(Component.text("  /pluginid tasks <id>", NamedTextColor.GRAY)
                .append(Component.text("           " + I18nManager.get("pluginid.help.tasks"), NamedTextColor.WHITE)));
        sender.sendMessage(Component.text("  /pluginid status <id>", NamedTextColor.GRAY)
                .append(Component.text("          " + I18nManager.get("pluginid.help.status"), NamedTextColor.WHITE)));
        // Mili start - fix: 运行时插件加载帮助行
        sender.sendMessage(Component.text("  /pluginid scan", NamedTextColor.GRAY)
                .append(Component.text("               " + I18nManager.get("pluginid.help.scan"), NamedTextColor.WHITE)));
        sender.sendMessage(Component.text("  /pluginid load <name>", NamedTextColor.GRAY)
                .append(Component.text("       " + I18nManager.get("pluginid.help.load"), NamedTextColor.WHITE)));
        sender.sendMessage(Component.text("  /pluginid run <name>", NamedTextColor.GRAY)
                .append(Component.text("         " + I18nManager.get("pluginid.help.run"), NamedTextColor.WHITE)));
        sender.sendMessage(Component.text("  /pluginid reload <name>", NamedTextColor.GRAY)
                .append(Component.text("     " + I18nManager.get("pluginid.help.reload"), NamedTextColor.WHITE)));
        // Mili end
    }

    private static NamedTextColor statusColor(final PluginStatus status) {
        return switch (status) {
            case ACTIVE     -> NamedTextColor.GREEN;
            case OBSERVE    -> NamedTextColor.YELLOW;
            case CONFLICT   -> NamedTextColor.RED;
            case DISABLED   -> NamedTextColor.GRAY;
            case DISCOVERED -> NamedTextColor.AQUA;
            case LOADING    -> NamedTextColor.AQUA;
            case FAILED     -> NamedTextColor.DARK_RED;
            case UNLOADED   -> NamedTextColor.DARK_GRAY;
        };
    }

    /**
     * 展示用状态：以 Bukkit PluginManager 的真实启用状态校正 LMili registry 快照。
     *
     * <p>插件可能经面板 / PlugMan / 手动等方式在 LMili 之外被禁用，而 identity bootstrap 的
     * {@code PluginDisableEvent} 未（或未及时）送达，registry 里仍留着 ACTIVE/OBSERVE；
     * 直接展示会让 operator 误判“仍可运行”。此处对已加载到 Bukkit 的插件以其真实状态为准，
     * 查不到对应 Bukkit 插件时（addon/未加载）保持原状态。</p>
     */
    private static PluginStatus effectiveStatus(@NotNull final PluginIdentity identity) {
        final PluginStatus status = identity.status();
        if (status != PluginStatus.ACTIVE && status != PluginStatus.OBSERVE) {
            return status;
        }
        final Plugin bukkit = PluginIdentityAutoDiscovery.lookupBukkitPlugin(identity.id());
        if (bukkit != null && !bukkit.isEnabled()) {
            return PluginStatus.DISABLED;
        }
        return status;
    }

    /** LMili 状态与 Bukkit 实际状态不一致时给出灰色标注，避免误读（一致或无 Bukkit 插件时为空）。 */
    private static Component bukkitMismatchHint(@NotNull final PluginIdentity identity,
                                               @NotNull final PluginStatus shown) {
        final Plugin bukkit = PluginIdentityAutoDiscovery.lookupBukkitPlugin(identity.id());
        if (bukkit == null || shown == identity.status()) {
            return Component.empty();
        }
        return Component.text(" {bukkit:" + (bukkit.isEnabled() ? "ENABLED" : "DISABLED") + "}",
                NamedTextColor.DARK_GRAY);
    }

    /**
     * Argument node that provides tab-completion suggestions from all
     * registered plugin identities.
     *
     * <p>关键设计：本节点自身绑定 {@code executes}，使 {@code /pluginid <sub> <id>} 在 argument 节点
     * 终止时即可找到执行入口（避免客户端显示"command incomplete"占位符）。
     *
     * <p>handler 类型用 {@code ThrowingFunction}（自定义 SAM）以允许 {@code CommandSyntaxException} 透传 —
     * {@code java.util.function.Function} 的 {@code apply} 不能抛 checked 异常，所以 {@code this::execute}
     * 不能直接传给 {@code Function}。
     */
    @FunctionalInterface
    private interface ThrowingFunction<T, R> {
        R apply(T t) throws CommandSyntaxException;
    }

    private static final class PluginIdArgument extends ArgumentNode<String> {
        private final ThrowingFunction<CommandContext, Boolean> executeHandler;

        PluginIdArgument(final ThrowingFunction<CommandContext, Boolean> executeHandler) {
            super("id", StringArgumentType.word());
            this.executeHandler = executeHandler;
        }

        @Override
        protected CompletableFuture<Suggestions> getSuggestions(
                @NotNull final CommandContext context,
                @NotNull final SuggestionsBuilder builder) {
            // 仅补全已注册 / DISCOVERED 的完整 PluginId（双段 publisher.plugin 形式）。
            // 单段 Bukkit plugin name 不再作为补全候选 —— V2 规范要求用户必须用完整 id。
            for (final PluginIdentity identity : LMili.getPluginIdentityManager().getAll()) {
                final String idValue = identity.id().value();
                if (idValue.startsWith(builder.getRemainingLowerCase())) {
                    builder.suggest(idValue);
                }
            }
            return builder.buildFuture();
        }

        @Override
        protected boolean canExecute() {
            return executeHandler != null;
        }

        @Override
        protected boolean execute(@NotNull final CommandContext context) throws CommandSyntaxException {
            return executeHandler != null && executeHandler.apply(context);
        }

        /**
         * Resolve the argument to a PluginId.
         *
         * <p><b>V2 规范硬要求</b>：必须是完整双段 id（{@code publisher.plugin}），
         * 单段输入（如 {@code spark}）会被拒绝。外部 plugin 应通过 {@code lmili.json}
         * 声明完整 id，运行时通过 {@code /pluginid list} 或 Tab 补全查完整 id。
         *
         * <p>策略（按顺序）：
         * <ol>
         *   <li>{@link PluginId#parseNullable} —— 严格双段格式（publisher.plugin）</li>
         *   <li>{@link PluginIdentityAutoDiscovery#resolveOrDiscover} —— 兜底查 Bukkit
         *       PluginManager（仅按完整双段 id 形态），若 LMili 尚未注册则自动以 DISCOVERED
         *       状态注册（修复外部 plugin 看不到的问题）</li>
         * </ol>
         *
         * @return PluginId（保证非 null），但可能不在 identity registry 中
         */
        private static PluginId resolve(@NotNull final CommandContext context) {
            // 子命令的 <id> 参数挂在下级 PluginIdArgument 节点上；当 operator 只输入
            // "/pluginid <sub>" 而不带 <id> 时，执行会落在字面量节点（它同样覆写了 execute），
            // 此时上下文中并不存在 "id" 参数。必须用 getArgumentOrDefault 兜底，
            // 否则 brigadier 会抛 IllegalArgumentException("No such argument 'id' exists on this command")。
            final String raw = context.getArgumentOrDefault(PluginIdArgument.class, null);
            if (raw == null || raw.isBlank()) return null;

            // 1. 严格双段格式（V2 §23 硬要求；单段直接拒绝）
            PluginId pid = PluginId.parseNullable(raw);
            if (pid != null) return pid;

            // 2. 查 Bukkit / 自动注册（仅双段 id）
            try {
                return PluginIdentityAutoDiscovery.resolveOrDiscover(raw);
            } catch (Throwable t) {
                return null;
            }
        }
    }

    /**
     * Mili start - fix：运行时加载命令使用的名称参数（plugins 目录下的文件名或 Bukkit 插件名）。
     *
     * <p>与 {@link PluginIdArgument} 不同，这里接受单段名称并补全 plugins 目录中的<b>原样</b>
     * 文件名（含扩展名）与已加载插件名 —— 运行时加载的对象往往尚未拥有完整 PluginId。
     * 补全必须与 {@link #resolveJarIn} 的解析口径一致：不补 {@code .jar}，否则补全出来的
     * 名字会定位失败。</p>
     */
    private static final class NameArgument extends ArgumentNode<String> {
        private final ThrowingFunction<CommandContext, Boolean> executeHandler;

        NameArgument(final ThrowingFunction<CommandContext, Boolean> executeHandler) {
            super("name", StringArgumentType.string());
            this.executeHandler = executeHandler;
        }

        @Override
        protected CompletableFuture<Suggestions> getSuggestions(
                @NotNull final CommandContext context,
                @NotNull final SuggestionsBuilder builder) {
            final String remaining = builder.getRemainingLowerCase();
            final java.util.Set<String> candidates = new java.util.TreeSet<>();
            final File folder = org.bukkit.Bukkit.getServer().getPluginsFolder();
            // 原样文件名（不再限定 .jar）：plugins 目录里可能有服主改名/改后缀的定制文件
            final File[] files = folder.listFiles();
            if (files != null) {
                for (final File file : files) {
                    if (file.isFile()) candidates.add(file.getName());
                }
            }
            for (final Plugin plugin : org.bukkit.Bukkit.getPluginManager().getPlugins()) {
                candidates.add(plugin.getName());
            }
            for (final String candidate : candidates) {
                if (candidate.toLowerCase(java.util.Locale.ENGLISH).startsWith(remaining)) {
                    builder.suggest(candidate);
                }
            }
            return builder.buildFuture();
        }

        @Override
        protected boolean canExecute() {
            return executeHandler != null;
        }

        @Override
        protected boolean execute(@NotNull final CommandContext context) throws CommandSyntaxException {
            return executeHandler != null && executeHandler.apply(context);
        }

        private static String resolve(@NotNull final CommandContext context) {
            return context.getArgumentOrDefault(NameArgument.class, null);
        }
    }

    // ========================================================================
    // Subcommands
    // ========================================================================

    private static final class ListCommand extends LiteralNode {
        ListCommand() { super("list"); }

        @Override
        public boolean requires(@NotNull final io.papermc.paper.command.brigadier.CommandSourceStack source) {
            return source.getSender().hasPermission(PERM_BASE);
        }

        @Override
        protected boolean execute(@NotNull final CommandContext context) throws CommandSyntaxException {
            final CommandSender sender = context.getSender();
            final Collection<PluginIdentity> all = LMili.getPluginIdentityManager().getAll();
            sender.sendMessage(Component.text(
                    I18nManager.get("pluginid.list.title", all.size()),
                    NamedTextColor.GOLD));
            for (final PluginIdentity p : all) {
                final PluginStatus shown = effectiveStatus(p);
                sender.sendMessage(
                        Component.text("  " + p.id().value(), NamedTextColor.WHITE)
                                .append(Component.text(" [" + shown + "]", statusColor(shown)))
                                .append(bukkitMismatchHint(p, shown))
                                .append(Component.text(" " + p.version(), NamedTextColor.GRAY))
                                .append(Component.text(" " + p.type(), NamedTextColor.DARK_AQUA))
                                .append(Component.text(" (" + p.source() + ")", NamedTextColor.DARK_GRAY)));
            }
            return true;
        }
    }

    private static final class InfoCommand extends LiteralNode {
        InfoCommand() {
            super("info");
            children(new PluginIdArgument(this::execute));
        }

        @Override
        public boolean requires(@NotNull final io.papermc.paper.command.brigadier.CommandSourceStack source) {
            return source.getSender().hasPermission(PERM_BASE);
        }

        @Override
        protected boolean execute(@NotNull final CommandContext context) throws CommandSyntaxException {
            final CommandSender sender = context.getSender();
            final PluginId pid = PluginIdArgument.resolve(context);
            if (pid == null) {
                sender.sendMessage(Component.text(I18nManager.get("pluginid.error.invalid_id"), NamedTextColor.RED));
                sender.sendMessage(Component.text(I18nManager.get("pluginid.error.usage_info"), NamedTextColor.RED));
                return true;
            }
            final PluginIdentity p = LMili.getPluginIdentityManager().find(pid).orElse(null);
            if (p == null) {
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.error.not_registered", pid.value()), NamedTextColor.RED));
                return true;
            }
            sender.sendMessage(Component.text(
                    I18nManager.get("pluginid.info.title", p.id().value()), NamedTextColor.GOLD));
            sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.info.field.name") + "      ", NamedTextColor.GRAY)
                    .append(Component.text(p.name(), NamedTextColor.WHITE)));
            sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.info.field.version") + "   ", NamedTextColor.GRAY)
                    .append(Component.text(p.version(), NamedTextColor.WHITE)));
            sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.info.field.publisher") + " ", NamedTextColor.GRAY)
                    .append(Component.text(p.publisher(), NamedTextColor.WHITE)));
            sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.info.field.type") + "      ", NamedTextColor.GRAY)
                    .append(Component.text(p.type().name(), NamedTextColor.WHITE)));
            sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.info.field.parent") + "    ", NamedTextColor.GRAY)
                    .append(Component.text(
                            p.parentId().map(PluginId::value).orElse("-"), NamedTextColor.WHITE)));
            sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.info.field.status") + "    ", NamedTextColor.GRAY)
                    .append(Component.text(p.status().name(), statusColor(p.status()))));
            sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.info.field.trust") + "     ", NamedTextColor.GRAY)
                    .append(Component.text(p.trustLevel().name(), NamedTextColor.WHITE)));
            sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.info.field.source") + "    ", NamedTextColor.GRAY)
                    .append(Component.text(p.source(), NamedTextColor.WHITE)));
            sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.info.field.registered") + ":", NamedTextColor.GRAY)
                    .append(Component.text(p.registeredAt().toString(), NamedTextColor.WHITE)));
            return true;
        }
    }

    private static final class ConflictsCommand extends LiteralNode {
        ConflictsCommand() { super("conflicts"); }

        @Override
        public boolean requires(@NotNull final io.papermc.paper.command.brigadier.CommandSourceStack source) {
            return source.getSender().hasPermission(PERM_BASE);
        }

        @Override
        protected boolean execute(@NotNull final CommandContext context) throws CommandSyntaxException {
            final CommandSender sender = context.getSender();
            final PluginIdentityManager mgr = LMili.getPluginIdentityManager();
            final Collection<PluginIdentityConflict> conflicts = mgr.getConflicts();
            sender.sendMessage(Component.text(
                    I18nManager.get("pluginid.conflicts.title", conflicts.size()),
                    NamedTextColor.GOLD));
            if (conflicts.isEmpty()) {
                sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.conflicts.none"), NamedTextColor.GRAY));
                return true;
            }
            for (final PluginIdentityConflict c : conflicts) {
                sender.sendMessage(
                        Component.text("  " + c.id().value(), NamedTextColor.RED)
                                .append(Component.text(" " + I18nManager.get("pluginid.conflicts.reason", c.reason()), NamedTextColor.YELLOW))
                                .append(Component.text(" " + I18nManager.get("pluginid.conflicts.existing",
                                        c.existing().name() + "@" + c.existing().version()), NamedTextColor.WHITE))
                                .append(Component.text(" " + I18nManager.get("pluginid.conflicts.incoming",
                                        c.incoming().name() + "@" + c.incoming().version()), NamedTextColor.GRAY))
                                .append(Component.text(" " + I18nManager.get("pluginid.conflicts.at", c.detectedAt()), NamedTextColor.DARK_GRAY)));
            }
            return true;
        }
    }

    private static final class ObserveCommand extends LiteralNode {
        ObserveCommand() {
            super("observe");
            children(new PluginIdArgument(this::execute));
        }

        @Override
        public boolean requires(@NotNull final io.papermc.paper.command.brigadier.CommandSourceStack source) {
            return source.getSender().hasPermission(PERM_BASE);
        }

        @Override
        protected boolean execute(@NotNull final CommandContext context) throws CommandSyntaxException {
            final CommandSender sender = context.getSender();
            final PluginId pid = PluginIdArgument.resolve(context);
            if (pid == null) {
                sender.sendMessage(Component.text(I18nManager.get("pluginid.error.invalid_id"), NamedTextColor.RED));
                sender.sendMessage(Component.text(I18nManager.get("pluginid.error.usage_observe"), NamedTextColor.RED));
                return true;
            }
            if (LMili.getPluginIdentityManager().setStatus(pid, PluginStatus.OBSERVE).isEmpty()) {
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.error.not_registered", pid.value()), NamedTextColor.RED));
                return true;
            }
            sender.sendMessage(Component.text(
                    I18nManager.get("pluginid.observe.moved", pid.value()), NamedTextColor.YELLOW));
            return true;
        }
    }

    private static final class EnableCommand extends LiteralNode {
        EnableCommand() {
            super("enable");
            children(new PluginIdArgument(this::execute));
        }

        @Override
        public boolean requires(@NotNull final io.papermc.paper.command.brigadier.CommandSourceStack source) {
            return source.getSender().hasPermission(PERM_BASE);
        }

        @Override
        protected boolean execute(@NotNull final CommandContext context) throws CommandSyntaxException {
            final CommandSender sender = context.getSender();
            final PluginId pid = PluginIdArgument.resolve(context);
            if (pid == null) {
                sender.sendMessage(Component.text(I18nManager.get("pluginid.error.invalid_id"), NamedTextColor.RED));
                sender.sendMessage(Component.text(I18nManager.get("pluginid.error.usage_enable"), NamedTextColor.RED));
                return true;
            }
            if (LMili.getPluginIdentityManager().setStatus(pid, PluginStatus.ACTIVE).isEmpty()) {
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.error.not_registered", pid.value()), NamedTextColor.RED));
                return true;
            }
            sender.sendMessage(Component.text(
                    I18nManager.get("pluginid.enable.restored", pid.value()), NamedTextColor.GREEN));
            return true;
        }
    }

    private static final class DisableCommand extends LiteralNode {
        DisableCommand() {
            super("disable");
            children(new PluginIdArgument(this::execute));
        }

        @Override
        public boolean requires(@NotNull final io.papermc.paper.command.brigadier.CommandSourceStack source) {
            return source.getSender().hasPermission(PERM_BASE);
        }

        @Override
        protected boolean execute(@NotNull final CommandContext context) throws CommandSyntaxException {
            final CommandSender sender = context.getSender();
            final PluginId pid = PluginIdArgument.resolve(context);
            if (pid == null) {
                sender.sendMessage(Component.text(I18nManager.get("pluginid.error.invalid_id"), NamedTextColor.RED));
                sender.sendMessage(Component.text(I18nManager.get("pluginid.error.usage_disable"), NamedTextColor.RED));
                return true;
            }

            final PluginIdentityManager mgr = LMili.getPluginIdentityManager();
            if (!mgr.contains(pid)) {
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.error.not_registered", pid.value()), NamedTextColor.RED));
                return true;
            }

            // 1. Update status to DISABLED (temporary — keeps context, identity)
            mgr.setStatus(pid, PluginStatus.DISABLED);
            sender.sendMessage(Component.text(
                    I18nManager.get("pluginid.disable.disabled", pid.value()), NamedTextColor.GRAY));

            // 2. Cancel pending scheduler tasks via the bridge
            final int cancelled = PluginSchedulerBridge.disablePlugin(pid);
            if (cancelled > 0) {
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.disable.cancelled", cancelled), NamedTextColor.DARK_GRAY));
            }

            // 3. Runtime context is retained — /pluginid enable restores immediately
            sender.sendMessage(Component.text(
                    I18nManager.get("pluginid.disable.hint_enable", pid.value()), NamedTextColor.DARK_GRAY));

            return true;
        }
    }

    private static final class TasksCommand extends LiteralNode {
        TasksCommand() {
            super("tasks");
            children(new PluginIdArgument(this::execute));
        }

        @Override
        public boolean requires(@NotNull final io.papermc.paper.command.brigadier.CommandSourceStack source) {
            return source.getSender().hasPermission(PERM_BASE);
        }

        @Override
        protected boolean execute(@NotNull final CommandContext context) throws CommandSyntaxException {
            final CommandSender sender = context.getSender();
            final PluginId pid = PluginIdArgument.resolve(context);
            if (pid == null) {
                sender.sendMessage(Component.text(I18nManager.get("pluginid.error.invalid_id"), NamedTextColor.RED));
                sender.sendMessage(Component.text(I18nManager.get("pluginid.error.usage_tasks"), NamedTextColor.RED));
                return true;
            }

            final PluginIdentityManager mgr = LMili.getPluginIdentityManager();
            final PluginIdentity identity = mgr.find(pid).orElse(null);
            if (identity == null) {
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.error.not_registered", pid.value()), NamedTextColor.RED));
                return true;
            }

            final PluginRuntimeContext ctx = PluginRuntimeContext.forPluginId(pid);

            sender.sendMessage(Component.text(
                    I18nManager.get("pluginid.tasks.title", pid.value()), NamedTextColor.GOLD));
            sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.tasks.status") + " ", NamedTextColor.GRAY)
                    .append(Component.text(identity.status().name(), statusColor(identity.status()))));

            // Live tracked pending count
            final int pending = PluginSchedulerBridge.pendingTaskCount(pid);
            sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.tasks.pending_tracked") + " ", NamedTextColor.GRAY)
                    .append(Component.text(String.valueOf(pending), NamedTextColor.WHITE)));

            // Cumulative counters from ResourceQuota
            if (ctx != null) {
                final ResourceQuota q = ctx.resourceQuota();
                sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.tasks.submitted") + " ", NamedTextColor.GRAY)
                        .append(Component.text(String.valueOf(q.tasksSubmitted()), NamedTextColor.WHITE)));
                sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.tasks.completed") + " ", NamedTextColor.GRAY)
                        .append(Component.text(String.valueOf(q.tasksCompleted()), NamedTextColor.WHITE)));
                sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.tasks.failed") + " ", NamedTextColor.GRAY)
                        .append(Component.text(String.valueOf(q.tasksFailed()), NamedTextColor.WHITE)));
                sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.tasks.cancelled") + " ", NamedTextColor.GRAY)
                        .append(Component.text(String.valueOf(q.tasksCancelled()), NamedTextColor.WHITE)));

                // Scheduler domain info
                final fun.bm.mili.lmili.api.identity.SchedulerDomain domain = ctx.schedulerDomain();
                sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.tasks.domain") + " ", NamedTextColor.GRAY)
                        .append(Component.text(
                                "priority=" + domain.priority()
                                        + " maxConcurrent=" + domain.maxConcurrentTasks()
                                        + " accepts=" + domain.acceptsSubmissions(),
                                NamedTextColor.WHITE)));
            } else {
                sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.tasks.no_runtime_ctx"), NamedTextColor.DARK_GRAY));
            }

            return true;
        }
    }

    private static final class StatusCommand extends LiteralNode {
        StatusCommand() {
            super("status");
            children(new PluginIdArgument(this::execute));
        }

        @Override
        public boolean requires(@NotNull final io.papermc.paper.command.brigadier.CommandSourceStack source) {
            return source.getSender().hasPermission(PERM_BASE);
        }

        @Override
        protected boolean execute(@NotNull final CommandContext context) throws CommandSyntaxException {
            final CommandSender sender = context.getSender();
            final PluginId pid = PluginIdArgument.resolve(context);
            if (pid == null) {
                sender.sendMessage(Component.text(I18nManager.get("pluginid.error.invalid_id"), NamedTextColor.RED));
                sender.sendMessage(Component.text(I18nManager.get("pluginid.error.usage_status"), NamedTextColor.RED));
                return true;
            }

            final PluginIdentityManager mgr = LMili.getPluginIdentityManager();
            final PluginIdentity identity = mgr.find(pid).orElse(null);
            if (identity == null) {
                // PluginIdentityAutoDiscovery 已经处理了 Bukkit 自动注册；到这里说明 Bukkit 也没找到
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.error.not_registered", pid.value()), NamedTextColor.RED));
                return true;
            }

            final PluginRuntimeContext ctx = PluginRuntimeContext.forPluginId(pid);

            sender.sendMessage(Component.text(
                    I18nManager.get("pluginid.status.title", pid.value()), NamedTextColor.GOLD));
            sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.status.identity") + " ", NamedTextColor.GRAY)
                    .append(Component.text(identity.name() + " v" + identity.version(), NamedTextColor.WHITE)));
            sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.status.status") + " ", NamedTextColor.GRAY)
                    .append(Component.text(effectiveStatus(identity).name(), statusColor(effectiveStatus(identity)))));
            sender.sendMessage(Component.text("  source: ", NamedTextColor.GRAY)
                    .append(Component.text(identity.source(), NamedTextColor.WHITE)));

            // Bukkit 实际状态（修复 spark 等外部 plugin 的可见性）
            final Plugin bukkitPlugin = PluginIdentityAutoDiscovery.lookupBukkitPlugin(pid);
            if (bukkitPlugin != null) {
                sender.sendMessage(Component.text("  bukkit: ", NamedTextColor.GRAY)
                        .append(Component.text(bukkitPlugin.getName() + " v" + safeBukkitVersion(bukkitPlugin)
                                + " [" + (bukkitPlugin.isEnabled() ? "ENABLED" : "DISABLED") + "]",
                                bukkitPlugin.isEnabled() ? NamedTextColor.GREEN : NamedTextColor.GRAY)));
                final int pendingTasks = PluginSchedulerBridge.pendingTaskCount(pid);
                sender.sendMessage(Component.text("  pending lmili tasks: ", NamedTextColor.GRAY)
                        .append(Component.text(String.valueOf(pendingTasks), NamedTextColor.WHITE)));
                if (pendingTasks == 0 && PluginSchedulerBridge.hasBukkitSchedulerTasks(bukkitPlugin)) {
                    sender.sendMessage(Component.text("    (note: plugin submits via BukkitScheduler, not LMili; "
                            + "counters below only reflect LMili-tracked work)", NamedTextColor.YELLOW));
                }
            } else {
                sender.sendMessage(Component.text("  bukkit: ", NamedTextColor.GRAY)
                        .append(Component.text("(not loaded in Bukkit)", NamedTextColor.DARK_GRAY)));
            }

            if (ctx != null) {
                sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.status.lifecycle") + " ", NamedTextColor.GRAY)
                        .append(Component.text(ctx.lifecycleState().name(), NamedTextColor.WHITE)));
                sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.status.permission") + " ", NamedTextColor.GRAY)
                        .append(Component.text(ctx.permissionContext().level().name(), NamedTextColor.WHITE)));
                sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.status.scheduler_domain") + " ", NamedTextColor.GRAY)
                        .append(Component.text(ctx.schedulerDomain().toString(), NamedTextColor.WHITE)));

                // ResourceQuota（真实运行数字 —— 这是 plugin 实际"跑了多少次"的答案）
                final ResourceQuota quota = ctx.resourceQuota();
                sender.sendMessage(Component.text("  resource quota: ", NamedTextColor.GRAY));
                sender.sendMessage(Component.text("    submitted=" + quota.tasksSubmitted()
                        + " running=" + quota.tasksRunning()
                        + " queued=" + quota.tasksQueued()
                        + " completed=" + quota.tasksCompleted()
                        + " failed=" + quota.tasksFailed()
                        + " cancelled=" + quota.tasksCancelled()
                        + " avgExecMs=" + String.format("%.2f", quota.averageExecutionNanos() / 1_000_000.0),
                        NamedTextColor.DARK_GRAY));

                // Observability snapshot（API 调用计数 —— plugin 调 LMili 调度的次数）
                final fun.bm.mili.lmili.api.identity.ObservabilityContext obs = ctx.observability();
                final fun.bm.mili.lmili.api.identity.ObservabilityContext.Snapshot snap = obs.snapshot();
                sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.status.observability"), NamedTextColor.GRAY));
                sender.sendMessage(Component.text("    " + I18nManager.get("pluginid.status.api_requests", snap.apiRequests()), NamedTextColor.DARK_GRAY));
                sender.sendMessage(Component.text("    " + I18nManager.get("pluginid.status.scheduler_requests", snap.schedulerRequests()), NamedTextColor.DARK_GRAY));
                sender.sendMessage(Component.text("    " + I18nManager.get("pluginid.status.tasks_created", snap.tasksCreated()), NamedTextColor.DARK_GRAY));
                sender.sendMessage(Component.text("    " + I18nManager.get("pluginid.status.tasks_failed", snap.tasksFailed()), NamedTextColor.DARK_GRAY));
                sender.sendMessage(Component.text("    " + I18nManager.get("pluginid.status.permission_denials", snap.permissionDenials()), NamedTextColor.DARK_GRAY));

                // Mili start - fix: 统一调度守卫（防污染）全局计数 —— 让「谁在越界」可观测
                final fun.bm.mili.lmili.thread.scheduler.security.SchedulerGuard.Snapshot guard =
                        fun.bm.mili.lmili.thread.scheduler.security.SchedulerGuard.getInstance().snapshot();
                sender.sendMessage(Component.text("  scheduler guard (global): ", NamedTextColor.GRAY));
                sender.sendMessage(Component.text("    " + guard, NamedTextColor.DARK_GRAY));
                // Mili end
            } else {
                sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.status.no_runtime_ctx"), NamedTextColor.DARK_GRAY));
            }

            return true;
        }

        private static String safeBukkitVersion(Plugin p) {
            try {
                String v = p.getDescription().getVersion();
                return v == null || v.isBlank() ? "unknown" : v;
            } catch (Throwable ignored) {
                return "unknown";
            }
        }
    }

    // ========================================================================
    // Mili start - fix：服务端运行时插件加载（scan / load / run / reload）
    // ========================================================================

    /**
     * plugins 目录下与输入对应的插件文件。
     *
     * <p><b>刻意不补 {@code .jar} 后缀</b>：plugins 目录里可能存在服主专门改名/改后缀
     * 的文件（例如 {@code MyPlugin}、{@code MyPlugin.jar.disabled}），自动补后缀会绕过
     * 这些真实文件去命中同名 {@code .jar}，与服主的意图不符。要加载 {@code .jar}
     * 就显式输入带扩展名的文件名。</p>
     */
    private static File resolveJarFile(@NotNull final String raw) {
        return resolveJarIn(org.bukkit.Bukkit.getServer().getPluginsFolder(), raw);
    }

    /**
     * 文件名 → 用于查找已装载实例的基名：仅当以 {@code .jar} 结尾（大小写不敏感）才去后缀，
     * 否则原样保留。与 {@link #resolveJarIn} 的「不补后缀」口径一致。
     */
    static String baseNameOf(@NotNull final File file) {
        final String name = file.getName();
        return name.toLowerCase(java.util.Locale.ENGLISH).endsWith(".jar")
                ? name.substring(0, name.length() - ".jar".length())
                : name;
    }

    /**
     * 定位已装载实例：先按用户原样输入查，再按文件名基名查。
     *
     * <p>用户可能输入与插件注册名不同大小写/是否带后缀的形式；缺这一步时，
     * {@code load}/{@code reload} 会对同一插件重复调用 {@code loadPlugin}。</p>
     */
    static Plugin findLoadedPlugin(@NotNull final PluginManager pm,
                                   @Nullable final File file,
                                   @Nullable final String raw) {
        if (raw != null) {
            final Plugin byRaw = pm.getPlugin(raw);
            if (byRaw != null) return byRaw;
        }
        if (file == null) return null;
        return pm.getPlugin(baseNameOf(file));
    }

    /**
     * 纯决策版本：给定目录按用户输入<b>原样</b>解析插件文件（精确优先，其次大小写不敏感）。
     *
     * <p>包级可见以便单测守护三条语义：不补 {@code .jar} 后缀、原样精确优先、
     * 大小写不敏感回退。含路径分隔符或 {@code .}/{@code ..} 的输入一律拒绝，
     * 避免借命令参数把 plugins 目录之外的文件当插件加载。</p>
     */
    static File resolveJarIn(@Nullable final File folder, @Nullable final String raw) {
        if (folder == null || raw == null || raw.isBlank()) return null;
        final String name = raw.trim();
        if (name.isEmpty() || name.equals(".") || name.equals("..")
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
            return null;
        }
        final File direct = new File(folder, name);
        if (direct.isFile()) return direct;
        final File[] entries = folder.listFiles();
        if (entries != null) {
            for (final File entry : entries) {
                if (entry.isFile() && entry.getName().equalsIgnoreCase(name)) return entry;
            }
        }
        return null;
    }

    /**
     * {@code /pluginid scan} —— 扫描 plugins 目录并报告每个 jar 的加载状态。
     * 只读操作，不触发任何装载或启用。
     */
    private static final class ScanCommand extends LiteralNode {
        ScanCommand() { super("scan"); }

        @Override
        public boolean requires(@NotNull final io.papermc.paper.command.brigadier.CommandSourceStack source) {
            return source.getSender().hasPermission(PERM_BASE);
        }

        @Override
        protected boolean execute(@NotNull final CommandContext context) throws CommandSyntaxException {
            final CommandSender sender = context.getSender();
            final File folder = org.bukkit.Bukkit.getServer().getPluginsFolder();
            sender.sendMessage(Component.text(
                    I18nManager.get("pluginid.scan.title", folder.getPath()), NamedTextColor.GOLD));
            // 与 resolveJarIn 同口径：目录内所有文件都算候选（含改名/改后缀的定制文件）
            final File[] jars = folder.listFiles();
            final List<File> files = new ArrayList<>();
            if (jars != null) {
                for (final File entry : jars) {
                    if (entry.isFile()) files.add(entry);
                }
            }
            if (files.isEmpty()) {
                sender.sendMessage(Component.text("  " + I18nManager.get("pluginid.scan.empty"),
                        NamedTextColor.GRAY));
                return true;
            }
            final List<File> sorted = new ArrayList<>(files);
            sorted.sort(java.util.Comparator.comparing(f -> f.getName().toLowerCase(java.util.Locale.ENGLISH)));
            int loaded = 0;
            final org.bukkit.plugin.PluginManager pm = org.bukkit.Bukkit.getPluginManager();
            for (final File jar : sorted) {
                final String base = baseNameOf(jar);
                // Mili start - fix: 文件名与 Bukkit 插件名常常不等（改名/带版本号/连字符，
                // 如 craft-engine-lmili-plugin-26.11.jar vs CraftEngine），仅按基名精确查
                // 会把已加载插件误报成 not_loaded。精确查失败时按归一化名称兜底匹配。
                Plugin plugin = pm.getPlugin(base);
                if (plugin == null) {
                    plugin = matchLoadedByFileName(pm, jar.getName());
                }
                // Mili end
                if (plugin != null) {
                    loaded++;
                    sender.sendMessage(Component.text("  " + base, NamedTextColor.WHITE)
                            .append(Component.text(" [" + I18nManager.get("pluginid.scan.loaded") + ": ",
                                    NamedTextColor.GRAY))
                            .append(Component.text(plugin.getName(),
                                    plugin.isEnabled() ? NamedTextColor.GREEN : NamedTextColor.GRAY))
                            .append(Component.text(" " + (plugin.isEnabled()
                                    ? I18nManager.get("pluginid.scan.state_enabled")
                                    : I18nManager.get("pluginid.scan.state_disabled"))))
                            .append(Component.text("]", NamedTextColor.GRAY)));
                } else {
                    sender.sendMessage(Component.text("  " + base, NamedTextColor.WHITE)
                            .append(Component.text(" [" + I18nManager.get("pluginid.scan.not_loaded") + "]",
                                    NamedTextColor.DARK_GRAY)));
                }
            }
            sender.sendMessage(Component.text(
                    I18nManager.get("pluginid.scan.summary", sorted.size(), loaded), NamedTextColor.GRAY));
            return true;
        }

        /**
         * Mili start - fix: 按归一化文件名兜底匹配已加载插件。
         *
         * <p>只保留字母数字并忽略大小写，容忍 {@code CraftEngine-26.11.jar} ↔ {@code CraftEngine}、
         * {@code craft-engine-lmili-plugin-26.11.jar} ↔ {@code CraftEngine} 这类改名/版本号写法。
         * 仅当插件名是文件名归一化结果的子串时命中，避免短名误配长文件。</p>
         */
        private static Plugin matchLoadedByFileName(@NotNull final org.bukkit.plugin.PluginManager pm,
                                                    @NotNull final String fileName) {
            final String normalizedFile = normalizeForMatch(fileName);
            if (normalizedFile.isEmpty()) return null;
            for (final Plugin plugin : pm.getPlugins()) {
                final String normalizedName = normalizeForMatch(plugin.getName());
                if (!normalizedName.isEmpty() && normalizedFile.contains(normalizedName)) {
                    return plugin;
                }
            }
            return null;
        }

        private static String normalizeForMatch(@NotNull final String value) {
            return value.toLowerCase(java.util.Locale.ENGLISH).replaceAll("[^a-z0-9]", "");
        }
        // Mili end
    }

    /**
     * {@code /pluginid load <name>} —— 载入但不启用（因此不分配任何调度）。
     * 装载路径走 Paper 的 entrypoint enter，不触发 {@code PluginEnableEvent}。
     */
    private static final class LoadCommand extends LiteralNode {
        LoadCommand() {
            super("load");
            children(new NameArgument(this::execute));
        }

        @Override
        public boolean requires(@NotNull final io.papermc.paper.command.brigadier.CommandSourceStack source) {
            return source.getSender().hasPermission(PERM_BASE);
        }

        @Override
        protected boolean execute(@NotNull final CommandContext context) throws CommandSyntaxException {
            final CommandSender sender = context.getSender();
            final String raw = NameArgument.resolve(context);
            if (raw == null || raw.isBlank()) {
                sender.sendMessage(Component.text(I18nManager.get("pluginid.error.invalid_name"), NamedTextColor.RED));
                sender.sendMessage(Component.text(I18nManager.get("pluginid.error.usage_load"), NamedTextColor.RED));
                return true;
            }
            final PluginManager pm = org.bukkit.Bukkit.getPluginManager();
            final File file = resolveJarFile(raw);
            if (file == null) {
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.load.file_not_found", raw), NamedTextColor.RED));
                return true;
            }
            final Plugin existing = findLoadedPlugin(pm, file, raw);
            if (existing != null) {
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.load.already_loaded", existing.getName()),
                        NamedTextColor.YELLOW));
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.load.hint_run", existing.getName()),
                        NamedTextColor.DARK_GRAY));
                return true;
            }
            try {
                final Plugin plugin = pm.loadPlugin(file);
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.load.loaded", plugin.getName()), NamedTextColor.GREEN));
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.load.not_scheduled_hint"), NamedTextColor.DARK_GRAY));
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.load.hint_run", plugin.getName()), NamedTextColor.GRAY));
            } catch (final Throwable t) {
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.load.failed", raw), NamedTextColor.RED));
                sender.sendMessage(Component.text("  " + t, NamedTextColor.DARK_GRAY));
            }
            return true;
        }
    }

    /**
     * {@code /pluginid run <name>} —— 真正启用一个已载入（或启动前未载入）的插件。
     * 启用才会触发身份注册、作用域登记与冲突检测；冲突时由 bootstrap 自动禁用并广播。
     * 已在运行的插件保持不变。
     */
    private static final class RunCommand extends LiteralNode {
        RunCommand() {
            super("run");
            children(new NameArgument(this::execute));
        }

        @Override
        public boolean requires(@NotNull final io.papermc.paper.command.brigadier.CommandSourceStack source) {
            return source.getSender().hasPermission(PERM_BASE);
        }

        @Override
        protected boolean execute(@NotNull final CommandContext context) throws CommandSyntaxException {
            final CommandSender sender = context.getSender();
            final String raw = NameArgument.resolve(context);
            if (raw == null || raw.isBlank()) {
                sender.sendMessage(Component.text(I18nManager.get("pluginid.error.invalid_name"), NamedTextColor.RED));
                sender.sendMessage(Component.text(I18nManager.get("pluginid.error.usage_run"), NamedTextColor.RED));
                return true;
            }
            final PluginManager pm = org.bukkit.Bukkit.getPluginManager();
            Plugin plugin = pm.getPlugin(raw);
            if (plugin == null) {
                // 允许输入 jar 基名/带后缀形式定位一个已 load 未 run 的实例
                plugin = findLoadedPlugin(pm, resolveJarFile(raw), null);
            }
            if (plugin == null) {
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.run.not_loaded", raw), NamedTextColor.RED));
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.run.hint_load", raw), NamedTextColor.DARK_GRAY));
                return true;
            }
            if (plugin.isEnabled()) {
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.run.already_running", plugin.getName()), NamedTextColor.YELLOW));
                return true;
            }
            pm.enablePlugin(plugin);
            if (plugin.isEnabled()) {
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.run.enabled", plugin.getName()), NamedTextColor.GREEN));
            } else {
                // 被身份引导禁用（缺 lmili.json / 委托不符 / 声明冲突）——原因见聊天栏 i18n 广播
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.run.disabled_by_identity", plugin.getName()), NamedTextColor.RED));
            }
            return true;
        }
    }

    /**
     * {@code /pluginid reload <name>} —— 重新载入：先禁用既有实例（若在运行），再从磁盘
     * 重新 load（含启动前未加载的插件）。载入后同样不自动启用，需 {@code /pluginid run}。
     */
    private static final class ReloadCommand extends LiteralNode {
        ReloadCommand() {
            super("reload");
            children(new NameArgument(this::execute));
        }

        @Override
        public boolean requires(@NotNull final io.papermc.paper.command.brigadier.CommandSourceStack source) {
            return source.getSender().hasPermission(PERM_BASE);
        }

        @Override
        protected boolean execute(@NotNull final CommandContext context) throws CommandSyntaxException {
            final CommandSender sender = context.getSender();
            final String raw = NameArgument.resolve(context);
            if (raw == null || raw.isBlank()) {
                sender.sendMessage(Component.text(I18nManager.get("pluginid.error.invalid_name"), NamedTextColor.RED));
                sender.sendMessage(Component.text(I18nManager.get("pluginid.error.usage_reload"), NamedTextColor.RED));
                return true;
            }
            final File file = resolveJarFile(raw);
            if (file == null) {
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.reload.file_not_found", raw), NamedTextColor.RED));
                return true;
            }
            final PluginManager pm = org.bukkit.Bukkit.getPluginManager();
            final Plugin old = findLoadedPlugin(pm, file, raw);
            if (old != null && old.isEnabled()) {
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.reload.disabling", old.getName()), NamedTextColor.GRAY));
                pm.disablePlugin(old);
            }
            try {
                final Plugin plugin = pm.loadPlugin(file);
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.reload.reloaded", plugin.getName()), NamedTextColor.GREEN));
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.load.not_scheduled_hint"), NamedTextColor.DARK_GRAY));
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.load.hint_run", plugin.getName()), NamedTextColor.GRAY));
            } catch (final Throwable t) {
                sender.sendMessage(Component.text(
                        I18nManager.get("pluginid.reload.failed", raw), NamedTextColor.RED));
                sender.sendMessage(Component.text("  " + t, NamedTextColor.DARK_GRAY));
            }
            return true;
        }
    }
    // Mili end
}