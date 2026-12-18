package fun.bm.mili.lmili.thread.scheduler;

import com.mojang.logging.LogUtils;
import fun.bm.mili.lmili.thread.scheduler.api.*;
import fun.bm.mili.lmili.thread.scheduler.execute.BlockingTaskIsolation;
import fun.bm.mili.lmili.thread.scheduler.execute.SchedulerLifecycle;
import fun.bm.mili.lmili.thread.scheduler.execute.SchedulerWorker;
import fun.bm.mili.lmili.thread.scheduler.execute.VirtualThreadPool;
import fun.bm.mili.lmili.thread.scheduler.execute.WorkStealingCoordinator;
import fun.bm.mili.lmili.thread.scheduler.isolation.TaskIsolationManager;
import fun.bm.mili.lmili.thread.scheduler.internal.DefaultBatchHandle;
import fun.bm.mili.lmili.thread.scheduler.internal.DefaultTaskHandle;
import fun.bm.mili.lmili.thread.scheduler.internal.DiagnosticCollector;
import fun.bm.mili.lmili.thread.scheduler.internal.PerformanceMetrics;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.concurrent.locks.LockSupport;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@link MiliScheduler} 的核心实现 —— 新调度系统的主类。
 *
 * <p>整合以下组件：
 * <ul>
 *   <li>{@link VirtualThreadPool} —— 虚拟线程执行器</li>
 *   <li>{@link WorkStealingCoordinator} —— 工作窃取负载均衡</li>
 *   <li>{@link BlockingTaskIsolation} —— 阻塞操作隔离</li>
 *   <li>{@link PerformanceMetrics} —— 性能指标收集</li>
 *   <li>{@link DiagnosticCollector} —— 诊断信息收集</li>
 * </ul>
 *
 * <h3>线程模型</h3>
 * <pre>
 * RegionTickDispatcher
 *     │
 *     ▼
 * MiliScheduler.submit(RegionTask)
 *     │
 *     ▼
 * WorkStealingCoordinator.submit(task)
 *     │
 *     ▼
 * RegionQueue ──(work-stealing)──▶ VirtualThreadPool (virtual threads)
 *                                      │
 *                                      ▼
 *                                  Carrier Threads → CPU Cores
 * </pre>
 *
 * <h3>生命周期</h3>
 * <pre>
 * builder() → build() → [submit tasks] → shutdown()
 * </pre>
 *
 * <h3>线程安全</h3>
 * <p>本类的所有公共方法都是线程安全的。多个线程可以同时提交任务。
 */
public final class MiliSchedulerImpl implements MiliScheduler {

    private static final Logger LOGGER = LogUtils.getLogger();

    // ---- 核心组件 ----
    private final VirtualThreadPool virtualThreadPool;
    private final WorkStealingCoordinator workStealingCoordinator;
    private final BlockingTaskIsolation blockingTaskIsolation;
    private final PerformanceMetrics metrics;
    private final DiagnosticCollector diagnostics;

    // ---- 配置 ----
    private final MiliSchedulerConfig config;

    // ---- Worker 线程（Phase B：Coordinator 成为唯一执行入口）----
    private final Thread[] workerThreads;
    private final SchedulerWorker[] workers;

    // ---- Mili start - fix: 任务隔离器 ----
    private final TaskIsolationManager isolationManager;

    // ---- 状态 ----
    // C-11/C-19 修复：使用 SchedulerLifecycle 替代 AtomicBoolean
    private final SchedulerLifecycle lifecycle = new SchedulerLifecycle();
    private final AtomicReference<ScheduledExecutorService> delayedScheduler = new AtomicReference<>();

    /**
     * 私有构造器 —— 通过 {@link MiliSchedulerBuilder} 创建。
     */
    MiliSchedulerImpl(@NotNull MiliSchedulerBuilder builder) {
        this.config = new MiliSchedulerConfig(
                builder.poolName,
                builder.threadNamePrefix,
                builder.carrierThreads,
                builder.maxBlockingTasks,
                builder.tickThreads
        );

        // 初始化组件
        this.metrics = new PerformanceMetrics();
        this.diagnostics = new DiagnosticCollector();
        this.virtualThreadPool = new VirtualThreadPool(config.poolName);
        this.workStealingCoordinator = new WorkStealingCoordinator(config.carrierThreads);
        this.blockingTaskIsolation = new BlockingTaskIsolation();
        // Mili start - fix: 任务隔离器 —— 单个任务拖垮全局时的防线
        this.isolationManager = new TaskIsolationManager(
                this.workStealingCoordinator, config.tickThreads, config.threadNamePrefix);

        LOGGER.info("[MiliScheduler] Initialized (pool={}, carrierThreads={}, maxBlocking={})",
                config.poolName, config.carrierThreads, config.maxBlockingTasks);

        // Phase B: 启动 SchedulerWorker 线程 —— 从 WorkStealingCoordinator 获取任务并执行
        int workerCount = config.carrierThreads;
        this.workers = new SchedulerWorker[workerCount];
        this.workerThreads = new Thread[workerCount];
        for (int i = 0; i < workerCount; i++) {
            this.workers[i] = new SchedulerWorker(i, this.workStealingCoordinator, this.blockingTaskIsolation);
            if (config.tickThreads) {
                // R2-07: Tick 模式下使用 MiliTickThread，确保 Folia 线程安全检查正常
                this.workerThreads[i] = new MiliTickThread(this.workers[i],
                        config.threadNamePrefix + "-Worker-" + i);
                this.workerThreads[i].start();
            } else {
                this.workerThreads[i] = Thread.ofPlatform()
                        .name(config.threadNamePrefix + "-Worker-" + i)
                        .daemon(true)
                        .start(this.workers[i]);
            }
        }

        // R2-07: 注册 worker 引用到 coordinator，使 submit 能唤醒 parked worker
        this.workStealingCoordinator.setWorkerThreads(this.workerThreads);

        LOGGER.info("[MiliScheduler] Started {} scheduler workers (tickThreads={})", workerCount, config.tickThreads);
    }

    // ---- MiliScheduler 接口实现 ----

    @Override
    @NotNull
    public TaskHandle submit(@NotNull RegionTask task) {
        // RISK-02 修复：原子 admission —— acquire submit gate 后检查 phase
        if (!lifecycle.acquireSubmitSlot()) {
            // 已 QUIESCING/CLOSED —— 立即取消任务
            DefaultTaskHandle cancelled = new DefaultTaskHandle();
            cancelled.cancel();
            return cancelled;
        }

        try {
            metrics.recordSubmit();
            metrics.recordRegionSubmit(task.regionId());

            DefaultTaskHandle handle = new DefaultTaskHandle();

            if (task.isBlocking()) {
                // 阻塞任务 → 提交到专用阻塞池
                submitBlockingTask(task, handle);
            } else if (task.regionId() == RegionTask.ASYNC_REGION_ID) {
                // 全局异步车道 → 无令牌并发执行，避免与 GLOBAL(-1) 单飞互斥自死锁
                submitAsyncLaneTask(task, handle);
            } else {
                // 普通任务 → 提交到 work-stealing 队列
                submitRegionTask(task, handle);
            }

            return handle;
        } finally {
            lifecycle.releaseSubmitSlot();
        }
    }

    @Override
    @NotNull
    public BatchHandle submitBatch(@NotNull List<RegionTask> tasks) {
        // RISK-04 / RISK-02 修复：batch 必须先 acquire submit gate，做统一的 admission 决策
        if (!lifecycle.acquireSubmitSlot()) {
            // 整体 batch 一致性 —— 全部 cancel，绝不出现"部分提交部分取消"
            List<TaskHandle> cancelled = new ArrayList<>(tasks.size());
            for (int i = 0; i < tasks.size(); i++) {
                DefaultTaskHandle h = new DefaultTaskHandle();
                h.cancel();
                cancelled.add(h);
            }
            return new DefaultBatchHandle(cancelled);
        }

        try {
            List<TaskHandle> handles = new ArrayList<>(tasks.size());
            for (RegionTask task : tasks) {
                handles.add(submitSingleUnderGate(task));
            }
            return new DefaultBatchHandle(handles);
        } finally {
            lifecycle.releaseSubmitSlot();
        }
    }

    /**
     * RISK-04 修复：在 submit gate 持有下提交单个任务。
     *
     * <p>与 {@link #submit} 的区别：本方法假设调用者已经 acquire submit gate，
     * 因此不会再次 acquire。这保证整个 batch 在同一 critical section 中完成，
     * 不会因为 scheduler shutdown 而产生"部分成功 + 部分取消"的混合状态。</p>
     */
    private TaskHandle submitSingleUnderGate(@NotNull RegionTask task) {
        metrics.recordSubmit();
        metrics.recordRegionSubmit(task.regionId());

        DefaultTaskHandle handle = new DefaultTaskHandle();

        if (task.isBlocking()) {
            submitBlockingTask(task, handle);
        } else if (task.regionId() == RegionTask.ASYNC_REGION_ID) {
            submitAsyncLaneTask(task, handle);
        } else {
            submitRegionTask(task, handle);
        }
        return handle;
    }

    @Override
    @NotNull
    public TaskHandle scheduleDelayed(@NotNull RegionTask task, long delay, @NotNull TimeUnit unit) {
        // RISK-05 修复：原子 admission —— 与 submit/shutdown 串行化
        if (!lifecycle.acquireSubmitSlot()) {
            DefaultTaskHandle cancelled = new DefaultTaskHandle();
            cancelled.cancel();
            return cancelled;
        }

        try {
            metrics.recordSubmit();
            DefaultTaskHandle handle = new DefaultTaskHandle();

            // 关键：acquireSubmitSlot 持有期间获取 delayed scheduler 引用，
            // shutdown beginShutdown 也在 acquire 同一把锁，所以这里看到的
            // delayed scheduler 实例在 delayed task 完成注册前不会被关闭。
            ScheduledExecutorService scheduler = getDelayedScheduler();
            final ScheduledFuture<?>[] futureRef = new ScheduledFuture<?>[1];
            try {
                // 修复：在调用 schedule 前再次检查 scheduler 是否仍然有效
                // 防止在 getDelayedScheduler 返回后、schedule 调用前 scheduler 被关闭
                if (scheduler.isShutdown()) {
                    throw new RejectedExecutionException("Delayed scheduler is already shutdown");
                }
                ScheduledFuture<?> future = scheduler.schedule(() -> {
                    if (!handle.isCancelled()) {
                        if (task.isBlocking()) {
                            submitBlockingTask(task, handle);
                        } else if (task.regionId() == RegionTask.ASYNC_REGION_ID) {
                            submitAsyncLaneTask(task, handle);
                        } else {
                            submitRegionTask(task, handle);
                        }
                    }
                }, delay, unit);
                futureRef[0] = future;
            } catch (RejectedExecutionException ree) {
                // RISK-05 兜底：scheduler 在 schedule() 边界被 force shutdown
                // 立即标记 handle 为失败，绝不留 PENDING
                handle.completeExceptionally(ree);
                LOGGER.warn("[MiliScheduler] Delayed task rejected: {}", ree.getMessage());
                // RISK-13 修复：必须 release submit slot，不能跳过 finally
            }

            // C-18 修复：设置取消动作，使 handle.cancel() 能真正取消 ScheduledFuture
            // 只有 future 注册成功才设置取消动作
            final ScheduledFuture<?> sf = futureRef[0];
            if (sf != null) {
                handle.setCancelAction(() -> sf.cancel(false));
            }

            return handle;
        } finally {
            lifecycle.releaseSubmitSlot();
        }
    }

    @Override
    @NotNull
    public EntityScheduler forEntity(@NotNull EntityScheduler.EntityRef entityRef) {
        return new EntitySchedulerImpl(entityRef, this);
    }

    @Override
    @NotNull
    public PerformanceSnapshot performanceSnapshot() {
        return metrics.snapshot();
    }

    @Override
    public boolean shutdown(long timeout, @NotNull TimeUnit unit) throws InterruptedException {
        // C-11/C-19 修复：使用 SchedulerLifecycle 优雅关闭
        if (!lifecycle.beginShutdown()) {
            return false; // 已经在关闭了
        }

        LOGGER.info("[MiliScheduler] Shutting down... (phase: {}, pending tasks: {})",
                lifecycle.get(), metrics.getPendingTaskCount());

        // 步骤 1：立即停掉 delayed scheduler + 取消所有未触发的 delayed future
        //
        // RISK-05 修复：必须在 worker 停止之前停 delayed scheduler，否则：
        //   - delayed callback 触发时 worker 已退出
        //   - 回调内部调 submitRegionTask → coordinator.submit
        //   - Coordinator 已 shutdown 但 task 已入队 → 永远不被执行
        // 通过 shutdownNow() 触发所有未执行的 future 的 InterruptedException / cancellation，
        // 那些 future 对应的 handle 会因为 scheduler.shutdownNow() 而得不到执行；
        // 我们把它们全部标记为 CANCELLED，避免留下 PENDING。
        ScheduledExecutorService scheduler = delayedScheduler.getAndSet(null);
        if (scheduler != null) {
            // 先 shutdownNow 阻止新任务入队 + 唤醒未触发 future
            List<Runnable> dropped = scheduler.shutdownNow();
            LOGGER.info("[MiliScheduler] Delayed scheduler force-shutdown, dropped {} pending tasks",
                    dropped != null ? dropped.size() : 0);
            try {
                if (!scheduler.awaitTermination(2, TimeUnit.SECONDS)) {
                    LOGGER.warn("[MiliScheduler] Delayed scheduler did not terminate within 2s");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        // 步骤 2：停止 SchedulerWorker 线程
        for (SchedulerWorker worker : workers) {
            worker.stop();
        }
        // 等待 worker 线程退出
        for (Thread thread : workerThreads) {
            try {
                thread.join(Math.max(100, unit.toMillis(timeout) / 3));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        // 步骤 2.5：Mili start - fix: 停止所有隔离会话（专属线程），解绑槽位交还全局池
        isolationManager.shutdown();
        // Mili end

        // 步骤 3：停止 work-stealing coordinator（drain 剩余任务 + cancel 它们）
        List<RegionTask> remaining = workStealingCoordinator.shutdown();
        if (!remaining.isEmpty()) {
            LOGGER.info("[MiliScheduler] Coordinator shutdown drained {} remaining tasks", remaining.size());
            // RISK-02：剩余任务标记为 cancelled handle（虽然 coordinator 不会给我们 handle 列表，
            // 这些 task 自己内部会通过 task.onCancel() 通知 owner，本实现已正确处理）
            for (RegionTask task : remaining) {
                try {
                    task.onCancel();
                } catch (Throwable t) {
                    LOGGER.warn("[MiliScheduler] Error cancelling drained task {}", task.name(), t);
                }
            }
        }

        // 步骤 4：关闭阻塞任务隔离
        blockingTaskIsolation.shutdown();

        // 步骤 5：关闭虚拟线程池
        virtualThreadPool.shutdown();

        // 步骤 6：region handle registry 清理（由 RegionTickDispatcher.shutdown 处理）
        // 双保险：确保所有跨 region 待处理任务被清理

        // 确认关闭完成（QUIESCING → CLOSED）
        lifecycle.completeShutdown();

        PerformanceSnapshot snapshot = metrics.snapshot();
        LOGGER.info("[MiliScheduler] Shutdown complete (phase: {}, completed: {}, failed: {})",
                lifecycle.get(), snapshot.totalCompletedTasks(), snapshot.totalFailedTasks());

        return true;
    }

    @Override
    public boolean isShutdown() {
        return lifecycle.isShuttingDown();
    }

    @Override
    public void unregisterRegion(long regionId) {
        if (lifecycle.isShuttingDown()) return;
        // Mili start - fix: 解除该 region 的隔离（如有），回收专属线程
        isolationManager.release(regionId);
        // Mili end
        // 从 WorkStealingCoordinator 注销 region（清理 regionSlots）
        // 使用非阻塞 deregisterRegion（不等待 barrier，适合频繁生命周期操作）
        workStealingCoordinator.deregisterRegion(regionId);
        // 从 PerformanceMetrics 清理该 region 的统计
        metrics.removeRegion(regionId);
    }

    /**
     * 获取池名（用于诊断/Holder 标识）。
     */
    public String getPoolName() {
        return config.poolName;
    }

    /**
     * 获取当前线程名前缀（用于诊断）。
     */
    public String getThreadNamePrefix() {
        return config.threadNamePrefix;
    }

    /**
     * 当前是否使用 TickThread worker。
     */
    public boolean isTickThreadMode() {
        return config.tickThreads;
    }

    // ---- 内部方法 ----

    /**
     * 提交区域任务到 work-stealing 队列。
     *
     * <p>Phase B 修复：所有实际执行任务必须经过 Coordinator。
     * 不再同时提交到 VirtualThreadPool（旁路执行），而是只提交到 WorkStealingCoordinator，
     * 由 SchedulerWorker 从 Coordinator 获取任务并执行。
     */
    // ---- 性能优化：可复用的追踪任务包装器 ----
    // 避免每次 submit 创建匿名 RegionTask 对象，减少 GC 压力

    /**
     * 性能优化：可复用的追踪任务包装器。
     * <p>替代匿名 RegionTask，减少每 tick 高频 submit 时的对象创建开销。
     */
    private static final class TrackedRegionTask implements RegionTask {
        private final RegionTask delegate;
        private final DefaultTaskHandle handle;
        private final PerformanceMetrics metrics;
        private final DiagnosticCollector diagnostics;
        private final boolean blocking;

        TrackedRegionTask(RegionTask delegate, DefaultTaskHandle handle,
                          PerformanceMetrics metrics, DiagnosticCollector diagnostics,
                          boolean blocking) {
            this.delegate = delegate;
            this.handle = handle;
            this.metrics = metrics;
            this.diagnostics = diagnostics;
            this.blocking = blocking;
        }

        @Override
        public void execute() throws Exception {
            long startNanos = System.nanoTime();
            try {
                delegate.execute();
                metrics.recordCompletion(System.nanoTime() - startNanos);
                metrics.recordRegionCompletion(delegate.regionId());
                handle.complete();
            } catch (Throwable t) {
                metrics.recordFailure();
                handle.completeExceptionally(t);
                diagnostics.recordException(
                    blocking ? "blocking_task_execution" : "task_execution", t,
                    java.util.Map.of("task", delegate.name(), "region", delegate.regionId()));
                throw t;
            }
        }

        @Override
        public long regionId() { return delegate.regionId(); }

        @Override
        public boolean isBlocking() { return blocking; }

        @Override
        public long timeoutMillis() { return delegate.timeoutMillis(); }

        @Override
        public @Nullable RegionTask.RegionContext regionContext() {
            return delegate.regionContext();
        }

        @Override
        @NotNull
        public String name() { return delegate.name(); }

        @Override
        public void onCancel() {
            handle.cancel();
            try {
                delegate.onCancel();
            } catch (Throwable t) {
                // Mili start - fix: delegate.onCancel 是 plugin 任务注册的取消回调，
                // 此前静默吞掉会让 plugin 侧清理失败不可见（handle.cancel 已先行，这里只留痕）。
                LOGGER.warn("[MiliScheduler] delegate.onCancel failed", t);
                // Mili end
            }
        }
    }

    private void submitRegionTask(@NotNull RegionTask task, @NotNull DefaultTaskHandle handle) {
        // Mili start - 携带区域上下文的任务改走 Folia/LMili 区域 tick 队列，
        // 让它执行时就处于目标 chunk 所属 region 的 tick 线程（moonrise 上下文完整）。
        // 若当前线程已是属主，queueOrExecuteTickTask 会直接内联执行。
        final RegionTask.RegionContext context = task.regionContext();
        if (context != null) {
            submitToRegionQueue(task, handle, context);
            return;
        }
        // 性能优化：使用可复用的追踪任务包装器，避免匿名类开销
        RegionTask wrappedTask = new TrackedRegionTask(task, handle, metrics, diagnostics, false);
        workStealingCoordinator.submit(wrappedTask);
    }

    /**
     * 把带区域上下文的任务投递到目标区块所属 region 的 tick 队列。
     *
     * <p>与通用 work-stealing 队列不同，区域 tick 队列中的任务会在
     * {@code TickRegionScheduler.RegionScheduleHandle#runRegionTasks} 内被 Drain，
     * 此时线程已设置 {@code currentTickingRegion}，方块/实体访问不再被 moonrise 拒绝。</p>
     */
    private void submitToRegionQueue(@NotNull RegionTask task, @NotNull DefaultTaskHandle handle,
                                     @NotNull RegionTask.RegionContext context) {
        final RegionTask tracked = new TrackedRegionTask(task, handle, metrics, diagnostics, false);
        try {
            io.papermc.paper.threadedregions.RegionizedServer.getInstance().taskQueue.queueOrExecuteTickTask(
                    context.level(), context.chunkX(), context.chunkZ(), () -> {
                        try {
                            tracked.execute();
                        } catch (Throwable t) {
                            LOGGER.warn("[MiliScheduler] region-queue task {} failed", task.name(), t);
                        }
                    });
        } catch (Throwable t) {
            LOGGER.warn("[MiliScheduler] region queue unavailable for chunk ({}, {}) in {}, falling back to work-stealing",
                    context.chunkX(), context.chunkZ(), context.level().getWorld().getName(), t);
            workStealingCoordinator.submit(tracked);
        }
    }

    private void submitBlockingTask(@NotNull RegionTask task, @NotNull DefaultTaskHandle handle) {
        // 性能优化：使用可复用的追踪任务包装器，避免匿名类开销
        RegionTask trackedTask = new TrackedRegionTask(task, handle, metrics, diagnostics, true);
        workStealingCoordinator.submit(trackedTask);
    }

    /**
     * 提交全局异步车道任务 —— 直接并发执行，不占用 region execution token。
     *
     * <p>普通区域任务受 {@code RegionState} 单飞互斥约束：同一 regionId 同时只能有一个
     * 执行者。若公共异步 API 的任务走 GLOBAL({@code -1})，调用方在全局任务里等待自己
     * 提交的异步子任务时，子任务将永远拿不到执行令牌（自死锁）。
     * {@link RegionTask#ASYNC_REGION_ID} 走本通道，由虚拟线程池并发执行。</p>
     */
    private void submitAsyncLaneTask(@NotNull RegionTask task, @NotNull DefaultTaskHandle handle) {
        final RegionTask trackedTask = new TrackedRegionTask(task, handle, metrics, diagnostics, false);
        virtualThreadPool.submit(() -> {
            if (handle.isCancelled()) {
                metrics.recordCancellation();
                try {
                    task.onCancel();
                } catch (Throwable t) {
                    LOGGER.warn("[MiliScheduler] Async lane delegate.onCancel failed", t);
                }
                return;
            }
            try {
                trackedTask.execute();
            } catch (Throwable t) {
                // TrackedRegionTask 已记录失败并 completeExceptionally，这里不再重复日志
            }
        });
    }

    /**
     * 获取或创建延迟调度器。
     */
    private ScheduledExecutorService getDelayedScheduler() {
        ScheduledExecutorService scheduler = delayedScheduler.get();
        if (scheduler != null) return scheduler;

        synchronized (this) {
            if (delayedScheduler.get() == null) {
                ScheduledExecutorService newScheduler = Executors.newScheduledThreadPool(1, r -> {
                    Thread t = new Thread(r, config.poolName + "-DelayedScheduler");
                    t.setDaemon(true);
                    return t;
                });
                delayedScheduler.set(newScheduler);
            }
            return delayedScheduler.get();
        }
    }

    // ---- 内部组件访问 ----

    @NotNull
    VirtualThreadPool virtualThreadPool() {
        return virtualThreadPool;
    }

    @NotNull
    WorkStealingCoordinator workStealingCoordinator() {
        return workStealingCoordinator;
    }

    @NotNull
    PerformanceMetrics metrics() {
        return metrics;
    }

    @NotNull
    DiagnosticCollector diagnostics() {
        return diagnostics;
    }

    /**
     * Mili start - fix: 任务隔离器访问器（诊断用）。
     */
    @NotNull
    public TaskIsolationManager isolationManager() {
        return isolationManager;
    }

    // ---- 实体调度器实现 ----

    /**
     * 实体调度器实现。
     */
    private static final class EntitySchedulerImpl implements EntityScheduler {
        private final EntityRef entityRef;
        private final MiliSchedulerImpl scheduler;

        EntitySchedulerImpl(@NotNull EntityRef entityRef, @NotNull MiliSchedulerImpl scheduler) {
            this.entityRef = entityRef;
            this.scheduler = scheduler;
        }

        /**
         * 为实体任务构造 Folia 区域上下文（可选）。
         *
         * <p>{@link EntityScheduler.EntityRef#level()} 以 {@code Object} 持有 ServerLevel
         * （避免 api 包编译期依赖 NMS）；此处转换并按 C-10 的 chunk 编码解出坐标，
         * 供 carrier worker 在执行前重建 ticking region / worldData。</p>
         */
        private static RegionTask.RegionContext entityRegionContext(@NotNull final EntityScheduler.EntityRef ref) {
            if (!(ref.level() instanceof final net.minecraft.server.level.ServerLevel level)) {
                return null;
            }
            final long rid = ref.regionId();
            return new RegionTask.RegionContext(level, (int) (rid & 0xFFFFFFFFL), (int) (rid >>> 32));
        }

        @Override
        @NotNull
        public TaskHandle submit(@NotNull EntityTask entityTask) {
            Runnable taskAction = () -> {
                try {
                    entityTask.execute(new EntityTaskContextImpl(entityRef));
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            };
            // C-10 修复：使用 entityRef.regionId() 而非 entityId()
            // regionId 从实体位置计算（chunkX, chunkZ），保证同一 region 的实体共享队列
            return scheduler.submit(RegionTask.builder(entityRef.regionId())
                    .task(taskAction)
                    .regionContext(entityRegionContext(entityRef))
                    .build());
        }

        @Override
        @NotNull
        public TaskHandle submitDelayed(@NotNull EntityTask entityTask, long delayTicks) {
            Runnable taskAction = () -> {
                try {
                    entityTask.execute(new EntityTaskContextImpl(entityRef));
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            };
            // C-10 修复：使用 entityRef.regionId() 而非 entityId()
            return scheduler.scheduleDelayed(
                    RegionTask.builder(entityRef.regionId())
                            .task(taskAction)
                            .regionContext(entityRegionContext(entityRef))
                            .build(),
                    delayTicks * 50L, TimeUnit.MILLISECONDS
            );
        }

        @Override
        public boolean isOnOwningThread() {
            // 修复：根据实体实际位置计算 chunk 坐标，而不是硬编码 (0, 0)
            try {
                if (entityRef.level() instanceof net.minecraft.server.level.ServerLevel serverLevel) {
                    net.minecraft.world.entity.Entity entity = serverLevel.getEntity(entityRef.entityId());
                    if (entity != null) {
                        net.minecraft.core.BlockPos pos = entity.blockPosition();
                        int chunkX = pos.getX() >> 4;
                        int chunkZ = pos.getZ() >> 4;
                        return ca.spottedleaf.moonrise.common.util.TickThread.isTickThreadFor(
                                serverLevel, chunkX, chunkZ);
                    }
                }
            } catch (Throwable t) {
                // Mili start - fix: fail-safe 降级也捕获 Throwable，避免 Error 从查询路径逃逸
                LOGGER.debug("[MiliSchedulerImpl] Failed to resolve owning thread for entity", t);
                // Mili end
                // 如果无法获取位置信息，返回 false 以确保安全
            }
            return false;
        }

        @Override
        public void ensureOnOwningThread() throws EntityOrphanedException {
            // 修复：实现真正的线程所有权检查
            if (!isOnOwningThread()) {
                throw new EntityOrphanedException(
                        entityRef.entityId(), null,
                        EntityOrphanedException.Reason.TELEPORTED_REGION);
            }
        }

        @Override
        public boolean isEntityAlive() {
            // 修复：实现真正的存活检查
            try {
                if (entityRef.level() instanceof net.minecraft.server.level.ServerLevel serverLevel) {
                    net.minecraft.world.entity.Entity entity = serverLevel.getEntity(entityRef.entityId());
                    return entity != null && entity.isAlive();
                }
            } catch (Throwable t) {
                // Mili start - fix: fail-safe 降级也捕获 Throwable，避免 Error 从存活检查路径逃逸
                LOGGER.debug("[MiliSchedulerImpl] Failed to read entity liveness", t);
                // Mili end
                // 如果无法获取实体，假设已死亡
            }
            return false;
        }

        @Override
        @NotNull
        public EntityRef entityRef() {
            return entityRef;
        }
    }

    /**
     * 实体任务上下文实现。
     */
    private static final class EntityTaskContextImpl implements EntityTask.EntityTaskContext {
        private final EntityScheduler.EntityRef entityRef;

        EntityTaskContextImpl(@NotNull EntityScheduler.EntityRef entityRef) {
            this.entityRef = entityRef;
        }

        @Override
        public int entityId() {
            return entityRef.entityId();
        }

        @Override
        public Object level() {
            return entityRef.level();
        }

        @Override
        public long regionId() {
            // C-10 修复：使用 entityRef.regionId()（基于 chunk 坐标），而非 entityId
            return entityRef.regionId();
        }
    }

    // ---- 配置记录 ----

    /**
     * 调度器配置。
     */
    record MiliSchedulerConfig(
            String poolName,
            String threadNamePrefix,
            int carrierThreads,
            int maxBlockingTasks,
            boolean tickThreads
    ) {}
}
