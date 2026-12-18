package fun.bm.mili.lmili.thread.regiontick.executor;

import fun.bm.mili.lmili.thread.regiontick.RegionTickContext;
import fun.bm.mili.lmili.thread.regiontick.dag.CompiledDag;
import fun.bm.mili.lmili.thread.regiontick.dag.DagExecutionState;
import fun.bm.mili.lmili.thread.scheduler.tick.TickContext;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntList;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * 非阻塞 DAG 执行引擎。
 *
 * <p>相比原有 {@code RegionDagExecutor} 的核心改进：
 * <ul>
 *   <li><b>零阻塞</b>：不使用 {@link java.util.concurrent.CountDownLatch}，region tick 线程永不阻塞</li>
 *   <li><b>回调驱动</b>：节点完成后自动触发就绪的后继节点</li>
 *   <li><b>CompletableFuture 集成</b>：与现代 Java 异步编程模型无缝衔接</li>
 * </ul>
 *
 * <h3>执行流程：</h3>
 * <pre>
 * 1. 创建 TaskHandle（用于追踪整体完成状态）
 * 2. 获取就绪节点（入度为 0），提交到 Executor
 * 3. 节点执行完毕 → 回调：
 *    a. 递减所有后继节点的入度
 *    b. 如果后继入度降为 0 → 提交执行
 *    c. 标记节点完成
 * 4. 所有节点完成 → TaskHandle 完成
 * </pre>
 *
 * <h3>性能目标：</h3>
 * <ul>
 *   <li>调度延迟：&lt;10μs（vs 原方案 ~100μs）</li>
 *   <li>零 tick 分配：热路径无对象分配</li>
 * </ul>
 */
public final class DagExecutionEngine {

    private static final Logger LOGGER = LoggerFactory.getLogger(DagExecutionEngine.class);

    /**
     * 执行编译后的 DAG。
     *
     * <p>此方法立即返回 {@link TaskHandle}，不阻塞调用者。
     * 调用者可选择：
     * <ul>
     *   <li>忽略返回值（fire-and-forget）</li>
     *   <li>{@link TaskHandle#await()} 等待所有节点完成</li>
     *   <li>{@link TaskHandle#thenRun(Runnable)} 注册完成回调</li>
     *   <li>{@link TaskHandle#completion()} 获取 CompletionStage 用于非阻塞观察</li>
 * </ul>
     *
     * @param dag                  编译后的 DAG（不可变）
     * @param nodeScheduler        节点路由器（按 regionId 路由到正确的执行路径）
     * @param tick                 当前 tick 数
     * @param currentRegionContext 当前 region tick 上下文（用于路由决策）
     * @return TaskHandle 用于追踪完成状态
     */
    public @NotNull TaskHandle execute(
            final @NotNull CompiledDag dag,
            final @NotNull NodeScheduler nodeScheduler,
            final long tick,
            final @NotNull RegionTickContext currentRegionContext
    ) {
        return execute(dag, nodeScheduler, tick, currentRegionContext, null, null);
    }

    /**
     * 执行编译后的 DAG，并连接到 {@link TickContext} 的 barrier。
     *
     * <p>当所有 DAG 节点完成后，会自动完成 tick barrier。</p>
     *
     * @param dag                  编译后的 DAG（不可变）
     * @param nodeScheduler        节点路由器
     * @param tick                 当前 tick 数
     * @param currentRegionContext 当前 region tick 上下文
     * @param tickCtx              tick 上下文（可为 null）
     * @return TaskHandle 用于追踪完成状态
     */
    public @NotNull TaskHandle execute(
            final @NotNull CompiledDag dag,
            final @NotNull NodeScheduler nodeScheduler,
            final long tick,
            final @NotNull RegionTickContext currentRegionContext,
            final @Nullable TickContext tickCtx
    ) {
        return execute(dag, nodeScheduler, tick, currentRegionContext, tickCtx, null);
    }

    /**
     * 执行编译后的 DAG，并携带本次 slice 执行的运行时输入。
     *
     * <p>Mili 扩展：节点需要拿到本次的 worker / slice / context 才能真正执行 tick 工作，
     * 否则 DAG 只能空转（详见 {@link fun.bm.mili.lmili.thread.regiontick.RegionTickSliceExecution}）。</p>
     *
     * @param sliceExecution 本次 slice 执行输入（可为 null —— 节点需自行处理）
     */
    public @NotNull TaskHandle execute(
            final @NotNull CompiledDag dag,
            final @NotNull NodeScheduler nodeScheduler,
            final long tick,
            final @NotNull RegionTickContext currentRegionContext,
            final @Nullable TickContext tickCtx,
            final @Nullable fun.bm.mili.lmili.thread.regiontick.RegionTickSliceExecution sliceExecution
    ) {
        int nodeCount = dag.nodeCount();
        if (nodeCount == 0) {
            if (tickCtx != null) {
                tickCtx.complete();
            }
            return TaskHandle.completed();
        }

        // 创建追踪句柄
        TaskHandle handle = new TaskHandle(nodeCount);

        // 使用 DagExecutionState 替代 int[]，保证原子递减
        DagExecutionState state = new DagExecutionState(dag);

        // 注册到 tick barrier（如果提供了 tick context）
        if (tickCtx != null) {
            tickCtx.register();
        }

        // 初始就绪节点（入度为 0）
        IntList readyNodes = findReadyNodes(dag, state);

        if (readyNodes.isEmpty()) {
            LOGGER.warn("DAG has {} nodes but no ready nodes (possible cycle)", nodeCount);
            handle.fail(new IllegalStateException("DAG has no ready nodes"));
            if (tickCtx != null) {
                tickCtx.reportFailure(new IllegalStateException("DAG has no ready nodes"));
                tickCtx.complete();
            }
            return handle;
        }

        // 派发所有初始就绪节点
        for (int nodeId : readyNodes) {
            submitNode(dag, nodeScheduler, handle, state, nodeId, tick, currentRegionContext, tickCtx,
                    sliceExecution);
        }

        return handle;
    }

    /**
     * 提交单个节点执行（通过 NodeScheduler 路由）。
     *
     * <p><b>路由策略</b>：节点派发改为通过 {@link NodeScheduler}，按 regionId
     * 路由 —— 同 region 节点在当前线程同步执行，
     * 跨 region 节点通过 Bukkit 主线程调度器路由到目标 region。</p>
     *
     * <p>节点执行完成后，会自动：
     * <ol>
     *   <li>递减所有后继节点的入度（原子操作）</li>
     *   <li>将新就绪的节点通过 NodeScheduler 派发</li>
     *   <li>标记当前节点完成</li>
     * </ol>
     */
    private void submitNode(
            final CompiledDag dag,
            final NodeScheduler nodeScheduler,
            final TaskHandle handle,
            final DagExecutionState state,
            final int nodeId,
            final long tick,
            final @NotNull RegionTickContext currentRegionContext,
            final @Nullable TickContext tickCtx,
            final @Nullable fun.bm.mili.lmili.thread.regiontick.RegionTickSliceExecution sliceExecution
    ) {
        if (handle.isCancelled() || state.isCancelled()) {
            return; // 已取消，不再提交新节点
        }

        final long declaredRegionId = dag.regionId(nodeId);

        // Mili start - fix: 动态节点在编译期固化为 DYNAMIC_REGION_ID，此处解析为运行期
        // 真实 region，使每个 region 的 chunk tick 走各自 Region Worker 并行执行，而不是一律
        // 落入 token=-1 的全局单飞队列。缺失有效 region（如全局 tick 上下文）时退化为 GLOBAL，
        // 保持既有安全语义。
        final long nodeRegionId;
        if (declaredRegionId == CompiledDag.DYNAMIC_REGION_ID) {
            final long liveRegionId = currentRegionContext.regionId;
            nodeRegionId = liveRegionId > 0L ? liveRegionId : CompiledDag.GLOBAL_REGION_ID;
        } else {
            nodeRegionId = declaredRegionId;
        }

        // 构造节点 body 之前，校验"节点 regionId 与当前 region 上下文"
        // 的一致性约束。这是一个轻量级检查（只读 currentRegionContext.regionId），
        // 真正的路由由 NodeScheduler 强制：
        //   - SameRegionNodeScheduler 只接受同 region + global
        //   - CompositeNodeScheduler 按 regionId 路由跨 region 节点
        // 这里再加一层防御：若节点 regionId 不合法（< 0 且既非 GLOBAL 也非 DYNAMIC），直接拒绝。
        if (nodeRegionId < 0 && nodeRegionId != CompiledDag.GLOBAL_REGION_ID) {
            LOGGER.error("[DAG] Illegal regionId {} for node {} — refusing to dispatch",
                    nodeRegionId, nodeId);
            state.markFailed();
            handle.fail(new IllegalStateException(
                    "DAG node " + nodeId + " has illegal regionId " + nodeRegionId));
            return;
        }

        // 构造节点 body：执行节点逻辑 + 后继节点派发
        final Runnable rawBody = () -> {
            if (handle.isCancelled() || state.isCancelled()) {
                return; // 执行前再次检查取消状态
            }

            // C2-3 修复：在 body 真正执行前验证当前 worker 持有目标 region 的 ownership
            // （或节点本身是 GLOBAL_REGION_ID —— 全局节点不绑定任何 region）。
            // 防止"未持有 token 的线程误执行 region-owned body"。
            // SchedulerWorker 在写入 ownedRegionId 后才调用 task.execute()，此校验是
            // "ownership token 必须真实绑定到当前 region"的硬性兜底；失败时把 DAG fail，
            // 完成阶段以异常结束，调用方必能观察到失败（不会静默继续）。
            if (nodeRegionId != CompiledDag.GLOBAL_REGION_ID) {
                fun.bm.mili.lmili.thread.scheduler.MiliTickThread self =
                        fun.bm.mili.lmili.thread.scheduler.MiliTickThread.currentOrNull();
                if (self == null || !self.ownsRegion(nodeRegionId)) {
                    IllegalStateException ownershipViolation = new IllegalStateException(
                            "[DAG] Ownership violation: thread " + Thread.currentThread().getName()
                                    + " does not own region #" + nodeRegionId
                                    + " required by DAG node " + nodeId);
                    LOGGER.error("[DAG] Refusing to execute node {} — {}", nodeId, ownershipViolation.getMessage());
                    state.markFailed();
                    handle.fail(ownershipViolation);
                    if (tickCtx != null) {
                        tickCtx.reportFailure(ownershipViolation);
                    }
                    return;
                }
            }

            try {
                // 创建执行上下文
                DagExecutionContextImpl ctx = new DagExecutionContextImpl(nodeId, tick, sliceExecution);

                // 执行节点逻辑
                dag.executor(nodeId).execute(ctx);
            } catch (Throwable t) {
                LOGGER.error("Error executing DAG node {}", nodeId, t);
                state.markFailed();
                handle.fail(t);
                if (tickCtx != null) {
                    tickCtx.reportFailure(t);
                }
                // 节点失败，不再提交后继节点
                return;
            }

            // 检查是否已失败/取消
            if (handle.isCancelled() || state.isCancelled()) {
                return;
            }

            // 节点完成，原子递减后继节点入度
            IntList successors = dag.successors(nodeId);
            try {
                for (int i = 0; i < successors.size(); i++) {
                    int succId = successors.getInt(i);
                    // 原子递减入度 —— 多个 predecessor 可能同时完成
                    // 只有最后一个将入度降为 0 的线程才会提交该后继节点
                    if (state.decrementDependency(succId)) {
                        // 入度降为 0，派发后继节点（通过 NodeScheduler 路由）
                        submitNode(dag, nodeScheduler, handle, state, succId, tick, currentRegionContext, tickCtx,
                                sliceExecution);
                    }
                }
            } catch (Throwable dispatchFailure) {
                // P0-1：后继节点派发失败（例如共享 MiliScheduler 在 DAG 执行中途关闭，
                // NodeScheduler 抛 DagSchedulerUnavailableException）。
                // body 在 worker 线程上执行时，此异常绝不能逃逸 —— 否则 DAG 完成阶段
                // 永远不会触发（节点既未完成也未失败），join() 永久挂起 = 静默吞 tick。
                // 这里显式 fail 整个 DAG，完成阶段以异常结束，调用方必能观察到失败。
                LOGGER.error("Failed to dispatch successor nodes of DAG node {} — failing DAG", nodeId, dispatchFailure);
                state.markFailed();
                handle.fail(dispatchFailure);
                if (tickCtx != null) {
                    tickCtx.reportFailure(dispatchFailure);
                }
                return;
            }

            // 标记完成
            handle.signalNodeComplete(nodeId);

            // 所有节点完成时，完成 tick barrier
            if (state.nodeCompleted() && tickCtx != null) {
                tickCtx.complete();
            }
        };

        // Mili start - fix（S-10）：包一层「已启动/已退出」记账。
        // fail() 不再让 completion() 立刻异常完成 —— 只有等所有已启动节点真正退出后，
        // 未启动节点的 Future 才一并异常收尾，避免上层在节点仍改世界时结束 Generation。
        final Runnable body = () -> {
            handle.markNodeStarted(nodeId);
            try {
                rawBody.run();
            } finally {
                handle.signalNodeComplete(nodeId);
            }
        };
        // Mili end

        // 通过 NodeScheduler 派发 —— 按 regionId 自动路由
        try {
            nodeScheduler.dispatch(nodeId, nodeRegionId, body, currentRegionContext);
        } catch (SameRegionNodeScheduler.CrossRegionExecutionException cee) {
            // 内部断言失败：SameRegionNodeScheduler 不应收到跨 region 节点
            LOGGER.error("DAG node routing assertion failed: {}", cee.getMessage(), cee);
            state.markFailed();
            handle.fail(cee);
            if (tickCtx != null) {
                tickCtx.reportFailure(cee);
            }
        } catch (Throwable t) {
            LOGGER.error("Failed to dispatch DAG node {}", nodeId, t);
            state.markFailed();
            handle.fail(t);
            if (tickCtx != null) {
                tickCtx.reportFailure(t);
            }
        }
    }

    /**
     * 查找所有入度为 0 的节点。
     */
    private @NotNull IntList findReadyNodes(final CompiledDag dag, final DagExecutionState state) {
        IntList ready = new IntArrayList();
        for (int i = 0; i < dag.nodeCount(); i++) {
            if (state.remainingDependencies(i) == 0) {
                ready.add(i);
            }
        }
        return ready;
    }

    // ==================== 内部类 ====================

    /**
     * DAG 执行上下文实现。
     */
    private static final class DagExecutionContextImpl implements CompiledDag.DagExecutionContext {
        private final int nodeId;
        private final long currentTick;
        @Nullable
        private final fun.bm.mili.lmili.thread.regiontick.RegionTickSliceExecution execution;

        DagExecutionContextImpl(final int nodeId, final long currentTick,
                                final @Nullable fun.bm.mili.lmili.thread.regiontick.RegionTickSliceExecution execution) {
            this.nodeId = nodeId;
            this.currentTick = currentTick;
            this.execution = execution;
        }

        @Override
        public int nodeId() {
            return nodeId;
        }

        @Override
        public long currentTick() {
            return currentTick;
        }

        @Override
        public @Nullable fun.bm.mili.lmili.thread.regiontick.RegionTickSliceExecution execution() {
            return this.execution;
        }
    }

    // ==================== TaskHandle ====================

    /**
     * 任务句柄 — 用于追踪 DAG 执行的整体完成状态。
     *
     * <p>与 {@link CompletableFuture} 类似，但专为 DAG 执行设计：
     * <ul>
     *   <li>轻量级，无额外的 Executor 调度开销</li>
     *   <li>支持异步回调（非阻塞）</li>
     *   <li>支持等待完成（仅用于需要同步等待的场景）</li>
     * </ul>
     */
    public static final class TaskHandle {

        /** 所有节点的 Future */
        private final CompletableFuture<Void> allDone;

        /** 剩余待完成的节点数 */
        private final AtomicInteger remaining;

        /** 总节点数（用于调试） */
        private final int totalNodes;

        /** 节点级完成的 Future 数组 */
        private final CompletableFuture<Void>[] nodeFutures;

        /** 是否已失败 */
        private volatile Throwable failure;

        /**
         * Mili start - fix（S-10）：已开始执行（body 已进入）的节点数。
         * fail 时只有等它们全部退出，completion() 才能以异常完成。
         */
        private final java.util.concurrent.atomic.AtomicInteger runningNodes =
                new java.util.concurrent.atomic.AtomicInteger();
        /** 节点 body 是否已启动（与 signal 配对记账）。 */
        private final java.util.concurrent.atomic.AtomicIntegerArray started;
        /** 节点是否已登记终态（幂等）。 */
        private final java.util.concurrent.atomic.AtomicIntegerArray signalled;

        @SuppressWarnings("unchecked")
        TaskHandle(final int totalNodes) {
            this.totalNodes = totalNodes;
            this.remaining = new AtomicInteger(totalNodes);
            this.nodeFutures = new CompletableFuture[totalNodes];
            this.started = new java.util.concurrent.atomic.AtomicIntegerArray(totalNodes);
            this.signalled = new java.util.concurrent.atomic.AtomicIntegerArray(totalNodes);

            // 初始化每个节点的 Future
            for (int i = 0; i < totalNodes; i++) {
                nodeFutures[i] = new CompletableFuture<>();
            }

            // 所有节点完成时的 Future
            this.allDone = CompletableFuture.allOf(nodeFutures);
        }

        /**
         * 创建一个已完成的空 TaskHandle（用于空 DAG）。
         */
        static TaskHandle completed() {
            TaskHandle handle = new TaskHandle(0);
            // 空 DAG：allDone 已经完成（allOf 无参数）
            return handle;
        }

        /**
         * 获取完成阶段 —— 非阻塞观察 DAG 完成状态。
         *
         * <p>DAG 完成必须可观察，不能 fire-and-forget。
         *
         * @return 完成阶段，在所有节点完成时完成
         */
        public @NotNull CompletionStage<Void> completion() {
            return allDone;
        }

        /** 标记节点 body 已开始执行（由派发外壳调用）。 */
        void markNodeStarted(final int nodeId) {
            started.set(nodeId, 1);
            runningNodes.incrementAndGet();
        }

        /**
         * 标记节点完成（幂等）。
         *
         * <p>Mili start - fix（S-10）：若 DAG 已失败，则该节点的 Future 以异常收尾；
         * 并且只有当最后一个运行中的节点退出后，才把从未启动的节点 Future 一并异常收尾，
         * 使 {@link #completion()} 真正反映「所有已启动节点都已退出」。</p>
         *
         * @param nodeId 完成的节点 ID
         */
        void signalNodeComplete(final int nodeId) {
            finishNode(nodeId);
            if (started.get(nodeId) == 1 && runningNodes.decrementAndGet() == 0) {
                finishPendingNodesExceptionally();
            }
        }

        /** 以当前 failure（可能为 null）结算单个节点 Future；返回 true 表示本次是首次登记。 */
        private boolean finishNode(final int nodeId) {
            if (!signalled.compareAndSet(nodeId, 0, 1)) {
                return false;
            }
            final CompletableFuture<Void> future = nodeFutures[nodeId];
            final Throwable t = this.failure;
            if (t != null) {
                future.completeExceptionally(t);
            } else {
                future.complete(null);
            }
            remaining.decrementAndGet();
            return true;
        }

        /** 把所有尚未登记终态（即从未启动）的节点以当前 failure 异常收尾。 */
        private void finishPendingNodesExceptionally() {
            final Throwable t = this.failure;
            if (t == null) {
                return;
            }
            for (int i = 0; i < totalNodes; i++) {
                finishNode(i);
            }
        }

        /**
         * 标记执行失败。
         *
         * <p>Mili start - fix（S-10）：不再立即把所有节点 Future 置为异常完成。
         * 从未启动的节点可以立刻收尾；但<b>已经在执行</b>的节点必须等其自然退出，
         * 否则 completion() 会先于节点体结束，上层可能在节点仍修改世界时终结 Generation。</p>
         *
         * @param throwable 失败原因
         */
        void fail(final Throwable throwable) {
            this.failure = throwable;
            if (runningNodes.get() == 0) {
                finishPendingNodesExceptionally();
            }
        }

        /**
         * 取消执行 —— 标记为已取消，阻止后续节点提交。
         *
         * <p>Mili start - fix（S-10）：与 {@link #fail} 同策略，不欺骗 completion()。</p>
         */
        public void cancel() {
            fail(new java.util.concurrent.CancellationException("DAG execution cancelled"));
        }

        /**
         * 检查是否已取消/失败。
         */
        boolean isCancelled() {
            return failure != null || allDone.isCancelled();
        }

        /**
         * 等待所有节点完成（阻塞方法）。
         *
         * <p>仅在必须同步等待时使用，一般推荐使用 {@link #thenRun(Runnable)}。
         *
         * @throws Throwable 如果执行过程中发生异常
         */
        public void await() throws Throwable {
            allDone.join();
            if (failure != null) {
                throw failure;
            }
        }

        /**
         * 注册完成回调（非阻塞）。
         *
         * @param callback 所有节点完成后执行的回调
         * @return this（链式调用）
         */
        public @NotNull TaskHandle thenRun(final @NotNull Runnable callback) {
            allDone.thenRun(callback);
            return this;
        }

        /**
         * 注册每个节点完成的回调。
         *
         * @param nodeId   关注的节点 ID
         * @param callback 节点完成后执行的回调
         * @return this（链式调用）
         */
        public @NotNull TaskHandle whenNodeComplete(final int nodeId, final @NotNull Runnable callback) {
            CompletableFuture<Void> future = nodeFutures[nodeId];
            if (future != null) {
                future.thenRun(callback);
            }
            return this;
        }

        /**
         * 获取总节点数。
         */
        public int totalNodes() {
            return totalNodes;
        }

        /**
         * 获取剩余未完成节点数。
         */
        public int remainingNodes() {
            return remaining.get();
        }

        /**
         * 检查是否所有节点都已完成。
         */
        public boolean isDone() {
            return remaining.get() == 0;
        }

        /**
         * 获取所有节点完成的 Future。
         *
         * <p>用于与现有 CompletableFuture 代码集成。
         */
        public @NotNull CompletableFuture<Void> allDoneFuture() {
            return allDone;
        }
    }
}
