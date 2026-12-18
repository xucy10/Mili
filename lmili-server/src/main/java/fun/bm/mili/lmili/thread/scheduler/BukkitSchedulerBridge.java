package fun.bm.mili.lmili.thread.scheduler;

import com.mojang.logging.LogUtils;
import fun.bm.mili.lmili.api.LMili;
import fun.bm.mili.lmili.api.identity.PluginId;
import fun.bm.mili.lmili.api.identity.PluginIdentityManager;
import fun.bm.mili.lmili.runtime.exec.ManagedExecutors;
import fun.bm.mili.lmili.thread.scheduler.api.TaskHandle;
import fun.bm.mili.lmili.thread.scheduler.security.SchedulerGuard;
import io.papermc.paper.threadedregions.RegionizedServer;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.scheduler.CraftTask;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 遗留 Bukkit 全局调度器（{@code CraftScheduler}）到 LMili 调度体系的桥接。
 *
 * <p><strong>背景</strong>：Folia 把 {@code CraftScheduler.handle} 改成无条件抛
 * {@link UnsupportedOperationException}，理由是区域线程模型下不存在"主线程"。
 * 这导致全部旧式 {@code runTask*} / {@code runTaskTimer*} / {@code callSyncMethod}
 * API 失效——大量既有插件（尤其 CraftEngine、各类工具插件）依赖它们。
 *
 * <p><strong>本桥的做法</strong>：不再重建 Paper 式的 pending 链表 + 主线程心跳
 * （那套结构依赖一个不存在的主线程），而是把任务交给 LMili 自己的调度设施：
 * <ul>
 *   <li>同步任务（{@code isSync()}）：实际执行点固定在 <b>全局 tick 线程</b>
 *       （{@link RegionizedServer#addTask}），这是 LMili/Folia 下唯一的全局串行点，
 *       与 Paper"主线程"语义一一对应；延迟/周期由
 *       {@link PluginSchedulerBridge#submitDelayed} 的真实延迟队列驱动。</li>
 *   <li>异步任务：经 {@link PluginSchedulerBridge} 走 LMili worker，受 owner
 *       准入、配额与句柄追踪约束（插件禁用时由 bridge 联锁取消）。</li>
 * </ul>
 * 二者都因此获得统一的 {@link TaskHandle}：可取消、可追踪、随插件卸载清理。
 *
 * <p><strong>周期任务</strong>采用自重排（本轮执行完才排下一轮），单轮耗时超过
 * 周期也不会叠加并发，与 Folia {@code runAtFixedRate} 的语义一致。
 *
 * <p><strong>异常处理</strong>：单任务异常被吞掉并记录到插件日志，不反向影响调用
 * 线程（与原版一致）；周期任务单轮失败不终止整条链。
 *
 * <p>线程安全：可在任意线程调用（插件线程、region tick 线程、worker 线程）。
 */
public final class BukkitSchedulerBridge {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 每 tick 的毫秒数（20 TPS）。 */
    private static final long TICK_MS = 50L;

    /** 遗留任务的追踪 id -> 取消动作。 */
    private static final ConcurrentHashMap<Integer, CancelAction> CANCEL_ACTIONS = new ConcurrentHashMap<>();

    /**
     * 桥未就绪窗口内的异步任务兜底执行器。
     *
     * <p>Mili start - fix: 统一调度器就绪前（STARTUP 插件的 onEnable）没有 worker
     * 可用。此时把异步任务排进全局 tick 队列是危险的——Server 线程可能正阻塞在启动
     * future 上（{@code enablePlugins}），排队会直接卡住启动；若调用方再对提交结果
     * {@code future.join()} 便是双重死锁。这里改用一个小的共享 daemon 池立即开跑，
     * 既保住异步语义又不依赖 Server 线程。仅在极早期窗口使用，池本身懒创建线程。</p>
     */
    private static final ExecutorService PRE_READY_ASYNC_POOL =
            ManagedExecutors.pool("bukkit-preready-async", 2);

    private BukkitSchedulerBridge() {
    }

    /** 取消动作：幂等，可安全重复调用。 */
    public interface CancelAction {

        void cancel();

        /** 归属插件 —— 用于插件卸载时批量清理，避免追踪表残留。 */
        @NotNull PluginId owner();
    }

    /**
     * 接管一个 {@code CraftScheduler} 任务的调度。
     *
     * <p>由 {@code CraftScheduler.handle} 调用（该方法在 Folia 下原本无条件抛异常）。
     * 任务必须已由 {@code handle} 登记进该调度器的 {@code runners}，以便
     * {@code getPendingTasks}/{@code isQueued}/{@code cancelTask} 继续工作。
     *
     * @param scheduler   发起调度的 {@code CraftScheduler}（runners 视图持有者）
     * @param task        待调度的任务
     * @param delayTicks  首次延迟（tick 数，&lt;=0 表示立即）
     * @param periodTicks 周期间隔（tick 数；&lt;=0 表示一次性任务）——由
     *                    {@code CraftScheduler} 传入，因为该值在 {@code CraftTask}
     *                    中是包私有可见。
     */
    public static void dispatch(@NotNull final org.bukkit.craftbukkit.scheduler.CraftScheduler scheduler,
                                @NotNull final CraftTask task,
                                final long delayTicks,
                                final long periodTicks) {
        final int id = task.getTaskId();
        final PluginId owner = ownerOf(task.getOwner());

        // Mili start - fix: 桥接尚未就绪（极早期启动阶段）时不能静默丢任务。
        // 异步任务走专用兜底池（绝不排到全局 tick 队列：Server 线程可能正阻塞在启动
        // future 上，排队即卡死）；同步任务的唯一正确串行点仍是全局 tick 线程，保持原降级。
        if (!PluginSchedulerBridge.isReady()) {
            final Runnable fallback = () -> {
                CANCEL_ACTIONS.remove(id);
                scheduler.miliUnregisterRunner(id);
                runSafely(task);
            };
            final CancelAction fallbackCancel = new CancelAction() {
                @Override public void cancel() { }
                @Override public @NotNull PluginId owner() { return owner; }
            };
            CANCEL_ACTIONS.put(id, fallbackCancel);

            if (!task.isSync()) {
                LOGGER.warn("[BukkitSchedulerBridge] scheduler not initialised yet, "
                        + "running async task #{} for {} on the pre-ready fallback pool", id, owner.value());
                PRE_READY_ASYNC_POOL.execute(() -> {
                    // Mili start - fix: 预启用兜底池此前完全不过守卫（无计数、无上限），
                    // 是「污染统一任务管理器」的隐蔽入口。现与正常路径同一套准入规则。
                    final SchedulerGuard.Admission admission =
                            SchedulerGuard.getInstance().admit(owner, SchedulerGuard.Source.BUKKIT_BRIDGE);
                    if (!admission.allowed()) {
                        LOGGER.warn("[BukkitSchedulerBridge] pre-ready async task #{} for {} denied: {}",
                                id, owner.value(), admission.reason());
                        return;
                    }
                    // Mili end
                    try {
                        fallback.run();
                    } catch (final Throwable t) {
                        LOGGER.warn("[BukkitSchedulerBridge] pre-ready async task #{} failed: {}", id, t.toString());
                    } finally {
                        // Mili start - fix: 配对释放守卫名额
                        PluginSchedulerBridge.releaseReservation(owner, admission.reservation());
                        // Mili end
                    }
                });
                return;
            }

            LOGGER.warn("[BukkitSchedulerBridge] scheduler not initialised yet, "
                    + "deferring sync task #{} for {} to the global tick thread", id, owner.value());
            if (RegionizedServer.isGlobalTickThread()) {
                fallback.run();
            } else {
                enqueueGlobal(fallback);
            }
            return;
        }
        // Mili end

        if (task.isSync()) {
            scheduleSync(scheduler, task, id, owner, Math.max(0L, delayTicks), periodTicks);
        } else {
            scheduleAsync(scheduler, task, id, owner, Math.max(0L, delayTicks), periodTicks);
        }
    }

    // ---- 同步任务：执行点 = 全局 tick 线程 -----------------------------------

    private static void scheduleSync(@NotNull final org.bukkit.craftbukkit.scheduler.CraftScheduler scheduler,
                                     @NotNull final CraftTask task,
                                     final int id,
                                     @NotNull final PluginId owner,
                                     final long delayTicks,
                                     final long periodTicks) {
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicReference<TaskHandle> next = new AtomicReference<>();
        final Runnable[] bodyRef = new Runnable[1];
        final long periodMs = Math.max(1L, periodTicks) * TICK_MS;

        final Runnable body = () -> {
            if (cancelled.get() || task.isCancelled()) {
                return;
            }
            runSafely(task);
            if (cancelled.get() || task.isCancelled() || periodTicks <= 0L) {
                CANCEL_ACTIONS.remove(id);
                // Mili: 任务终结，注销 runners 视图，避免只增不减的累积
                scheduler.miliUnregisterRunner(id);
                return;
            }
            // 周期任务：本轮结束后才排下一轮（自重排，天然串行）
            scheduleSyncNext(scheduler, owner, periodMs, id, bodyRef[0], next, cancelled);
        };
        bodyRef[0] = body;
        registerCancel(id, owner, cancelled, next);

        if (delayTicks <= 0L && RegionizedServer.isGlobalTickThread()) {
            // 已在全局 tick 线程上：内联执行，避免多余的一次入队/跳转。
            // 若此处等待自己排期的任务完成会直接死锁（同 Paper 主线程自调度语义）。
            body.run();
            return;
        }
        scheduleSyncNext(scheduler, owner, Math.max(0L, delayTicks) * TICK_MS, id, body, next, cancelled);
    }

    private static void scheduleSyncNext(@NotNull final org.bukkit.craftbukkit.scheduler.CraftScheduler scheduler,
                                         @NotNull final PluginId owner,
                                         final long delayMs,
                                         final int id,
                                         @NotNull final Runnable body,
                                         @NotNull final AtomicReference<TaskHandle> next,
                                         @NotNull final AtomicBoolean cancelled) {
        try {
            final TaskHandle handle = PluginSchedulerBridge.submitDelayedViaBridge(
                    owner,
                    fun.bm.mili.lmili.thread.scheduler.api.RegionTask.builder(-1L)
                            .name("lmili-bukkit-sync-" + id)
                            .task((Runnable) () -> {
                                if (!cancelled.get()) {
                                    enqueueGlobal(body);
                                }
                            })
                            .build(),
                    delayMs,
                    TimeUnit.MILLISECONDS);
            next.set(handle);
        } catch (final Throwable t) {
            // 准入被拒（插件禁用/配额）或调度器未初始化 —— 终止这条链，不无限重试
            CANCEL_ACTIONS.remove(id);
            scheduler.miliUnregisterRunner(id);
            LOGGER.warn("[BukkitSchedulerBridge] sync task #{} for {} could not be scheduled: {}",
                    id, owner.value(), t.toString());
        }
    }

    /**
     * 把任务投到全局 tick 线程执行。所有 region 之外的全局串行工作都在这里发生。
     */
    private static void enqueueGlobal(@NotNull final Runnable run) {
        final RegionizedServer server = RegionizedServer.getInstance();
        if (server == null) {
            LOGGER.warn("[BukkitSchedulerBridge] RegionizedServer unavailable, dropping global-tick task");
            return;
        }
        server.addTask(run);
    }

    // ---- 异步任务：执行点 = LMili worker ------------------------------------

    private static void scheduleAsync(@NotNull final org.bukkit.craftbukkit.scheduler.CraftScheduler scheduler,
                                      @NotNull final CraftTask task,
                                      final int id,
                                      @NotNull final PluginId owner,
                                      final long delayTicks,
                                      final long periodTicks) {
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicReference<TaskHandle> next = new AtomicReference<>();
        final Runnable[] bodyRef = new Runnable[1];
        final long periodMs = Math.max(1L, periodTicks) * TICK_MS;

        final Runnable body = () -> {
            if (cancelled.get() || task.isCancelled()) {
                return;
            }
            runSafely(task);
            if (cancelled.get() || task.isCancelled() || periodTicks <= 0L) {
                CANCEL_ACTIONS.remove(id);
                scheduler.miliUnregisterRunner(id);
                return;
            }
            scheduleAsyncNext(scheduler, owner, periodMs, id, bodyRef[0], next, cancelled);
        };
        bodyRef[0] = body;
        registerCancel(id, owner, cancelled, next);

        submitAsync(scheduler, owner, Math.max(0L, delayTicks) * TICK_MS, id, body, next, cancelled);
    }

    private static void scheduleAsyncNext(@NotNull final org.bukkit.craftbukkit.scheduler.CraftScheduler scheduler,
                                          @NotNull final PluginId owner,
                                          final long delayMs,
                                          final int id,
                                          @NotNull final Runnable body,
                                          @NotNull final AtomicReference<TaskHandle> next,
                                          @NotNull final AtomicBoolean cancelled) {
        submitAsync(scheduler, owner, delayMs, id, body, next, cancelled);
    }

    private static void submitAsync(@NotNull final org.bukkit.craftbukkit.scheduler.CraftScheduler scheduler,
                                    @NotNull final PluginId owner,
                                    final long delayMs,
                                    final int id,
                                    @NotNull final Runnable body,
                                    @NotNull final AtomicReference<TaskHandle> next,
                                    @NotNull final AtomicBoolean cancelled) {
        try {
            final TaskHandle handle = PluginSchedulerBridge.submitDelayedViaBridge(
                    owner,
                    fun.bm.mili.lmili.thread.scheduler.api.RegionTask.builder(-1L)
                            .name("lmili-bukkit-async-" + id)
                            .task((Runnable) () -> {
                                if (!cancelled.get()) {
                                    body.run();
                                }
                            })
                            .build(),
                    delayMs,
                    TimeUnit.MILLISECONDS);
            next.set(handle);
        } catch (final Throwable t) {
            CANCEL_ACTIONS.remove(id);
            scheduler.miliUnregisterRunner(id);
            LOGGER.warn("[BukkitSchedulerBridge] async task #{} for {} could not be scheduled: {}",
                    id, owner.value(), t.toString());
        }
    }

    // ---- 公共操作 ---------------------------------------------------------

    /**
     * 取消一个遗留调度器任务（按 taskId）。幂等；对未知 id 无副作用。
     *
     * <p>由 {@code CraftScheduler.cancelTask(int)} /
     * {@code CraftAsyncScheduler.removeTask(int)} 调用，使插件
     * {@code BukkitTask.cancel()} 与 {@code cancelTasks(plugin)} 真正生效——否则
     * 仅会把 {@code CraftTask} 标记为 CANCEL，底层 LMili 句柄仍会继续触发。
     *
     * @param taskId 任务 id
     */
    public static void cancel(final int taskId) {
        if (taskId <= 0) {
            return;
        }
        final CancelAction action = CANCEL_ACTIONS.remove(taskId);
        if (action != null) {
            action.cancel();
        }
    }

    /**
     * @return 仍在追踪中的遗留任务数量（诊断用）
     */
    public static int trackedCount() {
        return CANCEL_ACTIONS.size();
    }

    /**
     * 插件卸载时清理其遗留调度器任务的追踪记录。
     *
     * <p>不调用本方法时，被取消的任务条目会一直留在 {@link #CANCEL_ACTIONS} 中直到
     * 它真正被触发/重排为止；插件热重载、频繁装卸的场景下会持续累积。取消动作同时会
     * 作用于底层 LMili 句柄，保证任务不会在插件已卸载后继续执行。</p>
     *
     * <p>由 {@code PluginSchedulerBridge.unloadPlugin} 调用；条目数通常很小，线性扫描足够。</p>
     *
     * @param owner 被卸载的插件身份
     * @return 实际清理（并取消）的任务条数
     */
    public static int onPluginUnloaded(@NotNull final PluginId owner) {
        int cleaned = 0;
        for (final java.util.Iterator<java.util.Map.Entry<Integer, CancelAction>> it =
             CANCEL_ACTIONS.entrySet().iterator(); it.hasNext(); ) {
            final java.util.Map.Entry<Integer, CancelAction> entry = it.next();
            if (!owner.equals(entry.getValue().owner())) {
                continue;
            }
            entry.getValue().cancel();
            it.remove();
            cleaned++;
        }
        return cleaned;
    }

    // ---- 内部工具 ---------------------------------------------------------

    private static void registerCancel(final int id,
                                       @NotNull final PluginId owner,
                                       @NotNull final AtomicBoolean cancelled,
                                       @NotNull final AtomicReference<TaskHandle> next) {
        final CancelAction action = new CancelAction() {
            @Override public void cancel() {
                cancelled.set(true);
                final TaskHandle handle = next.get();
                if (handle != null) {
                    handle.cancel();
                }
            }
            @Override public @NotNull PluginId owner() { return owner; }
        };
        CANCEL_ACTIONS.put(id, action);
    }

    private static void runSafely(@NotNull final CraftTask task) {
        try {
            task.run();
        } catch (final Throwable throwable) {
            final Plugin plugin = task.getOwner();
            final String logMessage = String.format(
                    "Task #%s for %s generated an exception",
                    task.getTaskId(),
                    plugin == null ? "unknown" : plugin.getDescription().getFullName());
            if (plugin != null) {
                plugin.getLogger().warning(logMessage);
                plugin.getLogger().throwing("BukkitSchedulerBridge", "runSafely", throwable);
            } else {
                LOGGER.warn(logMessage, throwable);
            }
        }
    }

    @NotNull
    private static PluginId ownerOf(final Plugin plugin) {
        if (plugin != null) {
            final PluginId direct = LMili.getPluginIdentityManager()
                    .findByBukkitName(plugin.getName())
                    .map(identity -> identity.id())
                    .orElse(null);
            if (direct != null) {
                return direct;
            }
            // Mili start - fix: bukkit 名字索引落空（身份未注册 / bukkitName 缺失）时，
            // 依次尝试栈扫描与插件名归一化，避免插件任务被洗成 system 而记入 anonymous。
            final PluginId fromStack = resolveOwnerFromStack();
            if (fromStack != null) {
                return fromStack;
            }
            final PluginId normalized = PluginId.tryNormalize(plugin.getName());
            if (normalized != null) {
                return normalized;
            }
            // Mili start - fix: bukkit 插件名多为单段（PluginId.parse 要求 publisher.plugin），
            // 归一化失败时补 bukkit 命名空间，让外部桥接任务仍有具体属主，不再记 anonymous。
            final PluginId bridged = PluginId.tryNormalize("bukkit." + plugin.getName());
            if (bridged != null) {
                return bridged;
            }
            // Mili end
        }
        // Mili start - fix: 无插件对象的提交同样先做栈扫描；识别不到才回落 lmili.system。
        final PluginId fromStack = resolveOwnerFromStack();
        return fromStack != null ? fromStack : LMili.SYSTEM_OWNER_ID;
        // Mili end
    }

    /**
     * 从当前线程调用栈识别提交方插件并映射为已注册身份；识别不到返回 {@code null}。
     */
    @Nullable
    private static PluginId resolveOwnerFromStack() {
        try {
            final String pluginName = resolveCallingPluginName();
            if (pluginName == null || pluginName.equals("unknown")) {
                return null;
            }
            final PluginIdentityManager mgr = LMili.getPluginIdentityManager();
            final PluginId registered = mgr.findByBukkitName(pluginName)
                    .map(identity -> identity.id())
                    .orElse(null);
            if (registered != null) {
                return registered;
            }
            return PluginId.tryNormalize(pluginName);
        } catch (final Throwable t) {
            return null;
        }
    }

    /**
     * 栈扫描：返回第一个匹配已安装插件主类包名前缀的 Bukkit 插件名。
     */
    @Nullable
    private static String resolveCallingPluginName() {
        final StackTraceElement[] stack = Thread.currentThread().getStackTrace();
        for (int i = 3; i < Math.min(stack.length, 15); i++) {
            final String className = stack[i].getClassName();
            if (className.startsWith("fun.bm.mili.") || className.startsWith("org.bukkit.")) {
                continue;
            }
            for (final Plugin plugin : Bukkit.getPluginManager().getPlugins()) {
                if (className.startsWith(plugin.getClass().getPackage().getName())) {
                    return plugin.getName();
                }
            }
        }
        return null;
    }
}
