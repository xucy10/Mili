package fun.bm.mili.lmili.thread.runtime;

import com.mojang.logging.LogUtils;
import org.slf4j.Logger;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

/**
 * 切片执行 Worker —— 从本地 {@link SliceWorkQueue} 获取任务并执行。
 *
 * <p><b>调度架构定位（重要 —— 消除「调度器有两套」的历史歧义）</b>：
 * 本类是 {@link UnifiedRuntime}（region 内并行 chunk slice 执行器）的私有 worker，
 * <b>不是</b>调度器，也<b>不参与</b>任务调度决策。全 Mili 唯一权威的任务调度机制是
 * {@link fun.bm.mili.lmili.thread.scheduler.api.MiliScheduler}（唯一实现
 * {@code MiliSchedulerImpl}，唯一持有者
 * {@link fun.bm.mili.lmili.thread.scheduler.MiliSchedulerHolder}，其 worker 是
 * {@code fun.bm.mili.lmili.thread.scheduler.execute.SchedulerWorker}）。</p>
 *
 * <p>本类之所以存在独立 worker 池，是因为 region 内并行 chunk slice 必须与
 * region tick 执行线程分离：若 slice 走共享 MiliScheduler 的 region 队列，
 * 会被排队到当前正在执行 region tick 的同一个 ExecutionToken 持有者后面，
 * 造成「region tick 等 slice、slice 等 token」的死锁。因此它是一个受隔离的
 * 执行面，而调度决策仍全部由权威 MiliScheduler 完成。</p>
 *
 * <p><b>重命名历史</b>：本类原名 {@code SchedulerWorker}（与权威
 * {@code thread/scheduler/execute/SchedulerWorker} 完全同名、同签名），是历史
 * 「调度器有两套」误判的首要来源，现更名为 {@code UnifiedRuntimeWorker}。</p>
 *
 * <p>P1 增强：
 * <ul>
 *   <li>使用 {@link SliceWorkQueue} 作为本地队列</li>
 *   <li>使用 {@link WorkerUtilization} 追踪利用率指标</li>
 *   <li>LIFO 本地执行 + FIFO 窃取</li>
 * </ul>
 *
 * <h3>线程模型</h3>
 * <ul>
 *   <li>Worker 线程从本地队列 pop 任务执行</li>
 *   <li>其他 Worker 从本地队列 steal 任务</li>
 * </ul>
 */
public final class UnifiedRuntimeWorker implements Runnable {

    private static final Logger LOGGER = LogUtils.getLogger();

    private final int workerId;
    private final SliceWorkQueue<RuntimeTask> localQueue;
    private final WorkerUtilization utilization;
    private final UnifiedRuntime runtime;

    private volatile Thread workerThread;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final AtomicBoolean parked = new AtomicBoolean(false);

    /** 最后一次窃取的时间（纳秒） */
    private long lastStealTimeNanos = 0;

    /** 最后一次窃取来源 */
    private int lastStealFromWorkerId = -1;

    public UnifiedRuntimeWorker(int workerId, UnifiedRuntime runtime) {
        this.workerId = workerId;
        this.runtime = runtime;
        this.localQueue = new SliceWorkQueue<>(workerId);
        this.utilization = new WorkerUtilization(workerId);
    }

    public void start() {
        Thread thread = new Thread(this, "MiliRuntime-Worker-" + workerId);
        thread.setDaemon(true);
        this.workerThread = thread;
        thread.start();
    }

    public void stop() {
        running.set(false);
        unpark();
    }

    public void unpark() {
        if (parked.compareAndSet(true, false)) {
            LockSupport.unpark(workerThread);
        }
    }

    public boolean isRunning() { return running.get(); }
    public int workerId() { return workerId; }
    public SliceWorkQueue<RuntimeTask> localQueue() { return localQueue; }
    public WorkerUtilization utilization() { return utilization; }
    public Thread getWorkerThread() { return workerThread; }

    @Override
    public void run() {
        LOGGER.debug("[Worker-{}] Started", workerId);

        while (running.get()) {
            try {
                // 1. 尝试从本地队列获取任务
                RuntimeTask task = localQueue.pop();

                if (task == null) {
                    // 2. 本地队列为空，尝试窃取
                    task = tryStealFromOtherWorkers();
                }

                if (task == null) {
                    // 3. 没有任务，进入 park
                    parkLoop();
                    continue;
                }

                // 4. 执行任务
                executeTask(task);

            } catch (Throwable t) {
                // 修复：此前 catch Exception —— OOM/StackOverflow 等 Error 会杀死 worker
                // 线程且池不补充（与项目"调度线程 catch(Throwable) 加固"约定一致）
                LOGGER.error("[Worker-{}] Unexpected error in worker loop", workerId, t);
                LockSupport.parkNanos(1_000_000);
            }
        }

        LOGGER.debug("[Worker-{}] Stopped (executed {} tasks)", workerId, utilization.getTasksExecuted());
    }

    /**
     * 执行任务并记录指标。
     */
    private void executeTask(RuntimeTask task) {
        long startNanos = System.nanoTime();
        try {
            task.execute();
            long elapsed = System.nanoTime() - startNanos;
            utilization.recordTaskExecution(elapsed);
        } catch (Throwable t) {
            // Mili start - fix: slice 执行异常按约定捕获 Throwable，防止 Error 逃逸杀死 worker 线程
            long elapsed = System.nanoTime() - startNanos;
            utilization.recordTaskExecution(elapsed);
            LOGGER.error("[Worker-{}] Error executing task {}", workerId, task.taskId(), t);
            // Mili end
        }
    }

    /**
     * 尝试从其他 Worker 窃取任务。
     */
    private RuntimeTask tryStealFromOtherWorkers() {
        UnifiedRuntimeWorker[] workers = runtime.getWorkers();
        if (workers == null || workers.length <= 1) return null;

        // 随机选择窃取目标（避免所有 Worker 同时窃取同一目标）
        int startIndex = (int) (System.nanoTime() % workers.length);

        for (int i = 0; i < workers.length; i++) {
            int targetIndex = (startIndex + i) % workers.length;
            UnifiedRuntimeWorker target = workers[targetIndex];

            // 跳过自己和未运行的 Worker
            if (target == this || !target.isRunning()) continue;

            RuntimeTask stolen = target.localQueue.steal();
            if (stolen != null) {
                utilization.recordStealSuccess(target.workerId);
                lastStealTimeNanos = System.nanoTime();
                lastStealFromWorkerId = target.workerId;
                return stolen;
            } else {
                utilization.recordStealFailure();
            }
        }

        return null;
    }

    private void parkLoop() {
        long parkStart = System.nanoTime();

        // 先检查是否有新任务提交
        if (runtime.hasPendingTasks()) {
            return;
        }

        parked.set(true);
        runtime.markWorkerParked(workerId);

        // 双重检查
        if (runtime.hasPendingTasks()) {
            parked.set(false);
            runtime.markWorkerUnparked(workerId);
            return;
        }

        LockSupport.park(this);

        parked.set(false);
        runtime.markWorkerUnparked(workerId);

        // 记录空闲时间
        long idleNanos = System.nanoTime() - parkStart;
        if (idleNanos > 0) {
            utilization.recordIdle(idleNanos);
        }
    }

    /**
     * 提交任务到本地队列。
     */
    public void submitLocal(RuntimeTask task) {
        localQueue.push(task);
        utilization.updateQueueDepth(localQueue.size());
        unpark();
    }

    /**
     * 提交任务到指定 Worker 的队列。
     */
    public static void submitToWorker(RuntimeTask task, UnifiedRuntimeWorker worker) {
        worker.submitLocal(task);
    }

    @Override
    public String toString() {
        return "UnifiedRuntimeWorker-" + workerId +
                "{util=" + String.format("%.1f%%", utilization.getUtilization() * 100) +
                ", tasks=" + utilization.getTasksExecuted() +
                ", queueDepth=" + localQueue.size() + "}";
    }
}
