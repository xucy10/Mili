package fun.bm.mili.api;

import fun.bm.mili.lmili.api.identity.PluginId;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 安全线程 —— 插件创建线程的唯一合法方式。
 *
 * <p><b>设计目的</b>：
 * 插件不应自行创建 {@link Thread} 实例。如果确实需要（例如与遗留库集成），
 * 必须通过此类创建，它会：
 * <ul>
 *   <li>自动检查调用方插件的线程创建权限</li>
 *   <li>将线程注册到 LMili 监控系统中</li>
 *   <li>在插件被禁用时自动中断线程</li>
 * </ul>
 *
 * <p><b>推荐做法</b>：大多数情况下，插件应使用
 * {@link UnifiedSchedulerAPI#forCurrentPlugin()} 提交异步任务，
 * 而不是创建线程。
 *
 * <h3>使用示例</h3>
 * <pre>{@code
 * // 不推荐：插件自行创建线程
 * new Thread(() -> { ... }).start(); // 将被阻止！
 *
 * // 推荐：使用调度 API
 * UnifiedSchedulerAPI.forCurrentPlugin().runAsync(() -> { ... });
 *
 * // 如果必须创建线程（遗留库集成）——显式指定属主最稳：
 * SafeThread.create(myPlugin, () -> { ... }, "legacy-integration").start();
 *
 * // 已能拿到 lmili.json id 时：
 * SafeThread.create(myPluginId, () -> { ... }, "legacy-integration").start();
 * }</pre>
 *
 * <p>Mili start - fix: 启动早期（{@code onEnable} 阶段）身份尚未注册，栈扫描识别不到
 * 属主。旧实现在此路径上会因 {@code SchedulerSecurityManager.allowThreadCreation}
 * 的 {@code requireNonNull(pluginId)} 抛 {@code NullPointerException: pluginId}，
 * 把调用方的 IO 路径一起带崩。现在：
 * <ul>
 *   <li>属主识别失败时回落到 {@code lmili.system}，绝不抛异常；</li>
 *   <li>提供 {@link #create(Plugin, Runnable, String)} 显式属主入口，绕过栈扫描；</li>
 *   <li>创建的线程为 daemon、带未捕获异常日志，并真正登记进
 *       {@link PluginThreadMonitor}（此前 {@code getMonitor()} 恒返回 null）。</li>
 * </ul>
 *
 * @since 2.0.0
 */
public final class SafeThread {

    private static final Logger LOG = Logger.getLogger("LMili.SafeThread");

    private SafeThread() {}

    /**
     * 创建一个安全线程（需指定插件 ID）。
     *
     * <p>线程会被注册到 LMili 监控系统中，插件被禁用时会自动中断。
     *
     * @param owner   请求创建线程的插件 ID
     * @param target  线程执行的任务
     * @param purpose 线程用途说明（用于审计）
     * @return 配置好的 Thread 实例（未启动）
     * @throws SecurityException 如果插件无权创建线程
     */
    @NotNull
    public static Thread create(@NotNull final PluginId owner,
                                @NotNull final Runnable target,
                                @NotNull final String purpose) {
        // 检查权限（审计模式下放行；强制模式下非框架/非系统属主会被拒）
        if (!UnifiedSchedulerAPI.canCreateThread()) {
            throw new SecurityException(
                "Plugin " + owner.value() + " is not allowed to create threads. "
                + "Use UnifiedSchedulerAPI.forPlugin(pluginId).runAsync() instead.");
        }

        final Thread thread = new Thread(
                monitored(owner, target, purpose),
                "PluginThread-" + owner.value() + "-" + purpose);
        // daemon：插件线程不应阻止 JVM 关闭
        thread.setDaemon(true);

        // 注册到监控器（此前 getMonitor() 恒为 null，线程从未被登记）
        final PluginThreadMonitor monitor = getMonitor();
        if (monitor != null) {
            monitor.registerAllowedThread(thread.threadId(), purpose);
        }

        return thread;
    }

    /**
     * 创建一个安全线程（自动识别当前插件）。
     *
     * <p>识别优先级：线程本地属主 → 栈扫描 → {@code lmili.system}。
     * 启动期识别不到属主时<b>不会</b>抛异常，而是按系统属主创建并记录告警。
     *
     * @param target  线程执行的任务
     * @param purpose 线程用途说明
     * @return 配置好的 Thread 实例
     * @throws SecurityException 如果无权创建
     */
    @NotNull
    public static Thread create(@NotNull final Runnable target, @NotNull final String purpose) {
        return create(resolveOwner(), target, purpose);
    }

    /**
     * 创建一个安全线程（显式指定 Bukkit 插件）。
     *
     * <p>这是启动早期最稳的入口：直接按 {@code plugin.getName()} 查身份，
     * 不依赖栈扫描；身份尚未注册时安全回落到自动识别结果。
     *
     * @param plugin  请求创建线程的插件
     * @param target  线程执行的任务
     * @param purpose 线程用途说明
     * @return 配置好的 Thread 实例（未启动）
     * @throws SecurityException 如果无权创建
     */
    @NotNull
    public static Thread create(@NotNull final Plugin plugin,
                                @NotNull final Runnable target,
                                @NotNull final String purpose) {
        return create(resolveOwner(plugin), target, purpose);
    }

    /**
     * 创建并启动一个安全线程。
     *
     * @param owner   请求创建线程的插件 ID
     * @param target  线程执行的任务
     * @param purpose 线程用途说明
     * @return 已启动的 Thread 实例
     * @throws SecurityException 如果无权创建
     */
    @NotNull
    public static Thread start(@NotNull final PluginId owner,
                               @NotNull final Runnable target,
                               @NotNull final String purpose) {
        final Thread thread = create(owner, target, purpose);
        thread.start();
        return thread;
    }

    /**
     * 创建一个安全线程组。
     *
     * @param owner   请求创建线程组的插件 ID
     * @param name    线程组名称
     * @return 线程组实例
     * @throws SecurityException 如果插件无权创建
     */
    @NotNull
    public static ThreadGroup createThreadGroup(@NotNull final PluginId owner, @NotNull final String name) {
        if (!UnifiedSchedulerAPI.canCreateThread()) {
            throw new SecurityException(
                "Plugin " + owner.value() + " is not allowed to create thread groups. "
                + "Use UnifiedSchedulerAPI for task scheduling instead.");
        }
        return new ThreadGroup("PluginGroup-" + owner.value() + "-" + name);
    }

    /**
     * 检查当前线程是否是安全创建的。
     *
     * @return true 如果当前线程是通过 SafeThread 创建的
     */
    public static boolean isSafeThread() {
        final PluginThreadMonitor monitor = getMonitor();
        if (monitor == null) return false;
        return monitor.isRegisteredAllowedThread();
    }

    // ---- 内部 ------------------------------------------------------------

    /** 包装任务体：捕获未捕获异常并在结束时注销监控条目。 */
    @NotNull
    private static Runnable monitored(@NotNull final PluginId owner,
                                      @NotNull final Runnable target,
                                      @NotNull final String purpose) {
        return () -> {
            try {
                target.run();
            } catch (final Throwable t) {
                // 单线程异常不得静默消失：记录到 LMili 日志便于排障
                LOG.log(Level.WARNING, "Uncaught exception in SafeThread ["
                        + owner.value() + "] " + purpose, t);
            } finally {
                final PluginThreadMonitor monitor = getMonitor();
                if (monitor != null) {
                    monitor.unregisterThread(Thread.currentThread().threadId());
                }
            }
        };
    }

    /**
     * 解析当前调用线程的属主。
     *
     * <p>任何一步失败都回落到 {@link fun.bm.mili.lmili.api.LMili#SYSTEM_OWNER_ID}，
     * 不向调用方抛异常（启动期身份缺失是常态，不是错误）。</p>
     */
    @NotNull
    private static PluginId resolveOwner() {
        try {
            final PluginId bound = fun.bm.mili.lmili.api.LMili.currentOwner();
            if (bound != null) return bound;
        } catch (final Throwable ignored) {
            // LMili 未初始化
        }
        try {
            final PluginId detected = UnifiedSchedulerAPI.detectCurrentPlugin();
            if (detected != null && !detected.equals(fun.bm.mili.lmili.api.LMili.SYSTEM_OWNER_ID)) {
                return detected;
            }
        } catch (final Throwable ignored) {
            // Bukkit 不可用（单元测试 / 极早期启动）
        }
        return fun.bm.mili.lmili.api.LMili.SYSTEM_OWNER_ID;
    }

    /** 按 Bukkit 插件名解析属主；查不到时走 {@link #resolveOwner()}。 */
    @NotNull
    private static PluginId resolveOwner(@NotNull final Plugin plugin) {
        try {
            return fun.bm.mili.lmili.api.LMili.getPluginIdentityManager()
                    .findByBukkitName(plugin.getName())
                    .map(identity -> identity.id())
                    .orElseGet(SafeThread::resolveOwner);
        } catch (final Throwable t) {
            LOG.log(Level.WARNING, "SafeThread owner lookup failed for "
                    + plugin.getName() + ", falling back to auto-detect", t);
            return resolveOwner();
        }
    }

    @Nullable
    private static PluginThreadMonitor getMonitor() {
        // UnifiedSchedulerAPI 持有运行期注入的监控器（Coordinator 装配）
        return UnifiedSchedulerAPI.threadMonitor();
    }
}
