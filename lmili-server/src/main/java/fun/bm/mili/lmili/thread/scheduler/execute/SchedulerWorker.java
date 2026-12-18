package fun.bm.mili.lmili.thread.scheduler.execute;

import com.mojang.logging.LogUtils;
import fun.bm.mili.lmili.thread.scheduler.MiliTickThread;
import fun.bm.mili.lmili.thread.scheduler.api.RegionTask;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

/**
 * 调度器 Worker 线程 —— 从 WorkStealingCoordinator 获取任务并执行。
 *
 * <p><b>调度架构定位（权威）</b>：本类是<b>全 Mili 唯一权威任务调度器</b>
 * {@code MiliScheduler}（唯一实现 {@code MiliSchedulerImpl}，唯一持有者
 * {@code MiliSchedulerHolder}）的 worker 池，也是唯一参与调度决策的执行面
 * （region tick 入口、DAG 节点路由、插件任务、跨 region 转发）。
 * 注意：{@code thread/runtime/UnifiedRuntimeWorker}（原与此类同名，已重命名）
 * 是 region 内并行 chunk slice 的<b>受隔离执行器</b>，不是第二个调度器。
 * 全局架构见 {@code fun.bm.mili.lmili.thread.scheduler.SchedulingArchitecture}。</p>
 *
 * <h3>R2-01/R2-03 修复</h3>
 * <ul>
 *   <li>通过 {@link WorkStealingCoordinator.PollResult} 获取 ExecutionToken</li>
 *   <li>任务完成后调用 {@link WorkStealingCoordinator.PollResult#release()} 释放 token</li>
 *   <li>阻塞任务通过 {@link WorkStealingCoordinator.PollResult#transferTo(int)} 转移 token</li>
 * </ul>
 *
 * <h3>RISK-01 修复</h3>
 * <p>Worker 在执行 task 前，调用 {@link MiliTickThread#setRegionOwnership(long, long)} 把
 * token 携带的 regionId + generation 写入当前 worker 线程。MiliTickThread.ownsRegion()
 * 在执行 region 数据访问时被检查。任何被伪造的 TickThread 身份（generation=0 或
 * ownedRegionId 不匹配）都会被 {@link MiliTickThread#verifyRegionOwnership(long)} 抛出
 * IllegalStateException，从而阻止 region 并发执行。
 *
 * <p>阻塞任务的 token 由 BlockingWorker 接管；BlockingWorker 释放时也会调用
 * clearRegionOwnership。
 */
public final class SchedulerWorker implements Runnable {

    private static final Logger LOGGER = LogUtils.getLogger();

    private final int workerId;
    private final WorkStealingCoordinator coordinator;
    private final BlockingTaskIsolation blockingIsolation;

    private volatile Thread workerThread;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final AtomicBoolean parked = new AtomicBoolean(false);

    private long tasksExecuted = 0;
    private long totalExecutionTimeNanos = 0;

    public SchedulerWorker(int workerId,
                           WorkStealingCoordinator coordinator,
                           BlockingTaskIsolation blockingIsolation) {
        this.workerId = workerId;
        this.coordinator = coordinator;
        this.blockingIsolation = blockingIsolation;
    }

    public void start() {
        Thread thread = new Thread(this, "MiliScheduler-Worker-" + workerId);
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

    @Override
    public void run() {
        LOGGER.debug("[Worker-{}] Started", workerId);

        while (running.get()) {
            try {
                // 1. 获取下一个任务（包含 ExecutionToken）
                WorkStealingCoordinator.PollResult result = coordinator.poll(workerId);

                if (result == null) {
                    parkLoop();
                    continue;
                }

                RegionTask task = result.task;
                long regionId = task.regionId();
                long startNanos = System.nanoTime();

                // RISK-08/09/10/20 修复：执行前强制 ownership 三因素验证。
                //
                // 校验 token 与 task 的三因素一致：
                //   (1) token.regionId == task.regionId                  （RISK-20：handle 与 node 不匹配）
                //   (2) token.generation == regionState.generation        （RISK-12：stale token/旧任务复活）
                //   (3) token.owner == workerId                          （RISK-09：worker steal 跨 ownership）
                // 任意一项不匹配：取消 task + 释放 token，绝不执行 task。
                if (!verifyOwnership(result, task, workerId)) {
                    LOGGER.warn("[Worker-{}] Ownership violation (cancelling task): token.regionId={} task.regionId={} "
                                    + "token.gen={} region.gen={} token.owner={} workerId={}",
                            workerId,
                            result.regionId(), task.regionId(),
                            result.generation(), result.regionGeneration(),
                            result.ownerId(), workerId);
                    try {
                        task.onCancel();
                    } catch (Throwable t) {
                        // Mili start - fix: ownership 违规清理路径上的 onCancel 承担 plugin 侧收尾，
                        // 失败被吞会让清理泄漏不可见（上层已记 ownership violation，这里补一条留痕）。
                        LOGGER.warn("[Worker-{}] onCancel failed during ownership violation cleanup", workerId, t);
                        // Mili end
                    }
                    try {
                        result.release();
                    } catch (Throwable t) {
                        // Mili start - fix: token 释放失败 = 该 region 槽位泄漏，可能逐步拖垮调度容量；必须留痕。
                        LOGGER.warn("[Worker-{}] token release failed (possible region slot leak)", workerId, t);
                        // Mili end
                    }
                    tasksExecuted++;
                    totalExecutionTimeNanos += System.nanoTime() - startNanos;
                    continue;
                }

                // Mili start - fix: 任务隔离的最终防线 —— 槽位已绑定到别的线程时，
                // 说明本任务属于被隔离 region，绝不在此线程执行（污染任务留在原线程，
                // 后续任务由新建的专属线程接替）。
                Thread boundThread = result.ownerThread();
                if (boundThread != null && boundThread != Thread.currentThread()) {
                    LOGGER.warn("[Worker-{}] Slot owner mismatch (bound={}, current={}) — "
                                    + "region #{} is isolated, skipping stolen task",
                            workerId, boundThread.getName(), Thread.currentThread().getName(), regionId);
                    try {
                        task.onCancel();
                    } catch (Throwable t) {
                        LOGGER.warn("[Worker-{}] onCancel failed during isolation skip", workerId, t);
                    }
                    try {
                        result.release();
                    } catch (Throwable t) {
                        LOGGER.warn("[Worker-{}] token release failed during isolation skip", workerId, t);
                    }
                    tasksExecuted++;
                    totalExecutionTimeNanos += System.nanoTime() - startNanos;
                    continue;
                }

                // RISK-01：取出 token 后立即把 ownership 写到当前线程。
                // blocking task 不写在这里 —— 它会通过 transferTo 由 BlockingWorker 接管 token，
                // ownership 的写入也由 BlockingWorker 负责（见 BlockingTaskIsolation）。
                boolean wroteOwnership = false;

                try {
                    if (task.isBlocking()) {
                        // R2-03 修复：将 ExecutionToken 转移给 BlockingWorker
                        // BlockingWorker 完成任务后会释放 token
                        blockingIsolation.executeBlocking(task, result, workerId);
                    } else {
                        // RISK-01：执行前先把 token ownership 写入当前 worker 线程
                        writeOwnership(result);
                        wroteOwnership = true;
                        // 重建 Folia 区域上下文（若任务携带）；仅在本线程确实绑定时才清除，
                        // 避免误清任务自身（如 region tick 路径）建立的上下文
                        final boolean boundFoliaContext = bindFoliaRegionContext(task);
                        try {
                            // 普通任务：直接执行，完成后释放 token
                            task.execute();
                        } finally {
                            if (boundFoliaContext) {
                                clearFoliaRegionContext();
                            }
                        }
                    }
                } catch (Throwable t) {
                    // Mili start - fix: 任务执行异常按项目约定提升为 Throwable 捕获，
                    // 防止 OOM/StackOverflow 等 Error 穿透 worker 循环造成线程静默死亡
                    LOGGER.error("[Worker-{}] Error executing task for region #{}",
                            workerId, regionId, t);
                    // Mili end
                } finally {
                    // 释放 token（如果是非阻塞任务；阻塞任务已由 BlockingWorker 释放）
                    if (!task.isBlocking()) {
                        result.release();
                        // RISK-01：释放 token 后清除 ownership
                        if (wroteOwnership) {
                            clearOwnership();
                        }
                    }
                    tasksExecuted++;
                    totalExecutionTimeNanos += System.nanoTime() - startNanos;
                }

            } catch (Throwable t) {
                // Mili start - fix: 循环级兜底改为 Throwable —— Error 逃逸出 run()
                // 会让本 worker 线程直接终止且池不补充（与 UnifiedRuntimeWorker 同约定）
                LOGGER.error("[Worker-{}] Unexpected error in worker loop", workerId, t);
                // Mili end
                LockSupport.parkNanos(1_000_000);
            }
        }

        // Worker 退出时确保不残留 ownership
        clearOwnership();
        LOGGER.debug("[Worker-{}] Stopped (executed {} tasks)", workerId, tasksExecuted);
    }

    /**
     * RISK-08/09/10/20 修复：执行前 ownership 三因素校验。
     *
     * <p>两套规则：
     * <ul>
     *   <li><b>GLOBAL 任务</b>（task.regionId == -1L）：不需要 region ownership，
     *       只需校验 token 也是 GLOBAL（regionId == -1L）。</li>
     *   <li><b>Region 任务</b>（task.regionId >= 0）：必须同时满足：
     *     <ul>
     *       <li>token.regionId == task.regionId</li>
     *       <li>token.generation == regionState.generation（防 stale）</li>
     *       <li>token.owner == workerId（防 steal）</li>
     *     </ul>
     *   </li>
     * </ul>
     *
     * <p>任意一项失败返回 false，调用者必须取消 task 并释放 token，绝不执行。</p>
     */
    private static boolean verifyOwnership(WorkStealingCoordinator.PollResult result,
                                           RegionTask task, int workerId) {
        long taskRegionId = task.regionId();
        long tokenRegionId = result.regionId();
        long tokenGen = result.generation();
        long regionGen = result.regionGeneration();
        int tokenOwner = result.ownerId();

        // GLOBAL 任务：只要求 token 也是 GLOBAL（避免偷窃执行权）。
        // 注意：GLOBAL 任务没有 region ownership，所以也不校验 owner/generation。
        if (taskRegionId == -1L) {
            return tokenRegionId == -1L;
        }

        // Region 任务：三因素校验
        if (tokenRegionId != taskRegionId) {
            return false; // RISK-20：handle 与 node regionId 不匹配
        }
        if (tokenGen != regionGen) {
            return false; // RISK-12：region 已重新生成，token stale
        }
        return tokenOwner == workerId; // RISK-09：worker ownership 校验
    }

    /**
     * 为携带 {@link RegionTask.RegionContext} 的任务在当前 carrier 线程上重建 Folia 区域上下文。
     *
     * <p>公共 API（{@code runAt} / {@code forEntity}）提交的区域任务原本只在
     * {@link MiliTickThread#setRegionOwnership(long, long)} 上写入了 regionId + generation，
     * 并未建立 Folia 上游所需的 {@code currentTickingRegion} /
     * {@code currentTickingWorldRegionizedData}。任务体内一旦调用
     * {@code Level#getCurrentWorldData()}（如 {@code getBlockState}）或触发实体线程检查，
     * 就会抛 NPE / IllegalStateException。这里按 chunk 坐标从 regioniser 取回真实
     * {@code ThreadedRegion} 与当前世界的 {@code RegionizedWorldData} 并绑定。</p>
     *
     * <p>仅对非阻塞的 carrier 任务生效（阻塞池与全局异步车道不经过此路径）。
     * chunk 未加载（region == null）时保持无上下文，语义与既有行为一致，仅留告警。</p>
     */
    private boolean bindFoliaRegionContext(@NotNull final RegionTask task) {
        if (!(task.regionContext() instanceof final RegionTask.RegionContext context)) {
            return false;
        }
        if (!(Thread.currentThread() instanceof final MiliTickThread miliThread)) {
            return false;
        }
        final var region = context.level().regioniser.getRegionAtUnsynchronised(context.chunkX(), context.chunkZ());
        if (region == null) {
            LOGGER.warn("[Worker-{}] Region context unavailable for chunk ({}, {}) in {}, task runs without Folia context",
                    workerId, context.chunkX(), context.chunkZ(), context.level().getWorld().getName());
            return false;
        }
        // RegionizedData#get() 依赖当前线程的 currentTickingRegion，必须先建立区域再取世界数据
        miliThread.setTickingRegion(region, null);
        final var worldData = context.level().worldRegionData.get();
        if (worldData == null) {
            // Mili start - fix（S-09）：上面已执行 setTickingRegion(region, null)，
            // 此处必须回滚这次部分绑定，否则残留的 currentTickingRegion 会污染本线程后续任务。
            miliThread.clearTickingRegion();
            // Mili end
            LOGGER.warn("[Worker-{}] WorldRegionData absent for chunk ({}, {}) in {}, task runs without Folia context",
                    workerId, context.chunkX(), context.chunkZ(), context.level().getWorld().getName());
            return false;
        }
        miliThread.setTickingRegion(region, worldData);
        return true;
    }

    /**
     * 清除 {@link #bindFoliaRegionContext} 绑定的 Folia 区域上下文。
     */
    private void clearFoliaRegionContext() {
        if (Thread.currentThread() instanceof final MiliTickThread miliThread) {
            miliThread.clearTickingRegion();
        }
    }

    /**
     * RISK-01 修复：把 PollResult 持有的 token ownership 写入当前 worker 线程。
     *
     * <p>只有当前线程是 MiliTickThread 时才写入（否则 Folia 线程安全检查
     * 也无法将该线程识别为合法 tickThread）。非 TickThread 模式下，线程类型
     * 校验在 Folia 端不会通过，因此也不需要 ownership 写入。</p>
     */
    private void writeOwnership(WorkStealingCoordinator.PollResult result) {
        Thread self = Thread.currentThread();
        if (self instanceof MiliTickThread mtt) {
            // 通过反射 / 受控 API 从 PollResult 拿到 token 的 regionId + generation
            // 为了避免暴露 token 内部状态，PollResult 提供 getRegionId()/getGeneration()
            mtt.setRegionOwnership(result.regionId(), result.generation());
        }
    }

    private void clearOwnership() {
        Thread self = Thread.currentThread();
        if (self instanceof MiliTickThread mtt) {
            mtt.clearRegionOwnership();
        }
    }

    private void parkLoop() {
        if (coordinator.totalPendingTasks() > 0) return;
        parked.set(true);
        coordinator.markWorkerParked(workerId);
        if (coordinator.totalPendingTasks() > 0) {
            parked.set(false);
            coordinator.markWorkerUnparked(workerId);
            return;
        }
        LockSupport.park(this);
        parked.set(false);
        coordinator.markWorkerUnparked(workerId);
    }

    public long tasksExecuted() { return tasksExecuted; }
    public long totalExecutionTimeNanos() { return totalExecutionTimeNanos; }
    public long averageExecutionTimeNanos() {
        return tasksExecuted > 0 ? totalExecutionTimeNanos / tasksExecuted : 0;
    }

    @Override
    public String toString() {
        return "SchedulerWorker-" + workerId +
                "{executed=" + tasksExecuted + ", avgTimeNs=" + averageExecutionTimeNanos() + "}";
    }
}
