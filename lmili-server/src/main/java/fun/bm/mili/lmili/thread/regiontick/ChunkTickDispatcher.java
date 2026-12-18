package fun.bm.mili.lmili.thread.regiontick;

import com.mojang.logging.LogUtils;
import fun.bm.mili.config.modules.experiment.RegionTickPoolConfig;
import fun.bm.mili.lmili.enums.EnumChunkParallelMode;
import fun.bm.mili.lmili.thread.runtime.AdaptiveSlicer;
import fun.bm.mili.lmili.thread.runtime.RegionSliceTask;
import fun.bm.mili.lmili.thread.runtime.RuntimeTask;
import fun.bm.mili.lmili.thread.runtime.SliceCostCalculator;
import fun.bm.mili.lmili.thread.runtime.UnifiedRuntime;
import fun.bm.mili.lmili.thread.runtime.UnifiedRuntimeHolder;
import fun.bm.mili.lmili.thread.runtime.generation.TickGeneration;
import fun.bm.mili.lmili.thread.runtime.metrics.RuntimeMetrics;
import fun.bm.mili.lmili.thread.scheduler.isolation.TaskIsolationManager;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.TickRegions;
import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Chunk Tick 分派器 —— 管理 region 内部的并行 chunk tick。
 *
 * <p>根据配置与区域 chunk 数量决定执行策略：
 * <ul>
 *   <li>chunk-parallel-mode = serial：无论 chunk 数多少，region 内全部 chunk 严格串行
 *       （与 Folia 原版 tick 语义一致 —— 红石/时序敏感服使用）</li>
 *   <li>chunk-parallel-mode = parallel（默认）且 chunk 数低于 parallelismThreshold：
 *       单线程同步执行（无调度开销）</li>
 *   <li>parallel 且 virtual 模式：多 virtual thread 并行执行 slices</li>
 *   <li>parallel 且 platform 模式：分发给 worker 队列执行</li>
 * </ul>
 *
 * <h3>Generation 保证</h3>
 * <ul>
 *   <li>每个 slice 创建时绑定 generationId</li>
 *   <li>完成时使用 generationId 验证</li>
 *   <li>超时/cancel 不会影响新 Generation</li>
 * </ul>
 *
 * <h3>稳定性保证</h3>
 * <ul>
 *   <li>所有路径都有 try-finally 保护，确保 tick 状态始终恢复</li>
 *   <li>超时后进入 DRAINING → CANCELLED 状态机</li>
 *   <li>单个 slice 失败不影响其他 slice 执行</li>
 *   <li>资源泄漏防护：asyncCatcher 引用计数始终正确释放</li>
 * </ul>
 */
public final class ChunkTickDispatcher {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final long SLOW_TICK_THRESHOLD_MS = 50;
    // Tick 间隔：50ms (20 TPS)
    private static final long TICK_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(50);

    /**
     * Mili start - fix: 零完成熔断阈值 —— 同一 region 连续多少轮「零完成」后降级为单 slice。
     */
    private static final int ZERO_COMPLETE_DEGRADE_THRESHOLD = 2;

    /**
     * Mili start - fix(P1): 超时后等待 straggler slice 终止的上限（<< 一个 tick 周期）。
     * cancel(true) 只是中断请求；若不等它真正结束就允许下一 generation 开始，
     * 旧 slice 会与新 generation 并发写同一批 chunk（跨代数据竞争）。
     */
    private static final long STRAGGLER_FENCE_NS = TimeUnit.MILLISECONDS.toNanos(150);
    // Mili end

    private final WorkerPoolManager poolManager;
    private final int parallelismThreshold;
    private final int sliceSize;
    private final AsyncCatcherManager asyncCatcherManager;
    private final RegionDiagnostics diagnostics;

    // P1: Adaptive Slicer 用于动态 slice 大小调整
    private final AdaptiveSlicer adaptiveSlicer;
    private final ConcurrentHashMap<Long, AdaptiveSlicer.RegionAdaptiveSlicer> regionSlicers = new ConcurrentHashMap<>();

    // 并行 chunk tick 追踪
    private final ConcurrentHashMap<Long, CompletableFuture<Void>> pendingChunkFutures = new ConcurrentHashMap<>();

    // 全局统计
    private final AtomicInteger totalTimeouts = new AtomicInteger(0);
    private final AtomicInteger totalErrors = new AtomicInteger(0);

    /**
     * Mili start - fix: 零完成熔断器 —— 连续多轮「零完成」的 region 降级为单 slice，
     * 避免它继续向全局 carrier 队列倾倒大量并行 slice 而拖垮其它 region。
     */
    private final ConcurrentHashMap<Long, ZeroCompleteTracker> zeroCompleteTrackers
            = new ConcurrentHashMap<>();

    // ---- 修复：定期清理 stale pendingChunkFutures 的计数器 ----
    private volatile long lastCleanupTime = 0;
    private static final long CLEANUP_INTERVAL_MS = 30_000; // 30 秒清理一次

    public ChunkTickDispatcher(WorkerPoolManager poolManager,
                                int parallelismThreshold,
                                int sliceSize,
                                AsyncCatcherManager asyncCatcherManager,
                                RegionDiagnostics diagnostics) {
        this.poolManager = poolManager;
        this.parallelismThreshold = parallelismThreshold;
        this.sliceSize = sliceSize;
        this.asyncCatcherManager = asyncCatcherManager;
        this.diagnostics = diagnostics;
        this.adaptiveSlicer = new AdaptiveSlicer();
    }

    /**
     * 清理已完成的 pendingChunkFutures 条目，防止内存泄漏。
     * 在 dispatch 方法中定期调用。
     */
    private void cleanupStaleFutures() {
        long now = System.currentTimeMillis();
        if (now - lastCleanupTime < CLEANUP_INTERVAL_MS) {
            return;
        }
        lastCleanupTime = now;
        // 移除已完成的 futures
        pendingChunkFutures.entrySet().removeIf(entry -> {
            CompletableFuture<Void> future = entry.getValue();
            return future == null || future.isDone();
        });
    }

    /**
     * 分派 region chunk tick 任务 —— 主入口。
     *
     * <p>此方法在 region tick 线程上调用，会阻塞直到所有 chunk tick 完成或超时。</p>
     */
    public void dispatch(@NotNull final RegionTickContext context) {
        if (context.regionId == 0L) return;

        // 修复：定期清理 stale pendingChunkFutures
        cleanupStaleFutures();

        var chunks = context.getOwnedChunks();
        int chunkCount = chunks.size();
        if (chunkCount == 0) return;

        long startNanos = System.nanoTime();
        // 修复：region 内并行模式可切换（experiment.region_tick_pool.chunk-parallel-mode）。
        // serial 模式给红石/时序敏感服一个与 Folia 原版语义一致的选项，同时保留
        // 共享 worker 池与虚拟线程的调度收益 —— 这是"两个身份"的支点。
        // 每次 dispatch 都读配置，热重载即时生效。
        final boolean serialMode =
                RegionTickPoolConfig.chunkParallelMode == EnumChunkParallelMode.SERIAL;
        final String modeLabel = serialMode ? "serial"
                : poolManager.isVirtualThreadMode() ? "virtual" : "platform";
        boolean tickTimedOut = false;
        // Mili start - fix: 零完成降级 —— 连续多轮零完成的 region 不再走并行切片，
        // 改为单 slice 串行，立即减少对全局 carrier 队列的压力。
        final boolean degraded = isDegraded(context.regionId);
        try {
            if (serialMode || degraded || chunkCount < parallelismThreshold) {
                if (degraded && !serialMode && chunkCount >= parallelismThreshold) {
                    LOGGER.warn("[RegionTickPool] Region #{} degraded to single-slice "
                                    + "after consecutive zero-completion ticks", context.regionId);
                }
                tickTimedOut = !dispatchSingleSlice(context, chunks.toLongArray());
            } else if (poolManager.isVirtualThreadMode()) {
                tickTimedOut = !dispatchParallelVirtual(context, chunks.toLongArray());
            } else {
                tickTimedOut = !dispatchParallelPlatform(context, chunks.toLongArray());
            }
        } catch (Throwable throwable) {
            diagnostics.recordError();
            totalErrors.incrementAndGet();
            LOGGER.error("[RegionTickPool] dispatchTick failed for region #{}", context.regionId, throwable);
            // 确保 tick 状态恢复
            context.forceReset();
        } finally {
            long elapsed = System.nanoTime() - startNanos;
            diagnostics.recordTick(elapsed);

            // P4 接入：把本次 region tick 喂给 RuntimeMetrics 全指标链
            //（P50/P95/P99、TPS 窗口）。此前 RuntimeMetrics 从未被构造，整条链是断的。
            final RuntimeMetrics runtimeMetrics = UnifiedRuntimeHolder.metrics();
            if (runtimeMetrics != null) {
                runtimeMetrics.recordTick(elapsed, tickTimedOut);
            }

            // 慢 tick 告警
            long elapsedMs = elapsed / 1_000_000;
            if (elapsedMs > SLOW_TICK_THRESHOLD_MS) {
                LOGGER.warn("[RegionTickPool] SLOW tick in region #{}: {}ms (chunks={}, mode={})",
                        context.regionId, elapsedMs, chunkCount, modeLabel);

                // P4 接入：长尾 Tick 结构化事件（§12，soft/hard 预算在装配期设定）。
                // 此前 DiagnosticsHolder 永远为 null，record() 全部静默丢弃。
                fun.bm.mili.lmili.runtime.diagnostics.DiagnosticsHolder.record(
                        diagnostics.getTotalTicksDispatched(), context.regionId,
                        Thread.currentThread(), "chunk-tick:" + modeLabel, elapsed,
                        fun.bm.mili.lmili.thread.runtime.diagnostics.LongTailTickDiagnostics.BlockingReason.UNKNOWN,
                        0L, 0, 0L, 0, false, 0);
            }

            // Mili start - fix: 零完成采样 → 降级熔断 + 任务隔离上报。
            final boolean zeroComplete = context.isLastTickZeroCompletion();
            updateZeroCompleteTracker(context.regionId, zeroComplete);
            final TaskIsolationManager isolator = TaskIsolationManager.current();
            if (isolator != null && context.regionId >= 0L) {
                isolator.onRegionTickSample(context.regionId, elapsed, tickTimedOut, zeroComplete);
            }
            // Mili end

            // 诊断日志（按配置间隔输出，0 为禁用）
            final int statsInterval = fun.bm.mili.config.modules.experiment.RegionTickPoolConfig.statsLogInterval;
            if (statsInterval > 0) {
                long total = diagnostics.getTotalTicksDispatched();
                if (total % statsInterval == 0L) {
                    LOGGER.info("[RegionTickPool] Stats: total_ticks={}, errors={}, timeouts={}, max_tick_ms={}, pending={}",
                            total, diagnostics.getTotalErrors(), totalTimeouts.get(),
                            diagnostics.getMaxTickDurationMs(), pendingChunkFutures.size());
                }
            }
        }
    }

    /**
     * 单 slice 同步 tick —— 小 region 专用。
     *
     * <p>P0-2 重构：移除内部 {@code executeSlice().join()} 的 region tick 线程阻塞。
     * 改为：提交 DAG → 立即返回；调用 {@code awaitTickCompletion()} 在统一的 slice
     * barrier 上等待 DAG 完成回调驱动 {@code arriveSlice}。这正是计划 §2.2 要求的
     * "submit DAG → continue → Completion Barrier" 语义。</p>
     */
    private boolean dispatchSingleSlice(@NotNull final RegionTickContext context, final long[] chunkArray) {
        long deadline = System.nanoTime() + TICK_INTERVAL_NANOS;
        TickGeneration gen = context.tryBeginTick(1, deadline);
        if (gen == null) {
            LOGGER.debug("[RegionTickPool] Region #{} single-slice tick skipped — already ticking",
                    context.regionId);
            return true;
        }

        long generationId = gen.generationId();
        boolean completed = true;
        try {
            RegionTickExecutor executor = RegionTickExecutor.getRegisteredExecutor();
            if (executor != null) {
                RegionTickSlice slice = new RegionTickSlice(context, chunkArray, 0, generationId);
                // P0-2：非阻塞提交；返回 CompletionStage 表示 DAG 完成（成功/失败/取消）。
                CompletionStage<Void> stage = executor.executeSliceStage(null, slice, context);
                // 连接完成阶段到 slice barrier —— arriveSlice/failSlice 由 DAG 完成回调驱动，
                // 而不是 region tick 线程同步调用。endTick 由调用方（外层 finally）执行。
                wireSliceCompletion(context, generationId, stage);
            } else {
                // 没有注册 executor（极少见 —— 通常至少有 ModernDagTickExecutor）→
                // 同步登记到达，避免 awaitTickCompletion 永久等待。
                context.arriveSlice(generationId);
            }
            // P0-2：在统一的 slice barrier 上等待 DAG 完成（替代旧的内部 join()）。
            // tick 线程被 CountDownLatch.await 阻塞，但不再因 executor 实现细节而被卡死。
            completed = context.awaitTickCompletion();
            if (!completed) {
                totalTimeouts.incrementAndGet();
                LOGGER.warn("[RegionTickPool] Single-slice tick timed out for region #{} "
                                + "(completed={}/{})",
                        context.regionId, context.getCompletedSlices(), context.getExpectedSlices());
                context.checkTimeout();
            }
        } catch (Throwable throwable) {
            LOGGER.error("[RegionTickPool] Single-slice tick failed for region #{}", context.regionId, throwable);
            context.failSlice(generationId, throwable);
            completed = false;
        } finally {
            context.endTick();
        }
        return completed;
    }

    /**
     * Virtual Thread 并行模式 —— 将 chunks 拆分为多个 slice，
     * 每个 slice 作为一个 virtual thread 并行执行。
     *
     * <p><b>稳定性保证</b>：
     * <ul>
     *   <li>asyncCatcher 引用计数在 finally 中释放</li>
     *   <li>超时后进入 DRAINING 状态</li>
     *   <li>单个 slice 失败不影响其他 slice</li>
     *   <li>旧 Generation 的迟到完成不会影响新 Generation</li>
     * </ul>
     *
     * <h3>P1 Adaptive Slicing</h3>
     * <p>根据 {@link AdaptiveSlicer} 动态计算 slice 大小，
     * 目标约 2-4ms estimated work/slice。
     */
    private boolean dispatchParallelVirtual(@NotNull final RegionTickContext context, final long[] chunkArray) {
        final long regionId = context.regionId;
        int total = chunkArray.length;

        // P1: 使用 Adaptive Slicer 动态计算 slice 大小
        int dynamicSliceSize = calculateDynamicSliceSize(regionId, total);
        int actualSliceSize = Math.max(1, Math.min(sliceSize, dynamicSliceSize));
        int sliceCount = Math.max(1, (total + actualSliceSize - 1) / actualSliceSize);

        long deadline = System.nanoTime() + TICK_INTERVAL_NANOS;
        TickGeneration gen = context.tryBeginTick(sliceCount, deadline);
        if (gen == null) {
            LOGGER.debug("[RegionTickPool] Region #{} virtual tick skipped — already ticking", regionId);
            return true;
        }

        final long generationId = gen.generationId();

        // 捕获当前 region 的 RegionizedWorldData
        final RegionizedWorldData regionData = captureRegionData(context);
        if (regionData == null) {
            LOGGER.warn("[RegionTickPool] No region data for virtual dispatch in region #{} — falling back to single-slice",
                    regionId);
            boolean fallbackCompleted = fallbackSingleSlice(context, chunkArray, generationId);
            return fallbackCompleted;
        }

        // 创建 CompletableFuture 数组追踪所有 slice
        CompletableFuture<Void>[] sliceFutures = new CompletableFuture[sliceCount];

        // 在 try 块之前获取 asyncCatcher，确保 finally 中释放
        asyncCatcherManager.acquire();
        boolean completed = true;
        try {
            // 提交所有 slice 任务
            for (int i = 0; i < sliceCount; i++) {
                int from = i * actualSliceSize;
                int to = Math.min(from + actualSliceSize, total);
                long[] sliceArray = java.util.Arrays.copyOfRange(chunkArray, from, to);
                RegionTickSlice slice = new RegionTickSlice(context, sliceArray, i, generationId);
                final int sliceIndex = i;
                final int chunksInSlice = to - from;

                // P1 接入：slice 执行体收敛到 executeSliceOnCurrentThread，
                // virtual（CompletableFuture）与 unified（RuntimeTask）两条路径共用
                // Mili start - fix: 同 region 的 DAG 节点已能在当前 region tick 线程内联执行。
                // 再丢到虚拟线程会丢失 moonrise 区域上下文（真实区块刻会被 TickThread 拒绝），
                // 且与共享 carrier 形成自锁。改为在本 tick 线程串行执行各 slice。
                executeSliceOnCurrentThread(regionData, slice, sliceIndex, chunksInSlice,
                        regionId, context, generationId);
                sliceFutures[i] = CompletableFuture.completedFuture(null);
                // Mili end
            }

            // 创建组合 future 追踪所有 slice 完成
            CompletableFuture<Void> allSlices = CompletableFuture.allOf(sliceFutures);
            pendingChunkFutures.put(regionId, allSlices);

            // 等待所有 slice 完成（带超时）
            completed = context.awaitTickCompletion();

            if (!completed) {
                totalTimeouts.incrementAndGet();
                LOGGER.warn("[RegionTickPool] Virtual tick timed out for region #{} (completed={}/{})",
                        regionId, context.getCompletedSlices(), context.getExpectedSlices());

                // 标记超时并进入 DRAINING
                context.checkTimeout();

                // 尝试取消未完成的 slice（中断正在执行的任务）
                // 注意：cancel(true) 只能视为 interrupt request，不能视为任务已经停止
                for (CompletableFuture<Void> future : sliceFutures) {
                    future.cancel(true);
                }
                // Mili start - fix(P1): 有界等待其真正终止；等不到则按与 platform 路径相同的
                // 口径记录 LATE_GENERATION 冲突（此前 virtual 路径不记，监控无法归因）。
                fenceStragglerSlices(regionId, generationId, sliceFutures);
                // Mili end
            }

        } catch (Throwable throwable) {
            LOGGER.error("[RegionTickPool] Virtual dispatch failed for region #{}", regionId, throwable);
            totalErrors.incrementAndGet();
            completed = false;
        } finally {
            // 清理资源
            pendingChunkFutures.remove(regionId);
            asyncCatcherManager.release();
            context.endTick();
        }
        return completed;
    }

    // Mili start - fix(P1): straggler fence —— 有界等待被中断的 slice 真正终止。
    // cancel(true) 只是中断请求；这里最多再等 STRAGGLER_FENCE_NS（远小于一个 tick 周期），
    // 仍不终止则按 LATE_GENERATION 记录冲突，保证监控口径与 platform 路径一致。
    private void fenceStragglerSlices(final long regionId,
                                      final long generationId,
                                      final CompletableFuture<Void>[] sliceFutures) {
        if (sliceFutures == null || sliceFutures.length == 0) {
            return;
        }
        final long deadline = System.nanoTime() + STRAGGLER_FENCE_NS;
        for (final CompletableFuture<Void> future : sliceFutures) {
            if (future == null || future.isDone()) {
                continue;
            }
            final long left = deadline - System.nanoTime();
            if (left <= 0L) {
                break;
            }
            try {
                future.get(left, TimeUnit.NANOSECONDS);
            } catch (final Throwable ignored) {
                // 被取消/异常终止都属预期；这里只关心"是否真的停了"
            }
        }
        for (int i = 0; i < sliceFutures.length; i++) {
            final CompletableFuture<Void> future = sliceFutures[i];
            if (future == null || future.isDone()) {
                continue;
            }
            fun.bm.mili.lmili.thread.runtime.conflict.ConflictDetectorHolder.get()
                    .recordConflict(
                            fun.bm.mili.lmili.thread.runtime.conflict.ParallelConflictDetector.ConflictType.LATE_GENERATION,
                            regionId, generationId,
                            "virtual tick deadline exceeded, slice #" + i + " still running after fence");
            LOGGER.warn("[RegionTickPool] Virtual tick straggler in region #{} gen={} slice#{} "
                    + "did not stop within {}ms fence", regionId, generationId, i,
                    TimeUnit.NANOSECONDS.toMillis(STRAGGLER_FENCE_NS));
            return; // 每轮 tick 记一条即可，避免刷屏
        }
    }
    // Mili end

    /**
     * Platform Thread 并行模式 —— 将 slices 分配给 worker 队列。
     *
     * <p><b>稳定性保证</b>：
     * <ul>
     *   <li>超时后进入 DRAINING 状态</li>
     *   <li>单个 slice 失败不影响其他 slice</li>
     *   <li>旧 Generation 的迟到完成不会影响新 Generation</li>
     * </ul>
     *
     * <h3>P1 Adaptive Slicing</h3>
     * <p>根据 {@link AdaptiveSlicer} 动态计算 slice 大小，
     * 目标约 2-4ms estimated work/slice。
     */
    private boolean dispatchParallelPlatform(@NotNull final RegionTickContext context, final long[] chunkArray) {
        RegionTickWorker[] workers = poolManager.getWorkers();
        if (workers == null || workers.length == 0) {
            LOGGER.warn("[RegionTickPool] No workers available for platform dispatch in region #{} — falling back to single-slice",
                    context.regionId);
            long deadline = System.nanoTime() + TICK_INTERVAL_NANOS;
            TickGeneration gen = context.tryBeginTick(1, deadline);
            if (gen != null) {
                return fallbackSingleSlice(context, chunkArray, gen.generationId());
            }
            return true;
        }

        final long regionId = context.regionId;
        int total = chunkArray.length;

        // P1: 使用 Adaptive Slicer 动态计算 slice 大小
        int dynamicSliceSize = calculateDynamicSliceSize(regionId, total);
        int actualSliceSize = Math.max(1, Math.min(sliceSize, dynamicSliceSize));

        RegionTickSlice[] slices = RegionTickSlice.fromChunkArray(context, chunkArray, actualSliceSize, 0);
        int sliceCount = slices.length;

        long deadline = System.nanoTime() + TICK_INTERVAL_NANOS;
        TickGeneration gen = context.tryBeginTick(sliceCount, deadline);
        if (gen == null) {
            LOGGER.debug("[RegionTickPool] Region #{} platform tick skipped — already ticking",
                    context.regionId);
            return true;
        }

        final long generationId = gen.generationId();

        // 使用正确的 generationId 重新创建 slices
        slices = RegionTickSlice.fromChunkArray(context, chunkArray, actualSliceSize, generationId);

        // P1 接入：UnifiedRuntime 在位时，slices 作为 RuntimeTask 走 work-stealing
        // worker 池（region 亲和 + 最小队列选择 + 窃取），替代固定队列贪心分发。
        // 未装配（use-unified-runtime=false）或已进入关闭序列时回退旧贪心路径。
        UnifiedRuntime unified = RegionTickPoolConfig.useUnifiedRuntime
                ? UnifiedRuntimeHolder.get() : null;
        if (unified != null && !unified.isRunning()) {
            // 修复：关闭竞争下 submit 会被立即 cancel（slice 永不 arrive），
            // 造成该 region 每 tick 空等 4s —— 直接回退旧路径
            unified = null;
        }
        // 捕获 region data（unified worker 线程同样需要 RegionDataThreadLocal 回退）。
        // 在进入 try 之前完成 fallback 判定：fallbackSingleSlice 内部已 endTick，
        // 若在 try 内 return，外层 finally 的 endTick 会二次触发（ERROR 日志噪音）。
        final RegionizedWorldData regionData;
        if (unified != null) {
            regionData = captureRegionData(context);
            if (regionData == null) {
                LOGGER.warn("[RegionTickPool] No region data for unified platform dispatch in region #{} — falling back to single-slice",
                        regionId);
                return fallbackSingleSlice(context, chunkArray, generationId);
            }
        } else {
            regionData = null;
        }
        RegionSliceTask[] unifiedTasks = unified != null ? new RegionSliceTask[slices.length] : null;

        boolean completed = true;
        try {
            // Mili start - fix: 与 virtual 路径同因——真实区块刻只能在 region tick 线程执行，
            // 而 UnifiedRuntime/work-stealing carrier 与 region tick 是同一批线程，提交后形成自锁。
            // 统一改为在本 tick 线程串行执行各 slice；旧的分发实现保留在 else 分支备用。
            final boolean inlineSlices = Boolean.TRUE;
            if (inlineSlices) {
                for (int i = 0; i < slices.length; i++) {
                    RegionTickSlice slice = slices[i];
                    executeSliceOnCurrentThread(regionData, slice, slice.sliceIndex, slice.size(),
                            regionId, context, generationId);
                }
            } else if (unified != null) {
                for (int i = 0; i < slices.length; i++) {
                    final RegionTickSlice slice = slices[i];
                    RegionSliceTask task = new RegionSliceTask(
                            regionId, generationId, deadline,
                            RuntimeTask.TaskPriority.NORMAL,
                            () -> executeSliceOnCurrentThread(regionData, slice,
                                    slice.sliceIndex, slice.size(),
                                    regionId, context, generationId));
                    unifiedTasks[i] = task;
                    unified.submit(task);
                }
            } else {
                // 贪心负载均衡分发给 workers
                int actualWorkers = Math.min(sliceCount, workers.length);
                int[] load = new int[actualWorkers];
                for (RegionTickSlice slice : slices) {
                    int minIdx = 0;
                    for (int i = 1; i < actualWorkers; i++) {
                        if (load[i] < load[minIdx]) minIdx = i;
                    }
                    workers[minIdx].submit(slice);
                    load[minIdx]++;
                }
            }

            // 等待所有 slice 完成
            completed = context.awaitTickCompletion();

            if (!completed) {
                totalTimeouts.incrementAndGet();
                LOGGER.warn("[RegionTickPool] Platform tick timed out for region #{} (completed={}/{})",
                        regionId, context.getCompletedSlices(), context.getExpectedSlices());

                // 标记超时
                context.checkTimeout();

                // P2 接入：超时意味着 DRAINING 后仍可能有工作在跑，下一 generation
                // 存在与本轮重叠的风险 —— 记入冲突检测供运维/基准观察
                fun.bm.mili.lmili.thread.runtime.conflict.ConflictDetectorHolder.get()
                        .recordConflict(fun.bm.mili.lmili.thread.runtime.conflict.ParallelConflictDetector.ConflictType.LATE_GENERATION,
                                regionId, generationId,
                                "platform tick deadline exceeded (completed="
                                        + context.getCompletedSlices() + "/" + context.getExpectedSlices() + ")");

                // unified 路径：取消仍在队列中排队的 slice（已开始的按契约视为请求）
                if (unifiedTasks != null) {
                    for (RegionSliceTask task : unifiedTasks) {
                        if (task != null && task.state() != RuntimeTask.TaskState.COMPLETED) {
                            task.cancel();
                        }
                    }
                }
            }

        } catch (Throwable throwable) {
            LOGGER.error("[RegionTickPool] Platform dispatch failed for region #{}", regionId, throwable);
            totalErrors.incrementAndGet();
            completed = false;
        } finally {
            context.endTick();
        }
        return completed;
    }

    /**
     * P0-2：把 executor.executeSliceStage 的 CompletionStage 连接到 slice barrier。
     * arriveSlice/failSlice 由 DAG 完成回调驱动（旧反模式是 region tick 线程同步
     * 调用），endTick 由外层调用方（dispatchSingleSlice / dispatchParallel* 的 finally）调用。
     *
     * <p>Generation 隔离由 {@link RegionTickContext#arriveSlice(long)} 内部校验
     * （currentGeneration.generationId() != 到达 generationId 时作为 late completion 丢弃）。</p>
     */
    private static void wireSliceCompletion(RegionTickContext context, long generationId,
                                            java.util.concurrent.CompletionStage<Void> stage) {
        stage.whenComplete((result, error) -> {
            if (error != null) {
                context.failSlice(generationId, error);
            } else {
                context.arriveSlice(generationId);
            }
        });
    }

    /**
     * 捕获当前 region 的 RegionizedWorldData。
     */
    private RegionizedWorldData captureRegionData(@NotNull final RegionTickContext context) {
        try {
            net.minecraft.world.level.Level world = context.region.getData().world;
            if (world instanceof ServerLevel) {
                return world.getCurrentWorldData();
            }
        } catch (Throwable throwable) {
            LOGGER.warn("[RegionTickPool] Failed to capture region data for region #{}", context.regionId, throwable);
        }
        return null;
    }

    /**
     * 回退到单线程执行 —— 当无法获取 region data 或无可用 worker 时使用。
     *
     * <p>P0-2 重构：与 {@link #dispatchSingleSlice} 一致，使用非阻塞提交 + barrier 等待。</p>
     */
    private boolean fallbackSingleSlice(@NotNull final RegionTickContext context, final long[] chunkArray, final long generationId) {
        boolean completed = true;
        try {
            RegionTickExecutor executor = RegionTickExecutor.getRegisteredExecutor();
            if (executor != null) {
                RegionTickSlice slice = new RegionTickSlice(context, chunkArray, 0, generationId);
                CompletionStage<Void> stage = executor.executeSliceStage(null, slice, context);
                wireSliceCompletion(context, generationId, stage);
            }
            completed = context.awaitTickCompletion();
            if (!completed) {
                totalTimeouts.incrementAndGet();
                context.checkTimeout();
            }
        } catch (Throwable throwable) {
            LOGGER.error("[RegionTickPool] Fallback single-slice tick failed for region #{}", context.regionId, throwable);
            context.failSlice(generationId, throwable);
            completed = false;
        } finally {
            context.endTick();
        }
        return completed;
    }

    /**
     * 在当前线程执行一个 slice —— virtual（CompletableFuture）与 unified（RuntimeTask）
     * 两条路径共用的执行体（P1 接入时从 virtual 的内联 lambda 收敛而来）。
     *
     * <p>职责：设置 RegionDataThreadLocal → 提交 DAG → 由完成回调驱动 slice barrier；
     * failSlice 与 arriveSlice 互斥登记（generation 计数恰好一次）。</p>
     */
    private void executeSliceOnCurrentThread(final RegionizedWorldData regionData,
                                             final RegionTickSlice slice,
                                             final int sliceIndex,
                                             final int chunksInSlice,
                                             final long regionId,
                                             @NotNull final RegionTickContext context,
                                             final long generationId) {
        // 在 worker/虚拟线程中设置 region data 回退
        RegionDataThreadLocal.setCurrent(regionData);
        long sliceStartNanos = System.nanoTime();
        CompletionStage<Void> sliceStage = null;
        // 修复：failSlice 已 markTaskCompleted + countDown，finally 再 arriveSlice
        // 会让本 generation 被登记两次 → completedTasks 提前达到 expectedTasks，
        // barrier 在本轮仍有 slice 执行时就放行，下一 tick 与上一轮并发写 chunk。
        boolean arrived = false;
        try {
            RegionTickExecutor executor = RegionTickExecutor.getRegisteredExecutor();
            if (executor != null) {
                // P0-2：非阻塞提交；返回 CompletionStage 表示 DAG 完成（成功/失败/取消）。
                sliceStage = executor.executeSliceStage(null, slice, context);
            }
        } catch (Throwable throwable) {
            LOGGER.error("[RegionTickPool] slice #{} failed for region #{}",
                    sliceIndex, regionId, throwable);
            context.failSlice(generationId, throwable);
            arrived = true;
        } finally {
            RegionDataThreadLocal.clear();
            // P1: 记录 slice 执行时间用于 Adaptive Slicing
            long sliceElapsedNanos = System.nanoTime() - sliceStartNanos;
            recordSliceExecution(regionId, chunksInSlice, sliceElapsedNanos);
            // P0-2：arriveSlice 由 DAG 完成回调（wireSliceCompletion）驱动，
            // 保证在 DAG 真正完成时才发生（generation 隔离）。
            if (arrived) {
                // 已在 catch 中通过 failSlice 结算，禁止重复登记
            } else if (sliceStage != null) {
                wireSliceCompletion(context, generationId, sliceStage);
            } else {
                // 没有执行器可用 → 同步登记到达（与未注册 executor 兼容）
                context.arriveSlice(generationId);
            }
        }
    }

    /**
     * 취销 region —— 清理 pending 状態与 region 统计。
     */
    public void unregister(long regionId) {
        // R4-修复: 清理 pending chunk tick future
        CompletableFuture<Void> future = pendingChunkFutures.remove(regionId);
        if (future != null) {
            future.cancel(true);
        }
        // R4-修复: 清理 Adaptive Slicer 统计（region 已销毁，无需保留其 slice 历史）
        regionSlicers.remove(regionId);
        // Mili start - fix: 清理零完成熔断器状态
        zeroCompleteTrackers.remove(regionId);
    }

    /**
     * 获取 pending chunk tick 数量。
     */
    public int getPendingChunkTickCount() {
        return pendingChunkFutures.size();
    }

    /**
     * 获取总超时次数。
     */
    public int getTotalTimeouts() {
        return totalTimeouts.get();
    }

    // ---- P1: Adaptive Slicing 支持 ----

    /**
     * 获取指定 Region 的 AdaptiveSlicer。
     */
    public AdaptiveSlicer.RegionAdaptiveSlicer getRegionSlicer(long regionId) {
        return regionSlicers.computeIfAbsent(regionId,
                id -> new AdaptiveSlicer.RegionAdaptiveSlicer(id, 0.1));
    }

    /**
     * 计算动态 slice 大小（基于历史执行时间）。
     *
     * @param regionId     Region ID
     * @param totalChunks  总 chunk 数
     * @return 推荐的每个 slice 的 chunk 数量
     */
    public int calculateDynamicSliceSize(long regionId, int totalChunks) {
        // P1 接入：UnifiedRuntime 在位时，用"每 region 成本预测（EWMA）+ 自适应切片"
        // 统一计算 —— 预测器由 recordSliceExecution 持续喂数据，随负载自我校准。
        // 未装配时回退本地 RegionAdaptiveSlicer 启发式。
        UnifiedRuntime unified = UnifiedRuntimeHolder.get();
        if (unified != null) {
            AdaptiveSlicer.SlicePlan plan = unified.calculateSlicePlan(regionId, totalChunks);
            if (plan != null && plan.chunksPerSlice > 0) {
                return plan.chunksPerSlice;
            }
        }
        AdaptiveSlicer.RegionAdaptiveSlicer slicer = getRegionSlicer(regionId);
        return slicer.getChunksPerSlice();
    }

    /**
     * 记录一次 slice 的执行时间，用于更新预测。
     *
     * @param regionId        Region ID
     * @param chunksInSlice   本次 slice 包含的 chunk 数
     * @param executionNanos  实际执行时间（纳秒）
     */
    public void recordSliceExecution(long regionId, int chunksInSlice, long executionNanos) {
        AdaptiveSlicer.RegionAdaptiveSlicer slicer = getRegionSlicer(regionId);
        slicer.recordSliceExecution(chunksInSlice, executionNanos / 1_000_000.0);
        // P1 接入：同步喂给 UnifiedRuntime 的 per-region 成本预测器 ——
        // 这是自适应切片学习的数据源；不接入则 calculateSlicePlan 永远拿到冷启动预测
        UnifiedRuntime unified = UnifiedRuntimeHolder.get();
        if (unified != null) {
            unified.recordSliceExecution(regionId, chunksInSlice, executionNanos);
        }
    }

    // ---- Mili start - fix: 零完成降级熔断 ----

    /**
     * 该 region 是否应降级为单 slice 执行。
     */
    private boolean isDegraded(final long regionId) {
        final ZeroCompleteTracker tracker = zeroCompleteTrackers.get(regionId);
        return tracker != null && tracker.shouldDegrade();
    }

    /**
     * 更新零完成计数（有任何完成即清零）。
     */
    private void updateZeroCompleteTracker(final long regionId, final boolean zeroComplete) {
        if (regionId < 0L) return;
        zeroCompleteTrackers
                .computeIfAbsent(regionId, id -> new ZeroCompleteTracker())
                .record(zeroComplete);
    }

    /**
     * 连续零完成计数器。
     */
    private static final class ZeroCompleteTracker {
        private final AtomicInteger consecutiveZero = new AtomicInteger(0);

        void record(final boolean zeroComplete) {
            if (zeroComplete) {
                consecutiveZero.incrementAndGet();
            } else {
                consecutiveZero.set(0);
            }
        }

        boolean shouldDegrade() {
            return consecutiveZero.get() >= ZERO_COMPLETE_DEGRADE_THRESHOLD;
        }
    }
    // Mili end
}
