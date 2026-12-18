package fun.bm.mili.lmili.thread.scheduler;

import com.mojang.logging.LogUtils;
import fun.bm.mili.lmili.api.LMili;
import fun.bm.mili.lmili.api.identity.PluginId;
import fun.bm.mili.lmili.api.identity.PluginRuntimeContext;
import fun.bm.mili.lmili.thread.scheduler.api.EntityScheduler;
import fun.bm.mili.lmili.thread.scheduler.api.EntityTask;
import fun.bm.mili.lmili.thread.scheduler.api.MiliScheduler;
import fun.bm.mili.lmili.thread.scheduler.api.RegionTask;
import fun.bm.mili.lmili.thread.scheduler.api.TaskHandle;
import fun.bm.mili.lmili.thread.scheduler.security.SchedulerGuard;
import fun.bm.mili.lmili.thread.scheduler.security.SchedulerGuard.Admission;
import fun.bm.mili.lmili.thread.scheduler.security.SchedulerGuard.Reservation;
import fun.bm.mili.lmili.thread.scheduler.security.SchedulerGuard.Source;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.Collection;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

/**
 * Bridge between the LMili Plugin Identity system and the Mili scheduler.
 *
 * <p>Every task submitted through the public {@code Mili.scheduler()} API
 * must carry a {@link PluginId} owner. This bridge:</p>
 * <ul>
 *   <li>Delegates admission to {@link SchedulerGuard} — the single rule source
 *       for lifecycle / quota / domain / reservation checks</li>
 *   <li>Tracks submitted {@link TaskHandle}s per owner so they can be
 *       cancelled when the plugin is disabled or unloaded</li>
 *   <li>Wraps every task body with {@link LMili#bindCurrentOwner} /
 *       {@link LMili#clearCurrentOwner()} so nested scheduler calls
 *       inherit the same owner</li>
 *   <li>Records quota and observability counters on the owner's
 *       {@link PluginRuntimeContext}</li>
 * </ul>
 *
 * <p>Initialised once during server bootstrap by
 * {@link fun.bm.mili.api.internal.PublicSchedulerAdapter}.</p>
 */
public final class PluginSchedulerBridge {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static volatile MiliScheduler SCHEDULER;

    /** Per-owner set of live (pending) task handles. */
    private static final ConcurrentMap<PluginId, Set<TaskHandle>> TASKS_BY_OWNER =
            new ConcurrentHashMap<>();

    /**
     * 已提示过「启动期临时放行」的属主，避免同一插件在 onEnable 内每个任务刷一行日志。
     */
    private static final Set<PluginId> PROVISIONAL_NOTED = ConcurrentHashMap.newKeySet();

    private PluginSchedulerBridge() {}

    // ---- lifecycle -------------------------------------------------------

    /**
     * Initialise the bridge with the internal scheduler. Idempotent —
     * subsequent calls are silently ignored.
     */
    public static void init(@NotNull final MiliScheduler scheduler) {
        if (SCHEDULER != null) return;
        SCHEDULER = scheduler;
        LOGGER.info("[PluginSchedulerBridge] Initialised");

        // Mili start - fix: 统一调度就绪 —— 派发启动期积压的插件指令注册。
        // 在此之前 enable 的插件其命令注册只排队不执行（见 CommandRegistrationDispatcher），
        // 此处是"可以安全在全局 tick 线程串行注册"的信号点；失败仅降级不阻断启动。
        try {
            fun.bm.mili.lmili.thread.command.CommandRegistrationDispatcher.onSchedulerReady();
        } catch (final Throwable t) {
            LOGGER.warn("[PluginSchedulerBridge] command registration flush failed", t);
        }
        // Mili end

        // Mili start - fix: 装配内容登记权威注册表（内容时间刻与 Nexus 下发的前提）。
        try {
            fun.bm.mili.api.Mili.registerContentRegistry(
                    fun.bm.mili.content.ServerContentRegistry.getInstance());
        } catch (final Throwable t) {
            LOGGER.warn("[PluginSchedulerBridge] content registry wiring failed", t);
        }
        // Mili end
    }

    /** @return true after {@link #init} has been called. */
    public static boolean isReady() {
        return SCHEDULER != null;
    }

    // ---- task submission -------------------------------------------------

    /**
     * Submit a {@link RegionTask} tracked under the given owner.
     *
     * @param owner the submitting plugin's id
     * @param task  the raw region task
     * @return the task handle returned by the internal scheduler
     * @throws SecurityException if the owner is not {@code lmili.system} and
     *         its current status does not allow scheduling
     * @throws IllegalStateException if the bridge has not been initialised
     */
    @NotNull
    public static TaskHandle submit(@NotNull final PluginId owner,
                                    @NotNull final RegionTask task) {
        final MiliScheduler sched = SCHEDULER;
        if (sched == null) {
            throw new IllegalStateException(
                    "PluginSchedulerBridge not initialised");
        }

        // 1. Lifecycle / quota / guard admission —— 规则单一来源，避免三处漂移
        final Admission admission = checkAdmission(owner, Source.PUBLIC_API);

        // 2. Wrap with owner-stamped execution context
        final RegionTask stamped = ownerStamped(owner, task);

        // 3. Submit to internal scheduler
        final TaskHandle handle;
        try {
            handle = sched.submit(stamped);
        } catch (final Throwable t) {
            rollbackSubmission(owner, admission);
            throw t;
        }

        // 4. Track the handle; remove from tracking on completion
        trackHandle(owner, handle, admission.reservation());

        return handle;
    }

    /**
     * Submit a delayed {@link RegionTask} tracked under the given owner.
     *
     * <p>Mili start - fix: 新增真实延迟提交路径。此前公共 API 的延迟任务只能
     * 靠 {@code runAsync + sleep} 模拟，无法取消、不受插件禁用联锁，且白占线程。
     * 本方法复用与 {@link #submit} 相同的 lifecycle 准入、配额与追踪语义，
     * 仅将提交动作换为 {@link MiliScheduler#scheduleDelayed}。</p>
     *
     * @param owner the submitting plugin's id
     * @param task  the raw region task
     * @param delay 延迟时间
     * @param unit  时间单位
     * @return 任务句柄（到期前可取消）
     * @throws SecurityException if the owner is not allowed to schedule
     * @throws IllegalStateException if the bridge has not been initialised
     */
    @NotNull
    public static TaskHandle submitDelayed(@NotNull final PluginId owner,
                                           @NotNull final RegionTask task,
                                           final long delay,
                                           @NotNull final TimeUnit unit) {
        return submitDelayedInternal(owner, task, delay, unit, Source.PUBLIC_API);
    }

    /**
     * Bukkit 兼容桥来源的延迟提交。
     *
     * <p>Mili start - fix: 兼容桥查不到属主时会退化为 {@code lmili.system}；
     * 若按普通 PUBLIC_API 提交会占用 system 份额，把「未知属主」洗成内部任务。
     * 本入口让守卫按 {@link Source#BUKKIT_BRIDGE} 归类为 anonymous 受限名额。</p>
     */
    @NotNull
    public static TaskHandle submitDelayedViaBridge(@NotNull final PluginId owner,
                                                    @NotNull final RegionTask task,
                                                    final long delay,
                                                    @NotNull final TimeUnit unit) {
        return submitDelayedInternal(owner, task, delay, unit, Source.BUKKIT_BRIDGE);
    }

    private static TaskHandle submitDelayedInternal(@NotNull final PluginId owner,
                                                    @NotNull final RegionTask task,
                                                    final long delay,
                                                    @NotNull final TimeUnit unit,
                                                    @NotNull final Source source) {
        final MiliScheduler sched = SCHEDULER;
        if (sched == null) {
            throw new IllegalStateException(
                    "PluginSchedulerBridge not initialised");
        }

        // 1. Lifecycle / quota / guard admission（与 submit 一致，单一规则来源）
        final Admission admission = checkAdmission(owner, source);

        // 2. Wrap with owner-stamped execution context
        final RegionTask stamped = ownerStamped(owner, task);

        // 3. 提交到权威调度器的真实延迟队列（到期前可取消，取消触发 recordTerminal）
        final TaskHandle handle;
        try {
            handle = sched.scheduleDelayed(stamped, delay, unit);
        } catch (final Throwable t) {
            rollbackSubmission(owner, admission);
            throw t;
        }

        // 4. Track the handle; remove from tracking on completion
        trackHandle(owner, handle, admission.reservation());

        return handle;
    }

    /**
     * Submit an entity task tracked under the given owner.
     *
     * @param owner the submitting plugin's id
     * @param ref   entity reference
     * @param task  the entity task
     * @return the task handle
     * @throws SecurityException if the owner is not allowed to schedule
     * @throws IllegalStateException if the bridge has not been initialised
     */
    @NotNull
    public static TaskHandle submitEntity(@NotNull final PluginId owner,
                                          @NotNull final EntityScheduler.EntityRef ref,
                                          @NotNull final EntityTask task) {
        final MiliScheduler sched = SCHEDULER;
        if (sched == null) {
            throw new IllegalStateException(
                    "PluginSchedulerBridge not initialised");
        }

        // Lifecycle / quota / guard admission（与 submit 一致，单一规则来源）
        final Admission admission = checkAdmission(owner, Source.ENTITY_API);

        final EntityTask stamped = new EntityTask() {
            @Override
            public void execute(@NotNull final EntityTask.EntityTaskContext context) throws Exception {
                LMili.bindCurrentOwner(owner);
                final long start = System.nanoTime();
                boolean ok = true;
                try {
                    task.execute(context);
                } catch (final Throwable t) {
                    ok = false;
                    throw t;
                } finally {
                    LMili.clearCurrentOwner();
                    recordExecution(owner, System.nanoTime() - start, ok);
                }
            }

            @Override
            public @NotNull String name() {
                return "[" + owner.value() + "] " + task.name();
            }

            @Override
            public void onCancel() {
                task.onCancel();
            }
        };

        final TaskHandle handle;
        try {
            handle = sched.forEntity(ref).submit(stamped);
        } catch (final Throwable t) {
            rollbackSubmission(owner, admission);
            throw t;
        }
        trackHandle(owner, handle, admission.reservation());
        return handle;
    }

    // ---- admission -------------------------------------------------------

    /**
     * 统一的属主准入（单参重载，供既有测试与内部调用）。
     *
     * <p><b>Mili start - fix</b>：准入规则集中到 {@link SchedulerGuard}，本方法只做
     * 「调用守卫 → 抛异常 → 记账」的薄封装。此前三条提交路径各自内联一份规则，
     * 且身份未注册时直接拒绝 —— 而适配层调用方常对提交结果 {@code future.join()}，
     * 启动期（onEnable）拒绝或阻塞都会把 Server 线程锁死。现在未注册身份由守卫
     * 有限额放行（不排队、不阻塞），注册完成后自动回到正常治理路径。</p>
     *
     * @param owner 提交方的插件身份
     * @throws SecurityException 身份已注册但不允许调度（禁用/失败/冲突/超配额/超域并发）
     */
    // 包私有（非 private）：供 PluginSchedulerBridgeAdmissionTest 直接验证启动期准入策略。
    static void checkAdmission(@NotNull final PluginId owner) {
        checkAdmission(owner, Source.PUBLIC_API);
    }

    /**
     * 带来源的准入（返回守卫判定，供提交路径记录受限名额并在终态释放）。
     */
    static Admission checkAdmission(@NotNull final PluginId owner,
                                    @NotNull final Source source) {
        final Admission admission = SchedulerGuard.getInstance().admit(owner, source);
        if (!admission.allowed()) {
            final PluginRuntimeContext ctx = PluginRuntimeContext.forPluginId(owner);
            if (ctx != null) {
                ctx.observability().recordPermissionDenied();
            }
            throw new SecurityException(admission.reason());
        }

        // Mili start - fix：运行期作用域执法 —— 即使守卫放行（身份、配额都合法），
        // 提交发起者仍可能不在插件声明的 mainClass 闭包内，或以 lmili.system 名义
        // 伪装提交。该判定只做一次类名查表 + 有限栈扫描，且仅对有明确声明范围的
        // 插件生效；内部来源不参与（内部组件本身就是受信执行体）。
        if (source != Source.INTERNAL) {
            final fun.bm.mili.identity.scope.PluginScopeRegistry.Decision scopeDecision =
                    fun.bm.mili.identity.scope.PluginScopeRegistry.getInstance().evaluate(owner);
            if (!scopeDecision.allowed()) {
                final PluginRuntimeContext scopeCtx = PluginRuntimeContext.forPluginId(owner);
                if (scopeCtx != null) {
                    scopeCtx.observability().recordPermissionDenied();
                }
                LOGGER.warn("[PluginSchedulerBridge] submission denied by scope enforcement "
                                + "for {}: {}", owner.value(), scopeDecision.reason());
                throw new SecurityException(scopeDecision.reason());
            }
        }
        // Mili end

        final PluginRuntimeContext ctx = PluginRuntimeContext.forPluginId(owner);
        if (ctx != null) {
            ctx.observability().recordSchedulerRequest();
            // Mili start - fix（S-07）：quota 已由守卫原子预留时不得重复计数，否则会计翻倍。
            if (!admission.quotaReserved()) {
                ctx.resourceQuota().onTaskSubmit();
            }
            // Mili end
        } else if (admission.reservation() == Reservation.PROVISIONAL
                && PROVISIONAL_NOTED.add(owner)) {
            LOGGER.debug("[PluginSchedulerBridge] identity {} not registered yet "
                    + "(startup window); provisional admission limited by SchedulerGuard",
                    owner.value());
        }
        return admission;
    }

    /** 释放一次准入占用的受限名额（与 {@link SchedulerGuard#admit} 配对）。 */
    static void releaseReservation(@NotNull final PluginId owner,
                                   @NotNull final Reservation reservation) {
        switch (reservation) {
            case PROVISIONAL -> SchedulerGuard.getInstance().releaseProvisional(owner);
            case SYSTEM, ANONYMOUS -> SchedulerGuard.getInstance().release(reservation);
            case NONE -> { }
        }
    }

    /**
     * 提交同步失败回滚（Mili start - fix：S-06 / S-08）。
     *
     * <p>底层调度器抛异常意味着任务从未真正进入执行队列：必须同时撤销守卫受限名额与
     * runtime quota 预留，否则 tasksQueued/submitted 虚增，后续配额误拒。
     * owner 从 admission 上下文取，不再依赖调用方重复传递身份参数。</p>
     */
    static void rollbackSubmission(@NotNull final PluginId owner,
                                  @NotNull final Admission admission) {
        releaseReservation(owner, admission.reservation());
        if (admission.quotaReserved()) {
            final PluginRuntimeContext ctx = PluginRuntimeContext.forPluginId(owner);
            if (ctx != null) {
                ctx.resourceQuota().rollbackSubmission();
            }
        }
    }

    // ---- operator actions ------------------------------------------------

    /**
     * Disable a plugin: cancel all pending (queued or running) tasks.
     *
     * <p>This is a <em>temporary</em> operator action — Identity, Runtime
     * Context, Metrics and the Bukkit plugin are all retained. Only the
     * scheduler tasks are cancelled and further submissions are rejected by
     * the lifecycle check in {@link #submit}.</p>
     *
     * @return the number of tasks that were successfully cancelled
     */
    public static int disablePlugin(@NotNull final PluginId owner) {
        final Set<TaskHandle> set = TASKS_BY_OWNER.get(owner);
        if (set == null) return 0;

        int cancelled = 0;
        for (final TaskHandle h : set) {
            if (h.cancel()) cancelled++;
            // Note: quota accounting for the cancelled handle is done by the
            // onComplete callback registered in trackHandle (recordTerminal).
        }
        set.clear();

        LOGGER.info("[PluginSchedulerBridge] Disabled {} — cancelled {} pending task(s)",
                owner.value(), cancelled);
        return cancelled;
    }

    /**
     * Unload a plugin: cancel pending tasks, remove all tracking and clean up
     * the runtime context. Called when the plugin is truly unloaded (Bukkit
     * {@code PluginDisableEvent} / hot-reload), NOT by operator disable.
     *
     * <p>Also cascades to addon plugins whose {@link PluginId} is a child of
     * the unloaded plugin (P1: parent unload must not leave addon tasks
     * running).</p>
     */
    public static void unloadPlugin(@NotNull final PluginId owner) {
        disablePlugin(owner);
        TASKS_BY_OWNER.remove(owner);

        // Cascade to child addons that inherit this plugin's scheduler domain.
        for (final PluginId tracked : TASKS_BY_OWNER.keySet()) {
            if (tracked.isChildOf(owner)) {
                disablePlugin(tracked);
                TASKS_BY_OWNER.remove(tracked);
                PluginRuntimeContext.unregisterForPluginId(tracked);
                // Mili start - fix: addon 的遗留调度任务追踪也要一并清理
                BukkitSchedulerBridge.onPluginUnloaded(tracked);
                // Mili end
                LOGGER.info("[PluginSchedulerBridge] Cascaded unload to addon {}", tracked.value());
            }
        }

        // Clean up the runtime context index
        PluginRuntimeContext.unregisterForPluginId(owner);

        // Mili start - fix: 同步清理该插件登记的内容条目与内容 tick 模板/追踪位置
        try {
            fun.bm.mili.content.ServerContentRegistry.getInstance().onPluginUnloaded(owner);
            fun.bm.mili.content.ContentTickEngine.getInstance().onPluginUnloaded(owner);
        } catch (final Throwable t) {
            LOGGER.warn("[PluginSchedulerBridge] content cleanup failed for {}: {}", owner.value(), t.toString());
        }
        // Mili end

        // Mili start - fix: 同步注销该插件注册的协调器组件，使其 onStop 纳入统一生命周期。
        // 与上下文索引、调度句柄一样，漏掉这一步会让插件组件在卸载后继续运行。
        try {
            final fun.bm.mili.lmili.api.coordinator.Coordinator coordinator = LMili.coordinator();
            if (coordinator instanceof fun.bm.mili.lmili.coordinator.MiliCoordinator mc) {
                mc.unregisterPluginComponents(owner);
            }
        } catch (final Throwable t) {
            LOGGER.warn("[PluginSchedulerBridge] failed to unregister coordinator components for {}: {}",
                    owner.value(), t.toString());
        }

        // Mili start - fix: 同步注销依赖诊断登记（与调度句柄、上下文索引一致收口）
        fun.bm.mili.lmili.api.identity.DependencyDiagnostics.unregister(owner);
        // Mili end

        // Mili start - fix: 遗留 Bukkit 调度器桥接（BukkitSchedulerBridge）的任务追踪表
        // 独立于 TASKS_BY_OWNER；不清理会在插件热重载/频繁装卸时持续累积（每个未完成任务
        // 一个条目）。这里连同 addon 子插件一并清理，语义与上方级联一致。
        final int legacyCleaned = BukkitSchedulerBridge.onPluginUnloaded(owner);
        if (legacyCleaned > 0) {
            LOGGER.info("[PluginSchedulerBridge] Cleaned {} legacy scheduler track(s) for {}",
                    legacyCleaned, owner.value());
        }
        // Mili end

        LOGGER.info("[PluginSchedulerBridge] Unloaded {}", owner.value());
    }

    // ---- task accounting -------------------------------------------------

    /**
     * Record the actual execution of a task on the owner's quota and
     * observability counters. Called from the owner-stamped wrappers after
     * {@code execute()} returns (success or failure).
     */
    private static void recordExecution(@NotNull final PluginId owner,
                                        final long executionNanos,
                                        final boolean success) {
        if (owner.equals(LMili.SYSTEM_OWNER_ID)) return;
        final PluginRuntimeContext ctx = PluginRuntimeContext.forPluginId(owner);
        if (ctx == null) return;
        ctx.resourceQuota().onTaskStart();
        ctx.resourceQuota().onTaskFinish(executionNanos, success);
        ctx.observability().recordExecutionNanos(executionNanos);
        if (!success) ctx.observability().recordTaskFailed();
    }

    /**
     * Record the terminal state of a tracked task. Fired from the
     * {@code onComplete} callback in {@link #trackHandle}.
     */
    private static void recordTerminal(@NotNull final PluginId owner,
                                       @NotNull final TaskHandle handle) {
        if (owner.equals(LMili.SYSTEM_OWNER_ID)) return;
        final PluginRuntimeContext ctx = PluginRuntimeContext.forPluginId(owner);
        if (ctx == null) return;

        switch (handle.state()) {
            case COMPLETED, FAILED -> {
                // Execution already recorded in the stamped wrapper; nothing to add.
                // (For tasks that complete without the wrapper running, the
                // wrapper's recordExecution still fires on the carrying thread.)
            }
            case CANCELLED -> ctx.resourceQuota().onTaskCancelled();
            default -> { }
        }
    }

    // ---- diagnostics ----------------------------------------------------

    /** @return the number of pending (tracked, not yet terminal) tasks for an owner. */
    public static int pendingTaskCount(@NotNull final PluginId owner) {
        final Set<TaskHandle> set = TASKS_BY_OWNER.get(owner);
        return set != null ? set.size() : 0;
    }

    /**
     * 探测一个 Bukkit plugin 是否在 Bukkit 全局 scheduler 上有 pending tasks
     * （即没走 LMili 调度）。
     *
     * <p>这是一个<b>提示性</b>检查，用于 {@code /pluginid status} 显示「plugin 走的是
     * BukkitScheduler，没被 LMili 追踪」。精确数字需要 Paper 内部 instrumentation，
     * 实际我们通过 plugin.isEnabled() + 是否在 {@link #TASKS_BY_OWNER} 中来判断
     * 近似状态。
     *
     * @param bukkit Bukkit plugin 对象（可能为 null）
     * @return true 表示 plugin 在 Bukkit 全局调度里有提交任务的迹象（即便 LMili 没追踪到）
     */
    public static boolean hasBukkitSchedulerTasks(org.bukkit.plugin.Plugin bukkit) {
        if (bukkit == null || !bukkit.isEnabled()) {
            return false;
        }
        // 启发式：plugin enabled + Bukkit Scheduler 还有 pending —— 标记为 true。
        // 真实 BukkitScheduler.getPendingTasks() 在 1.13+ 才支持；
        // Bukkit 内部用 CraftScheduler 维护队列。我们仅做"plugin 是否活跃"判断。
        // 该方法只用于状态提示，不影响调度正确性。
        try {
            int bukkitPending = org.bukkit.Bukkit.getScheduler().getPendingTasks().size();
            return bukkitPending > 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** @return a snapshot of all owners with at least one tracked task. */
    @NotNull
    public static Collection<PluginId> trackedOwners() {
        return Collections.unmodifiableSet(TASKS_BY_OWNER.keySet());
    }

    /** @return the internal scheduler reference (for direct access). */
    @Nullable
    public static MiliScheduler internalScheduler() {
        return SCHEDULER;
    }

    // ---- internals ------------------------------------------------------

    /**
     * 追踪句柄并配对释放守卫预留。
     *
     * <p>Mili start - fix: {@code lmili.system} 以前完全跳过追踪（不计数、不回调），
     * 成为「污染统一任务管理器」的隐蔽入口。现在 system 也会注册终态回调以释放其
     * 守卫名额，只是不进入按插件索引的 {@link #TASKS_BY_OWNER}（避免无界膨胀）。</p>
     */
    private static void trackHandle(@NotNull final PluginId owner,
                                    @NotNull final TaskHandle handle,
                                    @NotNull final Reservation reservation) {
        final boolean system = owner.equals(LMili.SYSTEM_OWNER_ID);
        if (!system) {
            final Set<TaskHandle> set = TASKS_BY_OWNER.computeIfAbsent(
                    owner, k -> ConcurrentHashMap.newKeySet());
            set.add(handle);
        }

        // Auto-remove on completion so the set stays lean, record the terminal
        // state on the owner's quota, and release the guard reservation.
        handle.onComplete(h -> {
            if (!system) {
                final Set<TaskHandle> set = TASKS_BY_OWNER.get(owner);
                if (set != null) set.remove(h);
            }
            recordTerminal(owner, h);
            releaseReservation(owner, reservation);
        });
    }

    /**
     * Wrap a RegionTask so that the owner's PluginId is bound on the
     * executing thread (propagating to nested scheduler calls) and is
     * visible in the task name.
     */
    private static RegionTask ownerStamped(@NotNull final PluginId owner,
                                           @NotNull final RegionTask task) {
        return new RegionTask() {
            @Override
            public void execute() throws Exception {
                LMili.bindCurrentOwner(owner);
                final long start = System.nanoTime();
                boolean ok = true;
                try {
                    task.execute();
                } catch (final Throwable t) {
                    ok = false;
                    throw t;
                } finally {
                    LMili.clearCurrentOwner();
                    recordExecution(owner, System.nanoTime() - start, ok);
                }
            }

            @Override
            public long regionId() { return task.regionId(); }

            @Override
            public boolean isBlocking() { return task.isBlocking(); }

            @Override
            public long timeoutMillis() { return task.timeoutMillis(); }

            @Override
            public @Nullable RegionTask.RegionContext regionContext() { return task.regionContext(); }

            @Override
            public @NotNull String name() {
                return "[" + owner.value() + "] " + task.name();
            }

            @Override
            public void onCancel() { task.onCancel(); }
        };
    }
}
