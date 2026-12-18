package fun.bm.mili.lmili.runtime.exec;

import com.mojang.logging.LogUtils;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 受管内部执行器注册表 —— 让「绕过统一调度器」的自建线程有一个统一入口。
 *
 * <p>Mili start - fix: 服务端中间层曾存在大量各自 {@code Executors.newXxx} 的组件
 * （区域任务 ID 清理、区块桥、内存优化、保活、Nexus 计算……）。它们的问题不是「自建线程」
 * 本身，而是<b>生命周期不互通</b>：关闭路径散落在各处（{@code MiliOptimizations.shutdown}
 * 只覆盖一部分），线程名/优先级各自为政，诊断时也无法一次看全。</p>
 *
 * <p>本注册表提供：</p>
 * <ul>
 *   <li>统一命名（{@code LMili-Managed-<name>}）与 daemon 语义；</li>
 *   <li>统一注册/查询/快照（可接入诊断命令）；</li>
 *   <li>{@link #shutdownAll()} 兜底收尾，由中间层装配枢纽在关闭路径调用。</li>
 * </ul>
 *
 * <p><b>边界</b>：本注册表只管「周期性/后台维护」类 executor。插件任务仍必须走
 * {@code Mili.scheduler()}（见 {@code SchedulerGuard}）；这里不接管插件提交路径。</p>
 */
public final class ManagedExecutors {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** name → executor。同一 name 重复注册会被拒绝（保留先到者），避免静默替换。 */
    private static final ConcurrentHashMap<String, ExecutorService> REGISTRY =
            new ConcurrentHashMap<>();

    /** 每个名字分配的线程序号，保证同名多线程时线程名唯一。 */
    private static final ConcurrentHashMap<String, AtomicLong> THREAD_IDS =
            new ConcurrentHashMap<>();

    /**
     * 裸线程登记表（Mili start - fix）：部分组件（如跨 region 事件分发）是单条后台线程而非
     * executor，同样需要统一命名与关停兼底。与 {@link #REGISTRY} 分开存，因为关停语义不同。
     */
    private static final ConcurrentHashMap<String, Thread> THREADS = new ConcurrentHashMap<>();

    private ManagedExecutors() {}

    /**
     * 创建并注册一个 scheduled executor。
     *
     * @param name     组件名（用于线程命名与诊断）
     * @param nThreads 线程数（&lt;1 视为 1）
     * @return 已注册的 executor
     * @throws IllegalStateException 该 name 已被占用
     */
    @NotNull
    public static ScheduledExecutorService schedule(@NotNull final String name,
                                                    final int nThreads) {
        final int n = Math.max(1, nThreads);
        final ScheduledExecutorService executor = Executors.newScheduledThreadPool(n,
                threadFactory(name));
        register(name, executor);
        return executor;
    }

    /** 创建并注册一个单线程 executor（非 scheduled）。 */
    @NotNull
    public static ExecutorService single(@NotNull final String name) {
        final ExecutorService executor = Executors.newSingleThreadExecutor(threadFactory(name));
        register(name, executor);
        return executor;
    }

    /** 创建并注册一个固定大小普通线程池。 */
    @NotNull
    public static ExecutorService pool(@NotNull final String name, final int nThreads) {
        final int n = Math.max(1, nThreads);
        final ExecutorService executor = Executors.newFixedThreadPool(n, threadFactory(name));
        register(name, executor);
        return executor;
    }

    /**
     * 注册一个已有的 executor。
     *
     * @throws IllegalStateException 该 name 已被其它 executor 占用
     */
    public static void register(@NotNull final String name,
                                @NotNull final ExecutorService executor) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(executor, "executor");
        final ExecutorService existing = REGISTRY.putIfAbsent(name, executor);
        if (existing != null && existing != executor) {
            throw new IllegalStateException(
                    "[ManagedExecutors] name '" + name + "' already registered by another executor");
        }
        LOGGER.debug("[ManagedExecutors] registered '{}' ({} threads)",
                name, (executor instanceof ScheduledExecutorService) ? "scheduled" : "plain");
    }

    /** @return 指定名字的执行器，未注册返回 {@code null}。 */
    public static ExecutorService get(@NotNull final String name) {
        return REGISTRY.get(name);
    }

    /**
     * 注销但<b>不关闭</b>指定执行器（调用方自行负责关闭语义时用）。
     */
    public static void unregister(@NotNull final String name) {
        REGISTRY.remove(name);
    }

    /**
     * 统一收尾：关闭所有受管执行器（幂等）。
     *
     * <p>依次 {@code shutdown()} + 有界等待 + {@code shutdownNow()} 兜底；单个失败不影响其它。
     * 供中间层装配枢纽在关闭路径调用，使遗漏自建线程的组件也不会残留。</p>
     */
    public static void shutdownAll() {
        for (final Map.Entry<String, ExecutorService> e : REGISTRY.entrySet()) {
            final ExecutorService exec = e.getValue();
            try {
                exec.shutdown();
                if (!exec.awaitTermination(3, TimeUnit.SECONDS)) {
                    exec.shutdownNow();
                }
            } catch (final InterruptedException ie) {
                Thread.currentThread().interrupt();
                exec.shutdownNow();
            } catch (final Throwable t) {
                LOGGER.warn("[ManagedExecutors] shutdown of '{}' failed: {}", e.getKey(), t.toString());
            }
        }
        REGISTRY.clear();
        THREAD_IDS.clear();
        LOGGER.info("[ManagedExecutors] all managed executors shut down");

        // 裸线程兜底：interrupt + 有界 join（executor 路径之外的后台线程）。
        for (final Map.Entry<String, Thread> e : THREADS.entrySet()) {
            final Thread t = e.getValue();
            try {
                if (t.isAlive()) {
                    t.interrupt();
                    t.join(1_000L);
                }
            } catch (final InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (final Throwable ex) {
                LOGGER.warn("[ManagedExecutors] thread '{}' shutdown failed: {}", e.getKey(), ex.toString());
            }
        }
        THREADS.clear();
    }

    /** 当前受管执行器快照（诊断用）。 */
    @NotNull
    public static Map<String, Boolean> snapshot() {
        final Map<String, Boolean> out = new ConcurrentHashMap<>();
        REGISTRY.forEach((name, exec) -> out.put(name, exec.isShutdown()));
        return out;
    }

    /** 受管执行器数量。 */
    public static int size() {
        return REGISTRY.size();
    }

    @NotNull
    private static ThreadFactory threadFactory(@NotNull final String name) {
        return runnable -> {
            final long id = THREAD_IDS
                    .computeIfAbsent(name, k -> new AtomicLong())
                    .getAndIncrement();
            final Thread thread = new Thread(runnable, "LMili-Managed-" + name + "-" + id);
            thread.setDaemon(true);
            return thread;
        };
    }

    /** 仅测试使用：清空注册表（不关闭）。 */
    public static void resetForTests() {
        REGISTRY.clear();
        THREAD_IDS.clear();
        THREADS.clear();
    }

    // ---- 裸线程（无 executor 语义的后台线程） ----

    /**
     * 创建一个纳入受管体系的 daemon 线程（<b>不自动启动</b>，调用方自行 start）。
     *
     * <p>用于那些确实是「一条循环线程」而非 executor 的后台（如跨 region 事件分发）。</p>
     */
    @NotNull
    public static Thread daemonThread(@NotNull final String name,
                                      @NotNull final Runnable task) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(task, "task");
        final Thread thread = new Thread(task, "LMili-Managed-" + name);
        thread.setDaemon(true);
        registerThread(name, thread);
        return thread;
    }

    /** 登记已有线程（同名不同实例拒绝，避免静默替换）。 */
    public static void registerThread(@NotNull final String name, @NotNull final Thread thread) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(thread, "thread");
        final Thread prev = THREADS.putIfAbsent(name, thread);
        if (prev != null && prev != thread) {
            throw new IllegalStateException(
                    "[ManagedExecutors] thread name '" + name + "' already registered");
        }
    }

    /** 注销线程（组件自行停止后调用；允许重启）。 */
    public static void unregisterThread(@NotNull final String name) {
        THREADS.remove(name);
    }
}
