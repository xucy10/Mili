package fun.bm.mili.lmili.thread.regiontick.executor;

import com.mojang.logging.LogUtils;
import fun.bm.mili.config.modules.optimizations.ChunkTickFrontierGuardConfig;
import fun.bm.mili.lmili.thread.regiontick.RegionTickContext;
import fun.bm.mili.lmili.thread.regiontick.RegionTickExecutor;
import fun.bm.mili.lmili.thread.regiontick.RegionTickSlice;
import fun.bm.mili.lmili.thread.regiontick.RegionTickWorker;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;

/**
 * LMili Tick 执行器 —— 使用 LMili API 实现 chunk tick 执行。
 *
 * <p><b>设计目标</b>：替代 Folia 的 tick 执行器，使用 LMili 统一调度 API
 * 实现高效、安全的 chunk tick 执行。
 *
 * <h3>核心功能</h3>
 * <ul>
 *   <li>Slice -based tick 执行：将 chunk 分组执行，便于时间预算控制</li>
 *   <li>异常隔离：单个 chunk tick 失败不影响同 slice 其他 chunk</li>
 *   <li>性能监控：记录每个 slice 和 chunk 的执行时间</li>
 *   <li>Tick speed 控制：支持动态调整 tick 速率</li>
 * </ul>
 *
 * <h3>性能目标</h3>
 * <ul>
 *   <li>单 chunk tick P99 < 5ms</li>
 *   <li>单 slice tick（16 chunks）P99 < 45ms</li>
 *   <li>异常隔离：单个 chunk OOM 不影响同 slice</li>
 * </ul>
 *
 * @since 2.0.0
 */
public final class LMiliTickExecutor implements RegionTickExecutor {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 慢 chunk  tick 阈值（毫秒） */
    private static final long SLOW_CHUNK_TICK_MS = 10;

    /** 严重慢 chunk tick 阈值（毫秒） */
    private static final long SEVERE_SLOW_CHUNK_TICK_MS = 50;

    /** 单 slice 时间预算（毫秒） */
    private static final long SLICE_TIME_BUDGET_MS = 45;

    /** 单 slice 严重超时阈值（毫秒） */
    private static final long SLICE_SEVERE_TIMEOUT_MS = 100;

    /** LMili 系统所有者 ID（用于获取系统调度器） */
    private static final fun.bm.mili.lmili.api.identity.PluginId SYSTEM_OWNER =
            fun.bm.mili.lmili.api.LMili.SYSTEM_OWNER_ID;

    /**
     * Mili start - fix: chunk tick 专用同步约束 —— <b>不允许</b> 启用中断敏感 watchdog。
     *
     * <p>watchdog 的中断目标是执行任务的线程本身，而 chunk tick 跑在 region tick worker
     * 上：一个偏慢的 chunk 会直接把 worker 线程 interrupt，导致该 chunk 剩余 tick 逻辑
     * 半途中止（下次 tick 继续），并把中断标志留在共享 worker 上污染后续任务。此外每次
     * 调用都会新建一条平台线程并做一次全 JVM {@code Thread.getAllStackTraces()} 快照，
     * 在低配机器上数量级极大（chunk tick ≈ region × chunk × 20 TPS）。
     *
     * <p>因此这里仅保留“测量 + 报告”，chunk 级异常仍由 {@code SyncTaskExecutor} 的任务体
     * 捕获，整 tick 的卡死则由 ChunkTickDispatcher 的 4s tick 超时兼底。
     */
    private static final fun.bm.mili.api.SyncTaskConstraints CHUNK_TICK_CONSTRAINTS =
            fun.bm.mili.api.SyncTaskConstraints.builder()
                    .timeout(5, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .allowNestedSync(false)
                    .allowBukkitApi(true)
                    .allowNmsAccess(false)
                    .interruptSensitive(false)
                    .description("chunk-tick")
                    .build();
    // Mili end

    private volatile int tickSpeed;
    private volatile long slowChunkTickMs = SLOW_CHUNK_TICK_MS;
    private volatile long sliceTimeBudgetMs = SLICE_TIME_BUDGET_MS;

    /** 统计指标 */
    private final java.util.concurrent.atomic.AtomicLong totalSlicesExecuted =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong totalChunksExecuted =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong totalSlowChunks =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong totalSliceTimeouts =
            new java.util.concurrent.atomic.AtomicLong();

    /** Mili start - fix: 慢 chunk 告警节流时间戳（0 = 从未输出） */
    private final java.util.concurrent.atomic.AtomicLong lastSlowChunkWarnNs =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private static final long SLOW_CHUNK_WARN_INTERVAL_NS = 5_000_000_000L;

    /** frontier 守卫：因邻居未加载而跳过的 chunk 累计数。 */
    private final java.util.concurrent.atomic.AtomicLong totalFrontierSkips =
            new java.util.concurrent.atomic.AtomicLong();
    /** frontier 守卫的说明性输出节流时间戳（每 30s 至多一次 info）。 */
    private final java.util.concurrent.atomic.AtomicLong lastFrontierInfoNs =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private static final long FRONTIER_INFO_INTERVAL_NS = 30_000_000_000L;
    /** slice 预算中断：因超出预算而提前停止的 chunk 累计数。 */
    private final java.util.concurrent.atomic.AtomicLong totalBudgetStops =
            new java.util.concurrent.atomic.AtomicLong();
    // Mili end

    /** 不触发加载的区块存在性查询（仅供 {@link #neighborsLoaded} 使用，便于单测替换实现）。 */
    @FunctionalInterface
    interface ChunkLookup {
        boolean isLoaded(int chunkX, int chunkZ);
    }

    /**
     * 创建 LMili Tick 执行器。
     */
    public LMiliTickExecutor() {
        this.tickSpeed = 3;
    }

    /**
     * 创建 LMili Tick 执行器（指定 tick speed）。
     *
     * @param tickSpeed tick 速率
     */
    public LMiliTickExecutor(final int tickSpeed) {
        this.tickSpeed = Math.max(0, tickSpeed);
    }

    @Override
    public void executeSlice(@NotNull RegionTickWorker worker,
                             @NotNull RegionTickSlice slice,
                             @NotNull RegionTickContext context) {
        int sliceSize = slice.size();
        if (sliceSize == 0) return;

        ServerLevel level = getServerLevel(context);
        if (level == null) {
            LOGGER.warn("[LMiliTickExecutor] Region #{} has no ServerLevel", context.regionId);
            return;
        }

        long sliceStart = System.nanoTime();
        int chunksExecuted = 0;

        for (int i = 0; i < sliceSize; i++) {
            // Mili start - fix(perf): slice 预算真的「中断」而不只是告警。
            // 原来超预算只打日志，慢 slice（常见于卡在区块加载）会把整个 region tick 拖长；
            // 现在超出即跳出，剩余 chunk 留到下一 tick（随机刻延迟 ≤1 tick）。
            // 至少执行 1 个 chunk，避免低预算配置下完全饿死。
            if (i > 0 && ChunkTickFrontierGuardConfig.sliceBudgetStopEnabled) {
                long elapsedMs = (System.nanoTime() - sliceStart) / 1_000_000;
                if (elapsedMs >= sliceTimeBudgetMs) {
                    totalBudgetStops.addAndGet(sliceSize - i);
                    if (LOGGER.isDebugEnabled()) {
                        LOGGER.debug("[LMiliTickExecutor] Region #{} slice budget {}ms reached after {}ms, deferring {}/{} chunks",
                                context.regionId, sliceTimeBudgetMs, elapsedMs, sliceSize - i, sliceSize);
                    }
                    break;
                }
            }
            // Mili end

            long chunkPosLong = slice.getChunkPos(i);
            int chunkX = net.minecraft.world.level.ChunkPos.getX(chunkPosLong);
            int chunkZ = net.minecraft.world.level.ChunkPos.getZ(chunkPosLong);
            LevelChunk chunk = level.getChunkSource().getChunk(chunkX, chunkZ, false);
            if (chunk == null) continue;

            // Mili start - fix(perf): frontier 守卫 —— 邻居未 FULL 加载时跳过该 chunk 的随机刻，
            // 避免 SpreadingSnowyBlock 等方块行为经 getBlockState→syncLoad 在区域线程上同步加载区块。
            if (ChunkTickFrontierGuardConfig.frontierGuardEnabled
                    && !neighborsLoaded(level, chunkX, chunkZ)) {
                totalFrontierSkips.incrementAndGet();
                logFrontierSkipThrottled(context, chunkX, chunkZ);
                continue;
            }
            // Mili end

            long chunkStart = System.nanoTime();
            try {
                // 执行 chunk tick
                tickChunk(worker, chunk, level, context);
                chunksExecuted++;
            } catch (OutOfMemoryError oom) {
                // OOM 是严重问题，需要立即记录
                LOGGER.error("[LMiliTickExecutor] OOM ticking chunk [{}, {}] in region #{}",
                        chunk.getPos().x(), chunk.getPos().z(), context.regionId, oom);
                // 尝试释放一些内存
                System.gc();
            } catch (Throwable t) {
                LOGGER.error("[LMiliTickExecutor] Error ticking chunk [{}, {}] in region #{}",
                        chunk.getPos().x(), chunk.getPos().z(), context.regionId, t);
            } finally {
                long chunkElapsedMs = (System.nanoTime() - chunkStart) / 1_000_000;
                if (chunkElapsedMs > slowChunkTickMs) {
                    totalSlowChunks.incrementAndGet();
                    if (chunkElapsedMs > SEVERE_SLOW_CHUNK_TICK_MS) {
                        LOGGER.warn("[LMiliTickExecutor] SEVERE slow chunk tick [{}, {}] in region #{} took {}ms",
                                chunk.getPos().x(), chunk.getPos().z(), context.regionId, chunkElapsedMs);
                    } else if (LOGGER.isDebugEnabled()) {
                        LOGGER.debug("[LMiliTickExecutor] Slow chunk tick [{}, {}] in region #{} took {}ms",
                                chunk.getPos().x(), chunk.getPos().z(), context.regionId, chunkElapsedMs);
                    }
                }
            }
        }

        // slice 级统计
        long sliceElapsedMs = (System.nanoTime() - sliceStart) / 1_000_000;
        totalSlicesExecuted.incrementAndGet();
        totalChunksExecuted.addAndGet(chunksExecuted);

        if (sliceElapsedMs > sliceTimeBudgetMs) {
            totalSliceTimeouts.incrementAndGet();
            if (sliceElapsedMs > SLICE_SEVERE_TIMEOUT_MS) {
                LOGGER.warn("[LMiliTickExecutor] SEVERE slice timeout region #{} took {}ms (budget {}ms), chunks: {}/{}",
                        context.regionId, sliceElapsedMs, sliceTimeBudgetMs, chunksExecuted, sliceSize);
            } else if (LOGGER.isDebugEnabled()) {
                LOGGER.debug("[LMiliTickExecutor] Slice timeout region #{} took {}ms (budget {}ms), chunks: {}/{}",
                        context.regionId, sliceElapsedMs, sliceTimeBudgetMs, chunksExecuted, sliceSize);
            }
        } else if (LOGGER.isTraceEnabled()) {
            LOGGER.trace("[LMiliTickExecutor] Region #{} slice took {}ms, chunks: {}/{}",
                    context.regionId, sliceElapsedMs, chunksExecuted, sliceSize);
        }
    }

    // Mili start - fix(perf): frontier 守卫 —— 3×3 邻居（默认含对角）必须全部 FULL 加载，
    // 否则该 chunk 本 tick 的随机刻可能经 getBlockState 触发同步区块加载，把区域线程
    // 阻塞在 chunk 系统上（mspt 尖峰 / 连续慢 tick → 任务隔离 → TPS 掉落）。
    static boolean neighborsLoaded(final ChunkLookup lookup,
                                   final int chunkX,
                                   final int chunkZ,
                                   final boolean checkDiagonal) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                if (!checkDiagonal && Math.abs(dx) + Math.abs(dz) == 2) {
                    continue;
                }
                if (!lookup.isLoaded(chunkX + dx, chunkZ + dz)) {
                    return false;
                }
            }
        }
        return true;
    }

    /** 实际调用：用「不创建/不加载」的查询探测邻居（moonrise {@code getChunk(x,z,status,false)}）。 */
    private static boolean neighborsLoaded(final ServerLevel level, final int chunkX, final int chunkZ) {
        final boolean checkDiagonal = ChunkTickFrontierGuardConfig.frontierGuardCheckDiagonal;
        return neighborsLoaded((x, z) -> level.getChunkSource().getChunk(x, z, ChunkStatus.FULL, false) != null,
                chunkX, chunkZ, checkDiagonal);
    }

    private void logFrontierSkipThrottled(@NotNull final RegionTickContext context,
                                          final int chunkX,
                                          final int chunkZ) {
        final long now = System.nanoTime();
        final long last = lastFrontierInfoNs.get();
        if (now - last < FRONTIER_INFO_INTERVAL_NS
                || !lastFrontierInfoNs.compareAndSet(last, now)) {
            return;
        }
        LOGGER.info("[LMiliTickExecutor] frontier guard: skipping random ticks at [{}, {}] in region #{} "
                        + "(neighbor chunks not loaded; skipped so far: {})",
                chunkX, chunkZ, context.regionId, totalFrontierSkips.get());
    }
    // Mili end

    /**
     * 执行单个 chunk tick。
     *
     * <p>使用 LMili 的同步任务执行器确保安全和性能。
     */
    private void tickChunk(@NotNull RegionTickWorker worker,
                           @NotNull LevelChunk chunk,
                           @NotNull ServerLevel level,
                           @NotNull RegionTickContext context) {
        // 检查 chunk 是否仍然有效
        if (!chunk.getLevel().isLoaded(chunk.getPos().getWorldPosition())) {
            return;
        }

        // 使用 LMili 的 SyncTaskExecutor 确保安全的同步执行
        fun.bm.mili.api.SyncTaskResult<Void> result = fun.bm.mili.api.SyncTaskExecutor.getInstance().execute(
                SYSTEM_OWNER,
                () -> {
                    // 执行实际的 chunk tick 逻辑
                    executeChunkTick(worker, chunk, level, context);
                    return null;
                },
                // Mili start - fix: 使用不可中断的 chunk 专用约束（见 CHUNK_TICK_CONSTRAINTS）
                CHUNK_TICK_CONSTRAINTS
                // Mili end
        );

        // 检查结果
        if (result.isTimeout()) {
            // Mili start - fix: 慢 chunk 在低配机器上可能每 tick 出现数百条，逐条 warn 会
            // 形成日志风暴（IO 阻塞 region 线程）。改为节流输出：先累加计数，每 5s 汇报一次。
            totalSlowChunks.incrementAndGet();
            logSlowChunkThrottled(chunk, context);
            // Mili end
        } else if (result.isFailure() && !result.isTimeout()) {
            LOGGER.debug("[LMiliTickExecutor] Chunk tick failed [{}, {}]: {}",
                    chunk.getPos().x(), chunk.getPos().z(), result.failureReason());
        }
    }

    // Mili start - fix: 慢 chunk 节流告警（首次立即输出，之后每 5s 至多一次）
    private void logSlowChunkThrottled(@NotNull final LevelChunk chunk,
                                       @NotNull final RegionTickContext context) {
        final long now = System.nanoTime();
        final long last = lastSlowChunkWarnNs.get();
        if (now - last < SLOW_CHUNK_WARN_INTERVAL_NS
                || !lastSlowChunkWarnNs.compareAndSet(last, now)) {
            return;
        }
        LOGGER.warn("[LMiliTickExecutor] slow chunk tick [{}, {}] in region #{} "
                        + "(slow chunks so far: {}, threshold {}ms)",
                chunk.getPos().x(), chunk.getPos().z(), context.regionId,
                totalSlowChunks.get(), CHUNK_TICK_CONSTRAINTS.timeoutMs());
    }
    // Mili end

    /**
     * 执行实际的 chunk tick 逻辑。
     *
     * <p><b>语义修复（P0-3 接入配套）</b>：旧实现为
     * {@code for (i = 0; i < tickSpeed; i++) level.tickChunk(chunk, 1)} —— 把
     * {@code tickSpeed} 当作<b>重复次数</b>（默认 3 → 每 tick 随机刻 3 倍），
     * 与上游 serial 路径语义不一致。现对齐
     * {@code ServerLevel.mili$tickChunksSerial} 的原生语义：
     * <b>单次</b>调用 {@code tickChunk(chunk, tickRate)}，随机刻速度取
     * {@code tickRateManager.tickrate()}；仅在无法获取 tick rate 时回退到
     * {@code tickSpeed} 字段（其 setter API 保留，含义改为「回退用随机刻速度」）。</p>
     */
    private void executeChunkTick(@NotNull RegionTickWorker worker,
                                  @NotNull LevelChunk chunk,
                                  @NotNull ServerLevel level,
                                  @NotNull RegionTickContext context) {
        // 检查 chunk 是否仍然有效
        if (!chunk.getLevel().isLoaded(chunk.getPos().getWorldPosition())) {
            return;
        }

        // 与上游 serial 路径一致：单次 tickChunk，随机刻速度 = tickRateManager.tickrate()
        // Mili start - fix: 原代码在 try/catch 两条路径给 final 变量赋值，javac 的明确赋值
        // 分析会判定 "可能已分配"（try 内赋值后仍存在进入 catch 的异常路径）而拒绝编译。
        // 改为单一非 final 局部变量，两条路径各赋值一次即可。
        int tickRate;
        try {
            tickRate = Math.max(1, (int) level.tickRateManager().tickrate());
        } catch (Throwable t) {
            // 无法获取 tick rate（极端情况）—— 回退到字段值（默认 3，与原版 randomTickSpeed 一致）
            // 回退行为本身正确，但完全静默会让 tickrate 读取故障不可见；留 debug 痕迹。
            LOGGER.debug("[LMiliTickExecutor] tickRateManager unavailable, fallback to configured tickSpeed", t);
            tickRate = Math.max(1, this.tickSpeed);
        }
        // Mili end

        // 直接执行 —— 外层 tickChunk 已有 SyncTaskExecutor 包装，这里不得再包一层
        // （否则 SyncTaskExecutor 的嵌套检测 allowNestedSync=false 会直接拒绝任务）
        level.tickChunk(chunk, tickRate);
    }

    /**
     * 从 context 获取 ServerLevel。
     */
    private ServerLevel getServerLevel(@NotNull RegionTickContext context) {
        if (context.region != null && context.region.getData() != null) {
            return context.region.getData().world;
        }
        return null;
    }

    // ---- 配置方法 ----

    public void setTickSpeed(final int speed) { this.tickSpeed = Math.max(0, speed); }

    public int getTickSpeed() { return tickSpeed; }

    public void setSlowChunkTickMs(long ms) { this.slowChunkTickMs = Math.max(1, ms); }

    public void setSliceTimeBudgetMs(long ms) { this.sliceTimeBudgetMs = Math.max(10, ms); }

    // ---- 统计方法 ----

    public long getTotalSlicesExecuted() { return totalSlicesExecuted.get(); }

    public long getTotalChunksExecuted() { return totalChunksExecuted.get(); }

    public long getTotalSlowChunks() { return totalSlowChunks.get(); }

    public long getTotalSliceTimeouts() { return totalSliceTimeouts.get(); }

    /** frontier 守卫累计跳过的 chunk 数（邻居未加载）。 */
    public long getTotalFrontierSkips() { return totalFrontierSkips.get(); }

    /** slice 预算中断累计延后的 chunk 数。 */
    public long getTotalBudgetStops() { return totalBudgetStops.get(); }

    /**
     * 获取统计信息。
     *
     * @return 统计信息映射
     */
    public java.util.Map<String, Object> getStats() {
        java.util.Map<String, Object> stats = new java.util.LinkedHashMap<>();
        stats.put("totalSlicesExecuted", totalSlicesExecuted.get());
        stats.put("totalChunksExecuted", totalChunksExecuted.get());
        stats.put("totalSlowChunks", totalSlowChunks.get());
        stats.put("totalSliceTimeouts", totalSliceTimeouts.get());
        stats.put("totalFrontierSkips", totalFrontierSkips.get());
        stats.put("totalBudgetStops", totalBudgetStops.get());
        stats.put("tickSpeed", tickSpeed);
        stats.put("slowChunkTickMs", slowChunkTickMs);
        stats.put("sliceTimeBudgetMs", sliceTimeBudgetMs);
        return stats;
    }
}
