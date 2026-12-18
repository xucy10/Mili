package fun.bm.mili.lmili.thread.scheduler.isolation;

import com.mojang.logging.LogUtils;
import fun.bm.mili.config.modules.experiment.RegionTickPoolConfig;
import fun.bm.mili.lmili.thread.scheduler.MiliTickThread;
import fun.bm.mili.lmili.thread.scheduler.api.RegionTask;
import fun.bm.mili.lmili.thread.scheduler.execute.RegionQueue;
import fun.bm.mili.lmili.thread.scheduler.execute.RegionState;
import fun.bm.mili.lmili.thread.scheduler.execute.WorkStealingCoordinator;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/**
 * 任务隔离器 —— 「单个任务拖垮全局」的运行时防线。
 *
 * <h3>问题背景</h3>
 * <p>Mili 的全局任务面由固定数量的 carrier 线程消费（见
 * {@code MiliSchedulerHolder#getOrCreate}，至少 2 条）。当一个超大 region 的
 * 并行 slice 任务涌入共享队列，或某个任务长时间占用 carrier 时，其余 region 的
 * 干净任务会一起排队 —— 表现为全服 TPS 坍缩。与此同时 4s 级的 tick 超时预算
 * 被耗尽，而 {@code cancel} 无法传播到已提交的 DAG 节点，残留任务继续挤占
 * carrier，形成零完成的死亡循环。</p>
 *
 * <h3>机制</h3>
 * <pre>
 * ① 采样：ChunkTickDispatcher 每轮 tick 后上报耗时 / 是否超时 / 是否零完成
 * ② 判定：同一 region 连续「中慢速」达到阈值 → 判定为污染
 * ③ 隔离：为该 region 新建一条专属线程，并把 RegionState 的执行槽位重绑到它
 * ④ 接管：该 region 的后续（非污染）任务只能由专属线程获取执行；
 *         污染任务仍留在原线程上跑完，不受打断
 * ⑤ 退场：region 注销 / 调度器关闭 / 长时间空闲时解绑并回收线程，region 回归全局池
 * </pre>
 *
 * <h3>为什么污染任务可以安全地留在原线程</h3>
 * <p>{@link RegionState.ExecutionToken} 一旦签发，执行权就已归属该线程；重绑槽位
 * 只影响「下一次谁可以 acquire」。旧 token 释放时的
 * {@code compareAndSet(旧线程, null)} 在槽位已是新线程时失败，因此不会误清新绑定，
 * 也不需要在污染任务仍在运行时抢占它 —— 这正是「污染留在原地、干净任务迁走」
 * 得以成立的关键。</p>
 */
public final class TaskIsolationManager {

    private static final Logger LOGGER = LogUtils.getLogger();

    /**
     * 隔离线程使用的伪 worker id（仅用于 token owner 标记，不参与 carrier 池索引）。
     */
    public static final int ISOLATION_OWNER_ID = -3;

    /** 计数器的健康重置宽限（纳秒）：超过此时长没有新样本则清零。 */
    private static final long COUNTER_RESET_NS = 5_000_000_000L;

    private final WorkStealingCoordinator coordinator;
    private final boolean tickThreads;
    private final String threadNamePrefix;

    private final ConcurrentHashMap<Long, IsolationSession> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, SlowTickCounter> slowCounters = new ConcurrentHashMap<>();
    private final AtomicInteger threadSeq = new AtomicInteger(1);

    /**
     * 全局单例引用 —— 由 {@code MiliSchedulerImpl} 构造时注册，供不同包的
     * {@code ChunkTickDispatcher} 上报采样，避免反向依赖调度器实现类。
     */
    private static volatile TaskIsolationManager INSTANCE;

    public TaskIsolationManager(@NotNull final WorkStealingCoordinator coordinator,
                                final boolean tickThreads,
                                @NotNull final String threadNamePrefix) {
        this.coordinator = coordinator;
        this.tickThreads = tickThreads;
        this.threadNamePrefix = threadNamePrefix;
        INSTANCE = this;
        LOGGER.info("[TaskIsolation] Manager created (tickThreads={}, prefix={})",
                tickThreads, threadNamePrefix);
    }

    /**
     * 注册全局引用（幂等）。
     */
    public void activate() {
        INSTANCE = this;
    }

    /**
     * 获取当前全局管理器（可能为 null —— 调度器尚未创建或已关闭）。
     */
    @Nullable
    public static TaskIsolationManager current() {
        return INSTANCE;
    }

    /**
     * 清除全局引用（调度器关闭时调用）。
     */
    public static void clearInstance() {
        INSTANCE = null;
    }

    // ---- 采样与判定 ----

    /**
     * 上报一次 region tick 的结果样本。
     *
     * @param elapsedNanos 本轮 tick 总耗时
     * @param timedOut     本轮是否超时
     * @param zeroComplete 本轮是否「零完成」（expected &gt; 0 且 completed == 0）
     */
    public void onRegionTickSample(final long regionId,
                                   final long elapsedNanos,
                                   final boolean timedOut,
                                   final boolean zeroComplete) {
        if (!RegionTickPoolConfig.taskIsolationEnabled) {
            return;
        }
        if (regionId < 0L) {
            return; // GLOBAL / ASYNC 车道不参与隔离
        }
        if (isIsolated(regionId)) {
            noteActivity(regionId);
            return;
        }

        final long slowMs = Math.max(1L, RegionTickPoolConfig.taskIsolationSlowMs);
        final boolean slow = timedOut || elapsedNanos >= slowMs * 1_000_000L;
        if (!slow) {
            final SlowTickCounter counter = slowCounters.get(regionId);
            if (counter != null) {
                counter.recordHealthy();
            }
            return;
        }

        final SlowTickCounter counter = slowCounters.computeIfAbsent(regionId, SlowTickCounter::new);
        // 零完成比单纯慢更危险：使用更短的触发阈值
        final int configured = Math.max(1, RegionTickPoolConfig.taskIsolationAfterSlowTicks);
        final int threshold = zeroComplete ? Math.min(2, configured) : configured;
        final int hits = counter.recordSlow(zeroComplete);
        if (hits >= threshold) {
            LOGGER.warn("[TaskIsolation] Region #{} flagged as polluted: consecutive slow ticks={} "
                            + "(zeroComplete={}, elapsedMs={}, timeout={}) — isolating",
                    regionId, hits, zeroComplete, elapsedNanos / 1_000_000L, timedOut);
            isolate(regionId);
        } else {
            LOGGER.debug("[TaskIsolation] Region #{} slow sample {}/{} (zeroComplete={})",
                    regionId, hits, threshold, zeroComplete);
        }
    }

    /**
     * 隔离指定 region：新建专属线程并重绑执行槽位。
     *
     * @return true 若本次调用实际建立了隔离会话
     */
    public boolean isolate(final long regionId) {
        if (!RegionTickPoolConfig.taskIsolationEnabled || regionId < 0L) {
            return false;
        }
        if (isIsolated(regionId)) {
            return false;
        }
        final RegionQueue queue = coordinator.getQueue(regionId);
        if (queue == null) {
            LOGGER.debug("[TaskIsolation] Region #{} has no queue yet — skip isolation", regionId);
            return false;
        }

        final IsolationSession session = new IsolationSession(regionId, queue);
        if (sessions.putIfAbsent(regionId, session) != null) {
            return false; // 并发重复触发
        }

        final Thread thread = newIsolationThread(regionId, session);
        if (thread == null) {
            sessions.remove(regionId, session);
            return false;
        }
        session.threadRef.set(thread);

        // 关键顺序：先重绑槽位，再启动线程。
        // 此后该 region 的后续任务只能被这条专属线程取走；
        // 原线程上正在执行的污染任务不受影响，其 token 释放不会清除新绑定。
        final Thread previous = queue.regionState().rebindOwnerThread(thread);
        session.started.set(true);
        thread.start();

        LOGGER.warn("[TaskIsolation] Region #{} isolated → dedicated thread {} (previous slot owner: {})",
                regionId, thread.getName(), previous != null ? previous.getName() : "none");
        return true;
    }

    /**
     * 解除隔离 —— 停止专属线程并把执行槽位交还全局池。
     */
    public void release(final long regionId) {
        final IsolationSession session = sessions.remove(regionId);
        slowCounters.remove(regionId);
        final RegionQueue queue = coordinator.getQueue(regionId);
        if (queue != null) {
            final Thread thread = session != null ? session.threadRef.get() : null;
            if (thread != null) {
                queue.regionState().clearOwnerThreadIf(thread);
            }
        }
        if (session != null) {
            session.shutdown();
        }
    }

    /**
     * 该 region 当前是否处于隔离状态。
     */
    public boolean isIsolated(final long regionId) {
        return sessions.containsKey(regionId);
    }

    /**
     * 当前隔离会话数量（诊断用）。
     */
    public int isolatedCount() {
        return sessions.size();
    }

    /**
     * 关闭所有隔离会话（调度器关闭时调用）。
     */
    public void shutdown() {
        for (final Long regionId : sessions.keySet()) {
            release(regionId);
        }
        sessions.clear();
        slowCounters.clear();
        clearInstance();
        LOGGER.info("[TaskIsolation] Manager shutdown");
    }

    /**
     * 隔离线程有任务在执行时刷新活动时间（避免忙时被误判空闲而退出）。
     */
    private void noteActivity(final long regionId) {
        final IsolationSession session = sessions.get(regionId);
        if (session != null) {
            session.lastTaskNanos.set(System.nanoTime());
        }
    }

    // ---- 专属线程 ----

    @Nullable
    private Thread newIsolationThread(final long regionId, @NotNull final IsolationSession session) {
        final String name = threadNamePrefix + "-Isolated-" + regionId + "-" + threadSeq.getAndIncrement();
        final Runnable body = () -> runIsolationLoop(regionId, session);
        try {
            if (tickThreads) {
                return new MiliTickThread(body, name);
            }
            final Thread t = new Thread(body, name);
            t.setDaemon(true);
            return t;
        } catch (Throwable t) {
            LOGGER.error("[TaskIsolation] Failed to create isolation thread for region #{}", regionId, t);
            return null;
        }
    }

    /**
     * 专属线程主循环 —— 只服务被隔离 region 的后续任务。
     *
     * <p>不经过 {@code coordinator.poll(workerId)}：专属线程没有 carrier workerId，
     * 直接对目标 {@link RegionQueue} 申请执行权。这样它既不会去抢全局工作池的活，
     * 也不会被其他 carrier 抢走本 region 的任务（槽位已重绑）。</p>
     */
    private void runIsolationLoop(final long regionId, @NotNull final IsolationSession session) {
        final Thread self = Thread.currentThread();
        final RegionQueue queue = session.queue;
        final RegionState state = queue.regionState();
        LOGGER.debug("[TaskIsolation] Dedicated thread {} started for region #{}", self.getName(), regionId);

        while (session.running.get() && state.isActive()) {
            try {
                final RegionState.ExecutionToken token =
                        state.tryAcquireExecution(ISOLATION_OWNER_ID, self);
                if (token == null) {
                    // 污染任务仍在旧线程执行，或暂无任务可取
                    parkIso(session);
                    continue;
                }

                final RegionTask task = queue.pop();
                if (task == null) {
                    token.release();
                    parkIso(session);
                    continue;
                }

                session.lastTaskNanos.set(System.nanoTime());
                try {
                    if (self instanceof MiliTickThread mtt) {
                        mtt.setRegionOwnership(token.regionId(), token.generation());
                    }
                    task.execute();
                } catch (Throwable t) {
                    LOGGER.error("[TaskIsolation] Isolated task failed in region #{} ({})",
                            regionId, task.name(), t);
                } finally {
                    if (self instanceof MiliTickThread mtt) {
                        mtt.clearRegionOwnership();
                    }
                    token.release();
                }
            } catch (Throwable t) {
                LOGGER.error("[TaskIsolation] Unexpected error in dedicated thread for region #{}",
                        regionId, t);
                LockSupport.parkNanos(1_000_000L);
            }

            // 空闲退场：队列空且长时间无任务 → 解绑并退出，让 region 回归全局池，
            // 避免污染消失后隔离线程长期滞留。
            if (session.running.get() && queue.approximateSize() == 0 && !state.isRunning()) {
                final long idleTimeoutMs = Math.max(1000L, RegionTickPoolConfig.taskIsolationIdleTimeoutMs);
                if (System.nanoTime() - session.lastTaskNanos.get() > idleTimeoutMs * 1_000_000L) {
                    if (state.clearOwnerThreadIf(self)) {
                        LOGGER.info("[TaskIsolation] Region #{} idle — releasing dedicated thread {}",
                                regionId, self.getName());
                    }
                    session.running.set(false);
                }
            }
        }

        // 退出前确保解绑，避免槽位永久指向已死线程
        state.clearOwnerThreadIf(self);
        session.running.set(false);
        sessions.remove(regionId, session);
        LOGGER.debug("[TaskIsolation] Dedicated thread {} stopped for region #{}", self.getName(), regionId);
    }

    /**
     * 专属线程的有限等待 —— 提交者通过 unparkOneWorker 无法唤醒专属线程，
     * 这里用短 park 轮询（被隔离 region 本就允许更慢的响应）。
     */
    private void parkIso(final IsolationSession session) {
        if (!session.running.get()) return;
        LockSupport.parkNanos(500_000L); // 0.5ms
    }

    // ---- 会话与计数 ----

    /**
     * 一个 region 的隔离会话。
     */
    private static final class IsolationSession {
        final long regionId;
        final RegionQueue queue;
        final AtomicReference<Thread> threadRef = new AtomicReference<>(null);
        final AtomicLong lastTaskNanos = new AtomicLong(System.nanoTime());
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicBoolean started = new AtomicBoolean(false);

        IsolationSession(final long regionId, @NotNull final RegionQueue queue) {
            this.regionId = regionId;
            this.queue = queue;
        }

        void shutdown() {
            running.set(false);
            final Thread thread = threadRef.get();
            if (thread != null) {
                // 中断只是加速退出；循环本身以 running 标志为准
                thread.interrupt();
                try {
                    thread.join(2000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                // Mili start - fix（S-14）：join 超时 ≠ 线程已退出。
                // 不响应中断的任务可能仍在跑，必须留痕而不是静默当作已停止。
                if (thread.isAlive()) {
                    LOGGER.warn("[TaskIsolation] Dedicated thread {} for region #{} still alive "
                                    + "after shutdown join timeout (interrupt-ignoring task?)",
                            thread.getName(), regionId);
                }
            }
        }
    }

    /**
     * 连续慢 tick 计数（带健康重置）。
     */
    private static final class SlowTickCounter {
        final long regionId;
        final AtomicLong consecutiveSlow = new AtomicLong(0);
        final AtomicLong lastSampleNanos = new AtomicLong(System.nanoTime());

        SlowTickCounter(final long regionId) {
            this.regionId = regionId;
        }

        synchronized int recordSlow(final boolean zeroComplete) {
            final long now = System.nanoTime();
            if (now - lastSampleNanos.get() > COUNTER_RESET_NS) {
                consecutiveSlow.set(0);
            }
            lastSampleNanos.set(now);
            return (int) consecutiveSlow.incrementAndGet();
        }

        synchronized void recordHealthy() {
            final long now = System.nanoTime();
            if (now - lastSampleNanos.get() > COUNTER_RESET_NS) {
                consecutiveSlow.set(0);
            }
            lastSampleNanos.set(now);
            consecutiveSlow.set(0);
        }
    }
}
