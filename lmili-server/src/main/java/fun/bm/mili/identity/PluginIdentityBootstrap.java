package fun.bm.mili.identity;

import fun.bm.mili.MiliLogger;
import fun.bm.mili.lmili.api.LMili;
import fun.bm.mili.lmili.api.identity.LifecycleState;
import fun.bm.mili.lmili.api.identity.LmiliJsonLoader;
import fun.bm.mili.lmili.api.identity.PluginId;
import fun.bm.mili.lmili.api.identity.PluginIdentity;
import fun.bm.mili.lmili.api.identity.PluginIdentityFallback;
import fun.bm.mili.lmili.api.identity.PluginIdentityManager;
import fun.bm.mili.lmili.api.identity.PluginRuntimeContext;
import fun.bm.mili.lmili.api.identity.PluginStatus;
import fun.bm.mili.lmili.api.identity.PluginType;
import fun.bm.mili.lmili.api.identity.SchedulerDomain;
import fun.bm.mili.lmili.api.identity.conflict.ConflictReason;
import fun.bm.mili.lmili.api.identity.conflict.PluginIdentityConflict;
import fun.bm.mili.lmili.api.identity.exception.InvalidPluginMetadataException;
import fun.bm.mili.lmili.i18n.I18nManager;
import fun.bm.mili.lmili.api.threading.Threading;
import fun.bm.mili.lmili.api.threading.ThreadingBackend;
import fun.bm.mili.lmili.thread.scheduler.PluginSchedulerBridge;
import fun.bm.mili.lmili.utils.NullPlugin;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.Plugin;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Server-side bootstrap wiring the LMili identity system into the Bukkit
 * plugin lifecycle. Implements V2 §12 &quot;Discover → Read → Parse → Validate
 * → Register Identity → Create Context → Create Domain → Activate&quot;.
 *
 * <p><b>强约束策略（§C LMili Required）</b>：
 * <ul>
 *   <li>每个 plugin 必须在 {@code lmili.json} 声明 scheduler delegation。</li>
 *   <li>{@code "schedulerDelegation": "LMILI"}（默认）→ plugin 被允许加载并注册 runtime context。</li>
 *   <li>{@code "schedulerDelegation": "BUKKIT"} → plugin 被允许加载但被标记为 LEGACY，
 *       log 警告（管理员应该让其迁移到 LMILI）。</li>
 *   <li>没有 {@code lmili.json} → plugin 被<b>强制禁用</b>并报告原因。</li>
 *   <li>声明了 {@code "schedulerDelegation": "LMILI_REQUIRED"} → plugin 被允许加载，
 *       同时强制其所有调度走 {@code Threading / LMili.scheduler()}；检测到直接
 *       {@code BukkitScheduler.runTask} 调用会被报告（但不禁用 plugin —— §18.4 不粗暴全局锁）。</li>
 * </ul>
 *
 * <p>Behavior:</p>
 * <ul>
 *   <li>{@link #install()} registers listeners and replays already-enabled plugins.</li>
 *   <li>On {@link PluginEnableEvent}, read {@code lmili.json} (or fall back to
 *       {@code plugin.yml}) and call {@link PluginIdentityManager#register}.</li>
 *   <li>On a duplicate id, the existing entry keeps its state and the conflict
 *       is recorded. The incoming plugin is marked CONFLICT.</li>
 *   <li>On {@link PluginDisableEvent} the context is removed and the registry
 *       entry is unregistered.</li>
 *   <li>Plugin 没有声明 → {@link #enforceLmiliRequired(Plugin)} 立即 disable。</li>
 * </ul>
 */
public final class PluginIdentityBootstrap implements Listener {

    private static final String LOG_PREFIX = "[LMili][PluginID] ";

    /** 冲突广播接收权限（与 {@code /pluginid} 一致）。 */
    private static final String PERM_IDENTITY_ADMIN = "mili.admin.identity";

    private final Set<String> seenPluginNames = ConcurrentHashMap.newKeySet();
    private final ConcurrentMap<String, Plugin> bukkitById = new ConcurrentHashMap<>();

    public PluginIdentityBootstrap() {}

    /**
     * Register listeners and catch up on already-enabled plugins. Idempotent.
     */
    public void install() {
        final Plugin host = resolveHostPlugin();
        Bukkit.getPluginManager().registerEvents(this, host);
        for (final Plugin p : Bukkit.getPluginManager().getPlugins()) {
            if (p.isEnabled()) {
                handlePluginEnable(p);
            }
        }
    }

    private Plugin resolveHostPlugin() {
        for (final String candidate : new String[]{"LMili", "Mili", "mili"}) {
            try {
                final Plugin p = Bukkit.getPluginManager().getPlugin(candidate);
                if (p != null) return p;
            } catch (final Throwable ignored) { }
        }
        return NullPlugin.INSTANCE;
    }

    /**
     * §C 严格模式：强制禁用 plugin + 取消 seenPluginNames 标记让下次 enable 时
     *     能被重新识别。后续 plugin 仍可被手动加载（修 lmili.json 后 reload）。
     */
    private void enforceDisable(@NotNull final Plugin bukkitPlugin, @NotNull final String reason) {
        try {
            Bukkit.getPluginManager().disablePlugin(bukkitPlugin);
        } catch (final Throwable t) {
            MiliLogger.LOGGER.warn("{}disablePlugin({}) failed: {}", LOG_PREFIX, bukkitPlugin.getName(), t.toString());
        }
        // seenPluginNames 已 add；下次 reload 时才会再次走 handlePluginEnable。
        // 这里让 disablePlugin 触发 PluginDisableEvent → handlePluginDisable 会被调，
        // 但我们的 handlePluginDisable 依赖 seenPluginNames.remove 早返回。我们
        // 直接 remove 让它能正确清理（其实 disabled 的 plugin 不需要清理 runtime ctx，
        // 因为 buildContext() 没被调过 —— ctx 仍未注册）。
        seenPluginNames.remove(bukkitPlugin.getName());
        MiliLogger.LOGGER.warn("{}plugin {} forced disabled: {}", LOG_PREFIX,
                bukkitPlugin.getName(), reason);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPluginEnableMonitor(final PluginEnableEvent event) {
        handlePluginEnable(event.getPlugin());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPluginDisableMonitor(final PluginDisableEvent event) {
        handlePluginDisable(event.getPlugin());
    }

    private void handlePluginEnable(final Plugin bukkitPlugin) {
        if (bukkitPlugin == null) return;
        final String name = bukkitPlugin.getName();
        if (name == null || name.isEmpty()) return;
        if (!seenPluginNames.add(name)) return;

        final IdentityResolution resolution = resolveIdentity(bukkitPlugin, name);
        final PluginIdentity incoming = resolution.identity();

        // §C LMili Required 严格策略（26.2+）：plugin 没有 lmili.json 或 delegation
        // 不是 LMILI_REQUIRED → 立即禁用 plugin 并拒绝加载。
        //
        // 历史上（§18.9）曾放过没有 lmili.json 的 plugin（BUKKIT_ONLY fallback），
        // 但这导致观测失效 / 线程碎片 / quota 失效。本次收紧。
        if (!"lmili.json".equals(incoming.source())) {
            MiliLogger.LOGGER.error("{}plugin {} has NO lmili.json. Per §C LMili Required, "
                    + "this plugin is being DISABLED. Add lmili.json with schedulerDelegation "
                    + "field (must equal \"LMILI_REQUIRED\") and reload.",
                    LOG_PREFIX, name);
            enforceDisable(bukkitPlugin, "missing lmili.json");
            return;
        }
        if (incoming.delegation() != fun.bm.mili.lmili.api.identity.SchedulerDelegation.LMILI_REQUIRED) {
            MiliLogger.LOGGER.error("{}plugin {} declared schedulerDelegation={}; "
                    + "only LMILI_REQUIRED is accepted in LMili 26.2+.",
                    LOG_PREFIX, name, incoming.delegation());
            enforceDisable(bukkitPlugin, "non-LMILI_REQUIRED delegation");
            return;
        }

        MiliLogger.LOGGER.info("{}plugin {} accepted (delegation={}, source={})",
                LOG_PREFIX, name, incoming.delegation(), incoming.source());
        final PluginIdentityManager manager = LMili.getPluginIdentityManager();
        final PluginIdentity registered = manager.register(incoming);

        if (!registered.id().equals(incoming.id())
                || !registered.version().equals(incoming.version())) {
            logConflict(name, incoming, manager);
            return;
        }

        // Mili start - fix（S-15）：同 id + 同版本也可能来自不同 Bukkit 插件实例。
        // 此时 manager 已记 INSTANCE_MISMATCH 冲突并保留原身份，但 registered 的
        // bukkitPluginName 与本次传入的不一致 —— 必须拒绝后加载的实例，
        // 否则它会拿到前者的 RuntimeContext / SchedulerDomain / 配额继续运行。
        final String registeredBukkitName = registered.bukkitPluginName();
        if (registeredBukkitName != null && name != null && !registeredBukkitName.equals(name)) {
            logConflict(name, incoming, manager);
            enforceDisable(bukkitPlugin, "identity " + registered.id().value()
                    + "@" + registered.version() + " already owned by Bukkit plugin '"
                    + registeredBukkitName + "'");
            return;
        }

        // Mili start - fix：主类声明闭包校验（加载期只检查声明范围，不做全 jar 链接）。
        final fun.bm.mili.identity.scope.DeclaredScopeResolver.Scope scope;
        try {
            scope = fun.bm.mili.identity.scope.DeclaredScopeResolver.resolve(bukkitPlugin, resolution.loaded());
        } catch (final InvalidPluginMetadataException e) {
            MiliLogger.LOGGER.error("{}plugin {} declared mainClass scope failed validation: {}",
                    LOG_PREFIX, name, e.getMessage());
            enforceDisable(bukkitPlugin, "invalid mainClass declaration: " + e.getMessage());
            return;
        }

        // Mili start - fix：显式互斥声明（conflicts / provides）—— 保留先运行者，禁用后进入者。
        final String conflictWith = detectDeclaredConflict(registered, manager);
        if (conflictWith != null) {
            MiliLogger.LOGGER.warn("{}plugin {} conflicts with {} per lmili.json declaration; disabling incoming",
                    LOG_PREFIX, name, conflictWith);
            final PluginIdentity existingIdentity = manager.getAll().stream()
                    .filter(p -> (p.bukkitPluginName() != null && p.bukkitPluginName().equals(conflictWith))
                            || p.name().equals(conflictWith))
                    .findFirst().orElse(registered);
            manager.setStatus(registered.id(), PluginStatus.CONFLICT);
            LMili.pluginLifecycleBus().fireConflict(new PluginIdentityConflict(
                    registered.id(), existingIdentity, registered, ConflictReason.DECLARED_CONFLICT));
            broadcastConflict(name, conflictWith);
            enforceDisable(bukkitPlugin, "declared conflict with " + conflictWith);
            return;
        }
        // Mili end

        // Hot reload: if a runtime context already exists for this PluginId,
        // clean up the old runtime (cancel tasks, clear indices) before
        // building a new one. This ensures Identity, RuntimeContext,
        // SchedulerDomain, Metrics and Bukkit Plugin stay in sync.
        final PluginId registeredId = registered.id();
        final PluginRuntimeContext existing = PluginRuntimeContext.forPluginId(registeredId);
        if (existing != null) {
            MiliLogger.LOGGER.info("{}hot reload detected for {} — cleaning previous runtime",
                    LOG_PREFIX, registeredId.value());
            PluginSchedulerBridge.unloadPlugin(registeredId);
        }

        final PluginRuntimeContext ctx = buildContext(registered);
        // Mili start - grant ADMIN level for plugins that declared a high-privilege
        // lmili-abi capability. The ABI implementation re-checks this on every call,
        // so elevation here is the single authorisation point. Plugins without an
        // abi declaration keep their normal permission context.
        final fun.bm.mili.lmili.api.abi.AbiDeclaration abi = incoming.abi();
        if (abi != null && abi.isCurrentVersion() && abi.grantsAnyHighPrivilege()) {
            ctx.elevatePermission(fun.bm.mili.lmili.api.identity.PermissionLevel.ADMIN);
            MiliLogger.LOGGER.info("{}plugin {} granted ADMIN via lmili-abi capabilities {}",
                    LOG_PREFIX, name, abi.capabilities());
        }
        // Mili end
        // Mili start - fix: 登记运行期作用域（供统一调度的越界提交执法使用）。
        fun.bm.mili.identity.scope.PluginScopeRegistry.getInstance()
                .register(bukkitPlugin, registered.id(), scope);
        // Mili end
        // Mili start - fix: 应用 lmili.json 的 permissions 声明。改造前
        // PermissionContext.granted 从未被填充，插件没有任何细粒度权限申请入口。
        if (resolution.loaded() != null) {
            for (final String action : resolution.loaded().permissions()) {
                ctx.permissionContext().grant(action);
            }
        }
        // Mili start - fix: 依赖声明登记进诊断索引，使「dependencies」可被查询/告警
        if (resolution.loaded() != null) {
            fun.bm.mili.lmili.api.identity.DependencyDiagnostics.declare(
                    registeredId, resolution.loaded().dependencies());
        }
        // Mili end
        // If a runtime context already existed for this PluginId (hot reload),
        // the old one was cleaned up before building the new context.
        PluginRuntimeContext.registerForPlugin(name, ctx);
        // V2 §18: also index by PluginId so the runtime can locate the live
        // context (quota/observability/domain) without a Bukkit name.
        PluginRuntimeContext.registerForPluginId(registered.id(), ctx);
        bukkitById.put(name, bukkitPlugin);
        logRegistered(name, ctx);

        // Mili start - fix: 声明 "resourcePack": true 的插件获得专用线程通道。
        // 该通道也是 LMili 派发服务端资源包事件的落点；未声明的插件不会创建任何线程。
        if (resolution.loaded() != null && resolution.loaded().resourcePack()) {
            try {
                fun.bm.mili.lmili.thread.resourcepack.ResourcePackThreads.onPluginEnabled(registeredId);
            } catch (final Throwable t) {
                MiliLogger.LOGGER.warn("{}failed to open resource-pack channel for {}",
                        LOG_PREFIX, registeredId.value(), t);
            }
        }
        // Mili end

        // Flush pending capture stats (spark 早于 LMili bootstrap 注册 → ctx 之前为 null，
        // 报告被暂存在 LocalStats；现在 ctx 就绪，把数字写回 quota / observability）
        try {
            fun.bm.mili.lmili.api.observability.PluginSchedulerCapture cap =
                    fun.bm.mili.lmili.api.LMili.schedulerCapture();
            if (cap != null) {
                fun.bm.mili.lmili.api.observability.PluginSchedulerCapture.CaptureStats stats =
                        cap.statsOf(registered.id());
                if (stats.submitsReported() > 0 || stats.completesReported() > 0
                        || stats.failuresReported() > 0) {
                    if (stats.submitsReported() > 0) {
                        for (long i = 0; i < stats.submitsReported(); i++) {
                            ctx.resourceQuota().onTaskSubmit();
                        }
                    }
                    if (stats.totalExecutionNanos() > 0) {
                        ctx.resourceQuota().onTaskFinish(stats.totalExecutionNanos(), true);
                    }
                    if (stats.failuresReported() > 0) {
                        for (long i = 0; i < stats.failuresReported(); i++) {
                            ctx.observability().recordTaskFailed();
                        }
                    }
                    MiliLogger.LOGGER.info("{}captured pending stats for {}: submits={}, completes={}, failures={}",
                            LOG_PREFIX, registered.id().value(),
                            stats.submitsReported(), stats.completesReported(),
                            stats.failuresReported());
                }
            }
        } catch (Throwable t) {
            // §6.2 fail-safe
        }
    }

    private void handlePluginDisable(final Plugin bukkitPlugin) {
        if (bukkitPlugin == null) return;
        final String name = bukkitPlugin.getName();
        if (name == null) return;
        if (!seenPluginNames.remove(name)) return;

        final PluginIdentityManager mgr = LMili.getPluginIdentityManager();
        final PluginIdentity current = mgr.findByBukkitName(name).orElse(null);

        if (current != null) {
            // V2 §5 full unload sequence:
            // 1. lifecycle → DISABLING
            final PluginRuntimeContext ctx = PluginRuntimeContext.forPluginId(current.id());
            if (ctx != null) {
                ctx.setLifecycleState(LifecycleState.DISABLING);
            }

            // 2. cancel pending scheduler tasks + clear scheduler tracking
            PluginSchedulerBridge.unloadPlugin(current.id());

            // Mili start - fix: 插件禁用时同步释放其通过 Threading API 创建的
            // executor/scheduler 池，防止池缓存随反复加载/禁用无限增长。
            try {
                final ThreadingBackend threading = Threading.backend();
                if (threading != null) {
                    threading.evictPluginResources(current.id());
                }
            } catch (final Throwable t) {
                MiliLogger.LOGGER.warn("{}failed to evict threading resources for {}",
                        LOG_PREFIX, current.id().value(), t);
            }
            // Mili end

            // Mili start - fix: 插件卸载时丢弃其尚未执行的指令注册项（否则禁用后命令仍会被注册），
            // 并关闭其资源包专用线程通道（随 evictPluginResources 同一生命周期）。
            try {
                fun.bm.mili.lmili.thread.command.CommandRegistrationDispatcher.drop(name);
            } catch (final Throwable t) {
                MiliLogger.LOGGER.warn("{}failed to drop pending command registrations for {}",
                        LOG_PREFIX, name, t);
            }
            try {
                fun.bm.mili.lmili.thread.resourcepack.ResourcePackThreads.onPluginDisabled(current.id());
            } catch (final Throwable t) {
                MiliLogger.LOGGER.warn("{}failed to close resource-pack channel for {}",
                        LOG_PREFIX, current.id().value(), t);
            }
            // Mili end

            // 3. registry → UNLOADED then unregister
            mgr.setStatus(current.id(), PluginStatus.UNLOADED);
            mgr.unregister(current.id());
            // Mili start - fix: 同步注销运行期作用域索引（类名 → 属主），避免残留误判
            fun.bm.mili.identity.scope.PluginScopeRegistry.getInstance().unregister(current.id());
            // Mili end
        }

        // 4. remove Bukkit-name context index
        PluginRuntimeContext.unregisterForPlugin(name);
        bukkitById.remove(name);

        MiliLogger.LOGGER.info("{}unregistered {}", LOG_PREFIX, name);
    }

    /**
     * Mili start - fix：按 lmili.json 的 {@code conflicts} / {@code provides} 声明检测互斥。
     *
     * <p>对称检测：不仅看新插件声明了谁，也看既有插件是否声明了冲突本插件
     * （否则后进入者反而挤掉先运行者）。返回与之冲突的插件展示名；无冲突返回 {@code null}。</p>
     */
    @Nullable
    private String detectDeclaredConflict(@NotNull final PluginIdentity incoming,
                                          @NotNull final PluginIdentityManager manager) {
        for (final String raw : incoming.conflicts()) {
            final PluginId other = PluginId.parseNullable(raw);
            if (other == null || other.equals(incoming.id())) continue;
            final var found = manager.find(other);
            if (found.isPresent()) {
                return displayName(found.get());
            }
        }
        for (final PluginIdentity existing : manager.getAll()) {
            if (existing.id().equals(incoming.id())) continue;
            for (final String raw : existing.conflicts()) {
                final PluginId other = PluginId.parseNullable(raw);
                if (other != null && other.equals(incoming.id())) {
                    return displayName(existing);
                }
            }
            for (final String capability : incoming.provides()) {
                if (capability == null || capability.isBlank()) continue;
                for (final String otherCapability : existing.provides()) {
                    if (capability.equalsIgnoreCase(otherCapability)) {
                        return displayName(existing);
                    }
                }
            }
        }
        return null;
    }

    private static String displayName(@NotNull final PluginIdentity identity) {
        return identity.bukkitPluginName() != null ? identity.bukkitPluginName() : identity.name();
    }

    /**
     * Mili start - fix：冲突自动禁用后以 i18n 文案广播到聊天栏（控制台 + 在线管理员）。
     *
     * <p>文案见契约文档「运行时加载与冲突」：｛0｝为被禁用的后进入者，｛1｝为先运行者。</p>
     */
    private void broadcastConflict(@NotNull final String incoming, @NotNull final String existing) {
        try {
            final Component message = Component.text(
                    I18nManager.get("pluginid.conflict.chat", incoming, existing), NamedTextColor.RED);
            Bukkit.getConsoleSender().sendMessage(message);
            for (final org.bukkit.entity.Player player : Bukkit.getOnlinePlayers()) {
                if (player.hasPermission(PERM_IDENTITY_ADMIN)) {
                    player.sendMessage(message);
                }
            }
        } catch (final Throwable t) {
            MiliLogger.LOGGER.warn("{}failed to broadcast conflict message: {}", LOG_PREFIX, t.toString());
        }
    }

    private PluginRuntimeContext buildContext(@NotNull final PluginIdentity registered) {
        SchedulerDomain inherited = null;
        if (registered.type() == PluginType.ADDON) {
            inherited = registered.parentId()
                    .flatMap(LMili.getPluginIdentityManager()::find)
                    .map(PluginIdentity::id)
                    .map(parentId -> SchedulerDomain.forAddon(registered.id(), parentId))
                    .orElse(null);
        }
        // Mili start - fix: 必须先把身份推进到 ACTIVE，再构建 runtime context。
        // SchedulerDomain / ResourceQuota / PermissionContext 都由 identity.status() 派生
        // （见 PluginRuntimeContext#forIdentity）。原顺序（先用注册时的 DISCOVERED 身份建 ctx，
        // 随后才 setStatus(ACTIVE)）会让 ctx 固化"拒绝调度"的域/配额/权限，导致插件在
        // onEnable 期间提交调度时被 requireScheduleSlot 误拒（SecurityException: ... in status
        // DISCOVERED cannot submit scheduler tasks）。setStatus 返回按值替换后的新身份。
        final PluginIdentity active = LMili.getPluginIdentityManager()
                .setStatus(registered.id(), PluginStatus.ACTIVE)
                .orElse(registered);
        final PluginRuntimeContext ctx = PluginRuntimeContext.forIdentity(active, inherited);
        ctx.setLifecycleState(fun.bm.mili.lmili.api.identity.LifecycleState.ACTIVE);
        return ctx;
    }

    private void logRegistered(@NotNull final String name,
                               @NotNull final PluginRuntimeContext ctx) {
        final PluginIdentity id = ctx.identity();
        MiliLogger.LOGGER.info("{}Registered {} ({}) id={} version={} status={} type={}",
                LOG_PREFIX,
                name,
                id.source(),
                id.id().value(),
                id.version(),
                ctx.lifecycleState(),
                id.type());
    }

    private void logConflict(@NotNull final String name,
                             @NotNull final PluginIdentity incoming,
                             @NotNull final PluginIdentityManager manager) {
        final PluginIdentityConflict conflict = manager.getConflicts(incoming.id())
                .stream()
                .filter(c -> c.incoming().id().equals(incoming.id())
                        && c.incoming().version().equals(incoming.version()))
                .reduce((a, b) -> b) // latest
                .orElse(null);
        if (conflict == null) {
            MiliLogger.LOGGER.warn("{}Conflict detected: {} id={} version={} reason=UNKNOWN",
                    LOG_PREFIX, name, incoming.id().value(), incoming.version());
            return;
        }
        MiliLogger.LOGGER.warn("{}Conflict detected: {} id={} version={} reason={} existing={}@{} incoming={}@{}",
                LOG_PREFIX,
                name,
                conflict.id().value(),
                incoming.version(),
                conflict.reason(),
                conflict.existing().name(), conflict.existing().version(),
                conflict.incoming().name(), conflict.incoming().version());
    }

    /**
     * Resolve the identity for a Bukkit plugin. Prefers {@code lmili.json};
     * falls back to {@link PluginIdentityFallback#fromBukkitPlugin}.
     */
    @NotNull
    private IdentityResolution resolveIdentity(@NotNull final Plugin bukkitPlugin,
                                               @NotNull final String name) {
        LmiliJsonLoader.Loaded loaded = null;
        try {
            loaded = LmiliJsonLoader.load(bukkitPlugin.getClass().getClassLoader());
        } catch (final Throwable t) {
            MiliLogger.LOGGER.warn("{}failed reading lmili.json from {}: {}",
                    LOG_PREFIX, name, t.toString());
        }
        if (loaded != null) {
            // Mili start - fix: 保留原始 Loaded（含 resourcePack 声明）供调用方接线使用
            return new IdentityResolution(PluginIdentity.of(
                    loaded.id(),
                    loaded.name(),
                    loaded.version(),
                    loaded.publisher(),
                    loaded.type(),
                    loaded.parentId(),
                    "lmili.json",
                    name,
                    loaded.delegation(),
                    loaded.mainClasses(),
                    loaded.checkAll(),
                    loaded.conflicts(),
                    loaded.provides(),
                    loaded.abi()), loaded);
            // Mili end
        }
        // §C 26.2+: 没有 lmili.json → 不再走 PluginIdentityFallback。
        // handlePluginEnable 通过 resolveIdentity 返回的 PluginIdentity.source() 判断
        // 是 "lmili.json" 还是 "auto-discovery (Bukkit)"，分别处理（前者正常，
        // 后者 enforceDisable）。
        //
        // 兜底：返回 source = "auto-discovery (Bukkit)" 的 LEGACY 身份，让
        // handlePluginEnable 在下一行 enforceDisable。
        return new IdentityResolution(PluginIdentityFallback.forBukkit(name, "0.0.0"), null);
    }

    /**
     * Mili start - fix: 身份解析结果 + 原始 {@code lmili.json} 载荷。
     *
     * <p>此前 {@code resolveIdentity} 读出 {@code Loaded} 后只保留身份，声明字段被丢弃，
     * 调用方无法知道插件是否申请了资源包通道。现在原样带出，供 enable/disable 接线使用。</p>
     */
    private record IdentityResolution(@NotNull PluginIdentity identity,
                                      @Nullable LmiliJsonLoader.Loaded loaded) {
    }
    // Mili end
}