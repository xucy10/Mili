package fun.bm.mili.lmili.observability.threading;

import com.mojang.logging.LogUtils;
import fun.bm.mili.lmili.api.LMili;
import fun.bm.mili.lmili.api.identity.PluginId;
import fun.bm.mili.lmili.api.threading.PluginCancellable;
import fun.bm.mili.lmili.api.threading.PluginExecutor;
import fun.bm.mili.lmili.api.threading.PluginRegionScheduler;
import fun.bm.mili.lmili.api.threading.PluginRegionTask;
import fun.bm.mili.lmili.api.threading.PluginScheduler;
import fun.bm.mili.lmili.api.threading.PluginThreadSpec;
import fun.bm.mili.lmili.api.threading.StructuredConcurrency;
import fun.bm.mili.lmili.api.threading.Threading;
import fun.bm.mili.lmili.api.threading.ThreadingBackend;
import fun.bm.mili.lmili.api.threading.LmiliRunnable;
import fun.bm.mili.lmili.thread.scheduler.MiliSchedulerHolder;
import fun.bm.mili.lmili.thread.scheduler.PluginSchedulerBridge;
import fun.bm.mili.lmili.thread.scheduler.api.MiliScheduler;
import fun.bm.mili.lmili.thread.scheduler.api.RegionTask;
import fun.bm.mili.lmili.thread.scheduler.api.TaskHandle;
import fun.bm.mili.lmili.thread.scheduler.execute.VirtualThreadPool;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Threading backend server-side impl.
 *
 * <p>Reuses existing VirtualThreadPool + MiliSchedulerHolder + PluginSchedulerBridge
 * (§18.1 reuse-first principle).
 */
public final class LmiliThreadingBackend implements ThreadingBackend {

    private static final Logger LOGGER = LogUtils.getLogger();

    private final Map<String, PluginExecutorImpl> executorsByKey = new ConcurrentHashMap<>();
    private final Map<String, PluginSchedulerImpl> schedulersByKey = new ConcurrentHashMap<>();

    private static final VirtualThreadPool REGION_DELAY_POOL = new VirtualThreadPool("PluginRegionScheduler-Delay");

    public LmiliThreadingBackend() {
        Threading.installBackend(this);
        LOGGER.info("[Threading] backend installed (reuses VirtualThreadPool + MiliSchedulerHolder)");
    }

    @Override
    public @NotNull PluginExecutor executor(@NotNull PluginThreadSpec spec) {
        String key = keyOf(spec);
        return executorsByKey.computeIfAbsent(key, k -> createExecutor(spec));
    }

    @Override
    public @NotNull PluginScheduler scheduler(@NotNull PluginThreadSpec spec) {
        String key = keyOf(spec);
        return schedulersByKey.computeIfAbsent(key, k -> createScheduler(spec));
    }

    @Override
    public @NotNull StructuredConcurrency scope() {
        try {
            return new JdkStructuredScope();
        } catch (Throwable t) {
            return new LatchedStructuredScope();
        }
    }

    @Override
    public @Nullable Object miliScheduler() {
        return MiliSchedulerHolder.get();
    }

    // Mili start - fix: ServerPluginRegionScheduler 为无状态实现（owner 每次从
    // LMili.currentOwner() 动态解析、shutdown() 为空），此前每次调用都 new 一个
    // 新实例。改为共享单例，避免 plugin 高频调用时产生无意义对象分配；
    // 对 plugin 持有的旧引用无任何影响（cancel/submit 语义与实例无关）。
    private static final PluginRegionScheduler REGION_SCHEDULER = new ServerPluginRegionScheduler();

    @Override
    public @NotNull PluginRegionScheduler regionScheduler() {
        return REGION_SCHEDULER;
    }
    // Mili end

    @Override
    public @NotNull String version() {
        return "lmili-1.0";
    }

    @Override
    public @Nullable Object snapshotMetrics() {
        return LMili.schedulerMetrics();
    }

    @Override
    public @Nullable Object longTailEvents() {
        return LMili.longTailEvents();
    }

    @Override
    public void shutdown() {
        LOGGER.info("[Threading] shutting down (executors={}, schedulers={})",
                executorsByKey.size(), schedulersByKey.size());
        for (PluginExecutorImpl e : executorsByKey.values()) {
            try { e.shutdown(); } catch (Throwable ignored) {}
        }
        for (PluginSchedulerImpl s : schedulersByKey.values()) {
            try { s.shutdown(); } catch (Throwable ignored) {}
        }
        executorsByKey.clear();
        schedulersByKey.clear();
        try { REGION_DELAY_POOL.shutdown(); } catch (Throwable ignored) {}
    }

    /**
     * Mili start - fix: 逐插件释放线程资源。
     *
     * <p>此前 {@code executorsByKey} / {@code schedulersByKey} 只增不减，只有全局
     * {@link #shutdown()} 才清空；插件每次加载若使用不同的 {@code namePrefix}
     * 就会留下一个永不关闭的虚拟线程池，反复 reload 会持续累积线程资源。
     * 现在插件禁用时由身份系统调用本方法，按 {@link #keyOf} 同样的规则移除并关闭该插件的全部池。</p>
     */
    @Override
    public void evictPluginResources(final @Nullable Object pluginId) {
        if (pluginId == null) return;
        final String prefix = String.valueOf(pluginId) + "::";

        int releasedExecutors = 0;
        for (final Iterator<Map.Entry<String, PluginExecutorImpl>> it =
                 executorsByKey.entrySet().iterator(); it.hasNext(); ) {
            final Map.Entry<String, PluginExecutorImpl> entry = it.next();
            if (!entry.getKey().startsWith(prefix)) continue;
            try { entry.getValue().shutdown(); } catch (Throwable ignored) {}
            it.remove();
            releasedExecutors++;
        }

        int releasedSchedulers = 0;
        for (final Iterator<Map.Entry<String, PluginSchedulerImpl>> it =
                 schedulersByKey.entrySet().iterator(); it.hasNext(); ) {
            final Map.Entry<String, PluginSchedulerImpl> entry = it.next();
            if (!entry.getKey().startsWith(prefix)) continue;
            try { entry.getValue().shutdown(); } catch (Throwable ignored) {}
            it.remove();
            releasedSchedulers++;
        }

        LOGGER.info("[Threading] evicted resources for plugin {} (executors={}, schedulers={})",
                prefix, releasedExecutors, releasedSchedulers);
    }
    // Mili end

    private PluginExecutorImpl createExecutor(PluginThreadSpec spec) {
        VirtualThreadPool pool = new VirtualThreadPool(spec.namePrefix());
        return new PluginExecutorImpl(spec, pool);
    }

    private PluginSchedulerImpl createScheduler(PluginThreadSpec spec) {
        VirtualThreadPool pool = new VirtualThreadPool(spec.namePrefix() + "-Scheduled");
        return new PluginSchedulerImpl(spec, pool);
    }

    private static String keyOf(PluginThreadSpec spec) {
        Object pid = spec.pluginId();
        return (pid == null ? "global" : String.valueOf(pid)) + "::" + spec.namePrefix();
    }

    public static final class PluginExecutorImpl implements PluginExecutor {
        private final PluginThreadSpec spec;
        private final VirtualThreadPool pool;
        private final AtomicInteger active = new AtomicInteger(0);

        PluginExecutorImpl(PluginThreadSpec spec, VirtualThreadPool pool) {
            this.spec = spec;
            this.pool = pool;
        }

        @Override
        public @NotNull Future<?> submit(@NotNull Runnable task) {
            active.incrementAndGet();
            return pool.submit(wrap(task));
        }

        @Override
        public @NotNull <T> Future<T> submit(@NotNull Callable<T> task) {
            active.incrementAndGet();
            return pool.submit(wrapCallable(task));
        }

        @Override
        public @NotNull List<Future<?>> submitAll(@NotNull Collection<? extends Runnable> tasks) {
            return tasks.stream().map(this::submit).toList();
        }

        @Override
        public void shutdown() { pool.shutdown(); }

        @Override
        public boolean isShutdown() { return pool.isShutdown(); }

        @Override
        public boolean awaitTermination(long timeout, @NotNull TimeUnit unit) throws InterruptedException {
            long end = System.nanoTime() + unit.toNanos(timeout);
            while (active.get() > 0 && System.nanoTime() < end) {
                Thread.sleep(1);
            }
            return active.get() == 0;
        }

        @Override
        public int activeThreadCount() { return active.get(); }

        @Override
        public boolean isVirtual() { return spec.virtualThreads(); }

        private Runnable wrap(Runnable task) {
            final Runnable stamped;
            if (task instanceof LmiliRunnable) {
                stamped = task;
            } else if (spec.pluginId() != null) {
                PluginId owner = (PluginId) spec.pluginId();
                stamped = LmiliRunnable.wrap(owner, task);
            } else {
                stamped = task;
            }
            return () -> {
                BukkitSchedulerHook.enterLmiliPath();
                try { stamped.run(); }
                catch (Throwable t) { handleUncaught(t); }
                finally {
                    BukkitSchedulerHook.exitLmiliPath();
                    active.decrementAndGet();
                }
            };
        }

        private <T> Callable<T> wrapCallable(Callable<T> task) {
            final Callable<T> stamped;
            if (task instanceof LmiliRunnable.LmiliCallable) {
                stamped = task;
            } else if (spec.pluginId() != null) {
                final PluginId owner = (PluginId) spec.pluginId();
                stamped = LmiliRunnable.wrap(owner, task);
            } else {
                stamped = task;
            }
            return () -> {
                BukkitSchedulerHook.enterLmiliPath();
                try { return stamped.call(); }
                catch (Throwable t) { handleUncaught(t); throw t; }
                finally {
                    BukkitSchedulerHook.exitLmiliPath();
                    active.decrementAndGet();
                }
            };
        }

        private void handleUncaught(Throwable t) {
            switch (spec.uncaughtExceptionPolicy()) {
                case LOG_ONLY -> LOGGER.warn("[Threading/{}] uncaught", spec.namePrefix(), t);
                case LOG_AND_RECORD -> {
                    LOGGER.error("[Threading/{}] uncaught", spec.namePrefix(), t);
                    try { LMili.schedulerCapture(); } catch (Throwable ignored) {}
                }
                case LOG_AND_TERMINATE_PLUGIN_THREADS -> {
                    LOGGER.error("[Threading/{}] uncaught, terminating", spec.namePrefix(), t);
                    shutdown();
                }
                case RETHROW -> {
                    if (t instanceof RuntimeException re) throw re;
                    throw new RuntimeException(t);
                }
            }
        }
    }

    public static final class PluginSchedulerImpl implements PluginScheduler {
        private final PluginThreadSpec spec;
        private final VirtualThreadPool pool;
        private final AtomicInteger active = new AtomicInteger(0);

        PluginSchedulerImpl(PluginThreadSpec spec, VirtualThreadPool pool) {
            this.spec = spec;
            this.pool = pool;
        }

        @Override
        public @NotNull ScheduledFuture<?> schedule(@NotNull Runnable task, long delay, @NotNull TimeUnit unit) {
            active.incrementAndGet();
            ScheduledFuture<?> f = pool.schedule(wrap(task), delay, unit);
            return new TrackedScheduledFuture<>(f, active);
        }

        @Override
        public @NotNull <V> ScheduledFuture<V> schedule(@NotNull Callable<V> task, long delay, @NotNull TimeUnit unit) {
            active.incrementAndGet();
            // 修复：走真正的 scheduler 延迟路径（此前 pool.submit 立即执行，delay 被忽略），
            // 并经 wrapCallable 保留 LmiliRunnable 溯源与 enterLmiliPath 语义
            ScheduledFuture<V> f = pool.schedule(wrapCallable(task), delay, unit);
            return new TrackedScheduledFuture<>(f, active);
        }

        @Override
        public @NotNull PluginCancellable scheduleWithFixedDelay(@NotNull Runnable task, long period, @NotNull TimeUnit unit) {
            // 修复：周期任务只递增一次 active；运行路径不得逐次递减（否则计数变负），
            // 改为在取消时递减一次
            active.incrementAndGet();
            VirtualThreadPool.Cancellable c = pool.scheduleWithFixedDelay(wrapPeriodic(task), period, unit);
            return cancellableWithActiveRelease(c);
        }

        @Override
        public @NotNull PluginCancellable scheduleAtFixedRate(@NotNull Runnable task, long period, @NotNull TimeUnit unit) {
            active.incrementAndGet();
            VirtualThreadPool.Cancellable c = pool.scheduleAtFixedRate(wrapPeriodic(task), period, unit);
            return cancellableWithActiveRelease(c);
        }

        private @NotNull PluginCancellable cancellableWithActiveRelease(VirtualThreadPool.Cancellable delegate) {
            // 修复：释放标记必须是 per-handle 的。此前复用 PluginSchedulerImpl 的实例字段，
            // 第一个周期任务 cancel 后标记已置位，其余周期任务的 cancel 不再递减 active
            // → activeTaskCount() 永久虚高。
            final java.util.concurrent.atomic.AtomicBoolean released = new java.util.concurrent.atomic.AtomicBoolean(false);
            return new PluginCancellable() {
                @Override public void cancel() {
                    delegate.cancel();
                    if (released.compareAndSet(false, true)) active.decrementAndGet();
                }
                @Override public boolean isCancelled() { return delegate.isCancelled(); }
            };
        }

        @Override
        public void shutdown() { pool.shutdown(); }

        @Override
        public boolean isVirtual() { return spec.virtualThreads(); }

        @Override
        public int activeTaskCount() { return active.get(); }

        /** 周期任务包装：保留 LMili 溯源语义，但不在每次运行后递减 active（由取消路径统一递减） */
        private Runnable wrapPeriodic(Runnable task) {
            final Runnable stamped;
            if (task instanceof LmiliRunnable) {
                stamped = task;
            } else if (spec.pluginId() != null) {
                PluginId owner = (PluginId) spec.pluginId();
                stamped = LmiliRunnable.wrap(owner, task);
            } else {
                stamped = task;
            }
            return () -> {
                BukkitSchedulerHook.enterLmiliPath();
                try { stamped.run(); }
                catch (Throwable t) { LOGGER.error("[Threading-sched/{}] uncaught", spec.namePrefix(), t); }
                finally { BukkitSchedulerHook.exitLmiliPath(); }
            };
        }

        private Runnable wrap(Runnable task) {
            final Runnable stamped;
            if (task instanceof LmiliRunnable) {
                stamped = task;
            } else if (spec.pluginId() != null) {
                // §C LMili Required：plugin 走 LMili 入口时，自动把 Runnable 包成 LmiliRunnable
                // —— 这是 hook 区分 LMili task 与 native Bukkit task 的依据。
                PluginId owner = (PluginId) spec.pluginId();
                stamped = LmiliRunnable.wrap(owner, task);
            } else {
                stamped = task;
            }
            return () -> {
                BukkitSchedulerHook.enterLmiliPath();
                try { stamped.run(); }
                catch (Throwable t) { LOGGER.error("[Threading-sched/{}] uncaught", spec.namePrefix(), t); }
                finally {
                    BukkitSchedulerHook.exitLmiliPath();
                    active.decrementAndGet();
                }
            };
        }

        /**
         * CI 修复：schedule(Callable, delay, unit) 引用的 wrapCallable 此前只存在于
         * {@link PluginExecutorImpl}（私有实例方法，跨类不可见）—— 本类需要自己的副本。
         * 语义与 wrap 一致：LmiliRunnable 溯源 + enterLmiliPath 语义 + 运行后递减 active。
         */
        private <V> Callable<V> wrapCallable(Callable<V> task) {
            final Callable<V> stamped;
            if (task instanceof LmiliRunnable.LmiliCallable) {
                stamped = task;
            } else if (spec.pluginId() != null) {
                final PluginId owner = (PluginId) spec.pluginId();
                stamped = LmiliRunnable.wrap(owner, task);
            } else {
                stamped = task;
            }
            return () -> {
                BukkitSchedulerHook.enterLmiliPath();
                try {
                    return stamped.call();
                } catch (Throwable t) {
                    LOGGER.error("[Threading-sched/{}] uncaught", spec.namePrefix(), t);
                    throw t;
                } finally {
                    BukkitSchedulerHook.exitLmiliPath();
                    active.decrementAndGet();
                }
            };
        }
    }

    public static final class TrackedScheduledFuture<T> implements ScheduledFuture<T> {
        private final ScheduledFuture<T> delegate;
        private final AtomicInteger active;
        private final java.util.concurrent.atomic.AtomicBoolean decremented = new java.util.concurrent.atomic.AtomicBoolean(false);

        TrackedScheduledFuture(ScheduledFuture<T> delegate, AtomicInteger active) {
            this.delegate = delegate;
            this.active = active;
        }

        @Override public long getDelay(TimeUnit u) { return delegate.getDelay(u); }
        @Override public int compareTo(java.util.concurrent.Delayed o) { return delegate.compareTo(o); }
        @Override public boolean cancel(boolean a) {
            boolean r = delegate.cancel(a);
            if (r && decremented.compareAndSet(false, true)) active.decrementAndGet();
            return r;
        }
        @Override public boolean isCancelled() { return delegate.isCancelled(); }
        @Override public boolean isDone() { return delegate.isDone(); }
        @Override public T get() throws java.util.concurrent.ExecutionException, InterruptedException {
            // 注意：任务运行路径（wrap/wrapCallable 的 finally）已负责递减 active，
            // get() 不再重复递减，否则计数会变负
            return delegate.get();
        }
        @Override public T get(long t, TimeUnit u) throws java.util.concurrent.ExecutionException, InterruptedException, java.util.concurrent.TimeoutException {
            // 同 get()：运行路径已负责递减，这里不重复递减
            return delegate.get(t, u);
        }
    }

    public static final class JdkStructuredScope implements StructuredConcurrency {
        // Mili start - fix: StructuredTaskScope 在 JDK 21-25 仍是 @PreviewFeature，
        // 服务端未以 --enable-preview 启动时反射实例化必然失败。原实现让每次
        // scope() 调用都重走一遍 Class.forName + newInstance + 异常捕获/堆栈填充，
        // 失败路径上的无谓开销全部转嫁给 plugin。这里把可用性探测收敛为类初始化期
        // 一次：可用则正常构造（probe 的临时实例立即关闭）；不可用则构造快速失败，
        // 由 scope() 捕获后降级 LatchedStructuredScope（行为与原来一致）。
        private static final boolean JDK_SCOPE_AVAILABLE = probeJdkScope();

        private static boolean probeJdkScope() {
            try {
                Class<?> sofClass = Class.forName("java.util.concurrent.StructuredTaskScope$ShutdownOnFailure");
                Object probe = sofClass.getDeclaredConstructor().newInstance();
                try { sofClass.getMethod("close").invoke(probe); } catch (Throwable ignored) {}
                return true;
            } catch (Throwable t) {
                return false;
            }
        }

        private final Object scope;

        JdkStructuredScope() {
            if (!JDK_SCOPE_AVAILABLE) {
                throw new UnsupportedOperationException("JDK StructuredTaskScope not available");
            }
            try {
                Class<?> sofClass = Class.forName("java.util.concurrent.StructuredTaskScope$ShutdownOnFailure");
                java.lang.reflect.Constructor<?> ctor = sofClass.getDeclaredConstructor();
                this.scope = ctor.newInstance();
            } catch (Throwable t) {
                throw new UnsupportedOperationException("JDK StructuredTaskScope not available", t);
            }
        }
        // Mili end

        @Override
        public @NotNull <T> SubTask<T> fork(@NotNull Callable<T> task) {
            try {
                java.lang.reflect.Method fork = scope.getClass().getMethod("fork", Callable.class);
                Object subtask = fork.invoke(scope, task);
                @SuppressWarnings("unchecked")
                StructuredConcurrency.SubTask<T> wrapper = new JdkSubTask<T>(subtask);
                return wrapper;
            } catch (java.lang.reflect.InvocationTargetException e) {
                throw new RuntimeException(e.getCause());
            } catch (Throwable t) {
                throw new RuntimeException(t);
            }
        }

        @Override
        public void join() throws Exception {
            try {
                java.lang.reflect.Method join = scope.getClass().getMethod("join");
                join.invoke(scope);
                java.lang.reflect.Method throwIfFailed = scope.getClass().getMethod("throwIfFailed");
                throwIfFailed.invoke(scope);
            } catch (java.lang.reflect.InvocationTargetException e) {
                Throwable c = e.getCause();
                if (c instanceof Exception ex) throw ex;
                throw new RuntimeException(c);
            }
        }

        @Override
        public void close() {
            try {
                java.lang.reflect.Method close = scope.getClass().getMethod("close");
                close.invoke(scope);
            } catch (Throwable ignored) {}
        }
    }

    public static final class JdkSubTask<T> implements StructuredConcurrency.SubTask<T> {
        private final Object delegate;

        JdkSubTask(Object delegate) { this.delegate = delegate; }

        @Override
        public T get() throws Exception {
            try {
                java.lang.reflect.Method get = delegate.getClass().getMethod("get");
                @SuppressWarnings("unchecked")
                T v = (T) get.invoke(delegate);
                return v;
            } catch (java.lang.reflect.InvocationTargetException e) {
                Throwable c = e.getCause();
                if (c instanceof Exception ex) throw ex;
                throw new RuntimeException(c);
            }
        }

        @Override
        public T get(long timeout, TimeUnit unit) throws Exception {
            try {
                java.lang.reflect.Method get = delegate.getClass().getMethod("get", long.class, TimeUnit.class);
                @SuppressWarnings("unchecked")
                T v = (T) get.invoke(delegate, timeout, unit);
                return v;
            } catch (java.lang.reflect.InvocationTargetException e) {
                Throwable c = e.getCause();
                if (c instanceof Exception ex) throw ex;
                throw new RuntimeException(c);
            }
        }

        @Override
        public StructuredConcurrency.SubTask.State state() {
            try {
                java.lang.reflect.Method state = delegate.getClass().getMethod("state");
                Object v = state.invoke(delegate);
                String name = String.valueOf(v);
                return switch (name) {
                    case "SUCCESS" -> StructuredConcurrency.SubTask.State.SUCCESS;
                    case "FAILED" -> StructuredConcurrency.SubTask.State.FAILED;
                    case "CANCELLED" -> StructuredConcurrency.SubTask.State.CANCELLED;
                    case "RUNNING" -> StructuredConcurrency.SubTask.State.RUNNING;
                    default -> StructuredConcurrency.SubTask.State.UNAVAILABLE;
                };
            } catch (Throwable t) {
                return StructuredConcurrency.SubTask.State.UNAVAILABLE;
            }
        }
    }

    /** Wrap a plain Future<V> as a ScheduledFuture<V> for the Lmili delay+value case */
    public static final class PromotedScheduledFuture<V> implements ScheduledFuture<V> {
        private final Future<V> delegate;
        private final long delayNanos;
        private final TimeUnit unit;
        private final long createdAt = System.nanoTime();

        PromotedScheduledFuture(Future<V> delegate, long delay, TimeUnit unit) {
            this.delegate = delegate;
            this.delayNanos = unit.toNanos(delay);
            this.unit = unit;
        }

        @Override public long getDelay(TimeUnit u) {
            long remaining = delayNanos - (System.nanoTime() - createdAt);
            return Math.max(0, u.convert(remaining, java.util.concurrent.TimeUnit.NANOSECONDS));
        }
        @Override public int compareTo(java.util.concurrent.Delayed o) {
            return Long.compare(getDelay(java.util.concurrent.TimeUnit.NANOSECONDS),
                    o.getDelay(java.util.concurrent.TimeUnit.NANOSECONDS));
        }
        @Override public boolean cancel(boolean a) { return delegate.cancel(a); }
        @Override public boolean isCancelled() { return delegate.isCancelled(); }
        @Override public boolean isDone() { return delegate.isDone(); }
        @Override public V get() throws java.util.concurrent.ExecutionException, InterruptedException { return delegate.get(); }
        @Override public V get(long t, TimeUnit u) throws java.util.concurrent.ExecutionException, InterruptedException, java.util.concurrent.TimeoutException { return delegate.get(t, u); }
    }

    public static final class LatchedStructuredScope implements StructuredConcurrency {
        private final java.util.concurrent.ConcurrentHashMap<SubTask<?>, java.util.concurrent.CountDownLatch> latches = new java.util.concurrent.ConcurrentHashMap<>();
        private volatile boolean cancelled = false;

        @Override
        public @NotNull <T> SubTask<T> fork(@NotNull Callable<T> task) {
            java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            LatchedSubTask<T> handle = new LatchedSubTask<>(task, latch);
            latches.put(handle, latch);
            Thread.ofVirtual().name("lmili-scope-fork").start(() -> {
                if (cancelled) { latch.countDown(); return; }
                handle.run();
                latch.countDown();
            });
            return handle;
        }

        @Override
        public void join() throws Exception {
            for (java.util.concurrent.CountDownLatch l : latches.values()) l.await();
            for (SubTask<?> s : latches.keySet()) {
                if (s.state() == SubTask.State.FAILED) ((LatchedSubTask<?>) s).throwIfFailed();
            }
        }

        @Override
        public void close() {
            cancelled = true;
            for (java.util.concurrent.CountDownLatch l : latches.values()) l.countDown();
        }
    }

    public static final class LatchedSubTask<T> implements StructuredConcurrency.SubTask<T> {
        private final Callable<T> task;
        private final java.util.concurrent.CountDownLatch latch;
        private volatile StructuredConcurrency.SubTask.State state = StructuredConcurrency.SubTask.State.RUNNING;
        private T value;
        private Throwable failure;

        LatchedSubTask(Callable<T> task, java.util.concurrent.CountDownLatch latch) {
            this.task = task;
            this.latch = latch;
        }

        void run() {
            try { this.value = task.call(); this.state = StructuredConcurrency.SubTask.State.SUCCESS; }
            catch (Throwable t) { this.failure = t; this.state = StructuredConcurrency.SubTask.State.FAILED; }
        }

        void throwIfFailed() throws Exception {
            if (failure instanceof Exception e) throw e;
            if (failure != null) throw new RuntimeException(failure);
        }

        @Override public T get() throws Exception { latch.await(); if (failure != null) throwIfFailed(); return value; }
        @Override public T get(long timeout, TimeUnit unit) throws Exception {
            if (!latch.await(timeout, unit)) throw new java.util.concurrent.TimeoutException();
            if (failure != null) throwIfFailed();
            return value;
        }
        @Override public StructuredConcurrency.SubTask.State state() { return state; }
    }

    public static final class ServerPluginRegionScheduler implements PluginRegionScheduler {
        @Override
        public @NotNull Object submit(@NotNull PluginRegionTask task) {
            MiliScheduler s = MiliSchedulerHolder.get();
            if (s == null) {
                task.runnable().run();
                return new Object();
            }
            RegionTask internal = adapt(task);
            PluginId owner = currentOwnerOrNull();
            if (owner != null) {
                return PluginSchedulerBridge.submit(owner, internal);
            }
            return s.submit(internal);
        }

        @Override
        public @NotNull Object scheduleDelayed(@NotNull PluginRegionTask task, long delay, @NotNull TimeUnit unit) {
            MiliScheduler s = MiliSchedulerHolder.get();
            if (s == null) {
                try { Thread.sleep(unit.toMillis(delay)); task.runnable().run(); } catch (InterruptedException ignored) {}
                return new Object();
            }
            RegionTask internal = adapt(task);
            PluginId owner = currentOwnerOrNull();
            if (owner != null) {
                // 修复：此前是先立即提交任务、延迟到期后才 cancel（语义完全反转）——
                // 现在改为延迟到期后才提交任务，并返回可取消句柄（此前返回 new Object()，
                // cancel(Object) 恒为 false，排定后的延迟任务根本无法撤销）。
                final DelayedRegionSubmission submission = new DelayedRegionSubmission();
                submission.timer = REGION_DELAY_POOL.schedule(() -> {
                    if (submission.cancelled.get()) return;
                    try {
                        TaskHandle submitted = PluginSchedulerBridge.submit(owner, internal);
                        // 提交与取消的竞争：若取消在提交完成前发生，立即撤销刚提交的任务
                        if (!submission.attach(submitted)) submitted.cancel();
                    } catch (RuntimeException e) {
                        LOGGER.warn("[Threading] delayed region submit rejected for {}", owner.value(), e);
                    }
                }, delay, unit);
                return submission;
            }
            return s.scheduleDelayed(internal, delay, unit);
        }

        @Override
        public boolean cancel(@NotNull Object handle) {
            if (handle instanceof TaskHandle th) return th.cancel();
            if (handle instanceof DelayedRegionSubmission ds) return ds.cancel();
            return false;
        }

        @Override
        public void shutdown() {}

        private static RegionTask adapt(PluginRegionTask task) {
            return new RegionTask() {
                @Override public void execute() { task.runnable().run(); }
                @Override public long regionId() { return task.regionId(); }
                @Override public boolean isBlocking() { return task.isBlocking(); }
                @Override public long timeoutMillis() { return task.timeoutMillis(); }
                @Override public @NotNull String name() { return task.name(); }
                @Override public void onCancel() {}
            };
        }

        private static PluginId currentOwnerOrNull() {
            try { return LMili.currentOwner(); }
            catch (Throwable ignored) { return null; }
        }

        /**
         * 延迟提交句柄 —— 让 {@code scheduleDelayed} 的返回值重新具备取消语义。
         *
         * <p>取消分两个阶段：任务尚未提交时置位 {@link #cancelled} 阻止提交；
         * 已提交后把取消转交给内部 {@link TaskHandle}。两阶段之间的竞争由
         * {@link #attach(TaskHandle)} 的返回值兜住，不会漏掉取消。
         */
        static final class DelayedRegionSubmission {
            private volatile java.util.concurrent.ScheduledFuture<?> timer;
            private volatile TaskHandle handle;
            private final java.util.concurrent.atomic.AtomicBoolean cancelled =
                    new java.util.concurrent.atomic.AtomicBoolean(false);

            /**
             * 挂接真实任务句柄。
             *
             * @return false 表示挂接期间已被取消，调用方必须立刻撤销该任务
             */
            boolean attach(final TaskHandle submitted) {
                this.handle = submitted;
                return !this.cancelled.get();
            }

            boolean cancel() {
                this.cancelled.set(true);
                final java.util.concurrent.ScheduledFuture<?> t = this.timer;
                final TaskHandle h = this.handle;
                final boolean timerCancelled = t != null && t.cancel(false);
                final boolean handleCancelled = h != null && h.cancel();
                // h == null：任务还没提交，cancelled 标记已足以阻止它，视为取消成功
                return timerCancelled || handleCancelled || h == null;
            }
        }
    }
}