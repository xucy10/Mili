package fun.bm.mili.lmili.thread.regiontick;

import com.mojang.logging.LogUtils;
import dev.kaiijumc.kaiiju.KaiijuEntityLimits;
import dev.kaiijumc.kaiiju.KaiijuEntityThrottler;
import fun.bm.mili.config.modules.experiment.RegionTickPoolConfig;
import fun.bm.mili.config.modules.optimizations.EntityTickPerformanceConfig;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Entity Tick 分派器 —— 在 region tick 线程上同步执行实体 tick。
 *
 * <p>注意：实体 tick 会调用 {@code Level.getLocalPlayers()}，依赖 Folia 的线程本地 region 数据，
 * 因此必须在 region tick 线程上直接执行，不能派发到其他线程。
 */
public final class EntityTickDispatcher {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int MAX_SLOW_ENTITY_LOG = 20;

    // 修复：使用有界队列替代 ConcurrentLinkedQueue，避免 size() 操作 O(n) 性能问题
    // ConcurrentLinkedQueue.size() 需要遍历整个链表，在高频调用时成为瓶颈
    private final java.util.concurrent.ArrayBlockingQueue<String> slowEntities =
            new java.util.concurrent.ArrayBlockingQueue<>(MAX_SLOW_ENTITY_LOG);

    // Mili: 每 region 的实体 tick 指标（LongAdder 高并发累加器），用于现代运维诊断与自适应调优
    private final ConcurrentHashMap<Long, EntityTickMetrics> regionMetrics = new ConcurrentHashMap<>();

    // Mili: 每 region 的滚动预算状态（Layer 0 削峰调度）—— 只在该 region 的 tick 线程访问
    private final ConcurrentHashMap<Long, RegionRollout> rollouts = new ConcurrentHashMap<>();

    // Mili: 每 region 的世界级实体清理上次执行时间（毫秒），用于 entityCleanupIntervalMs 节流
    private final ConcurrentHashMap<Long, Long> lastCleanupMs = new ConcurrentHashMap<>();

    // Mili: 每 region 的 region tick 计数器（用于 EntityPriorityScheduler 的重算间隔判断）
    // AtomicLong 避免 merge(Long::sum) 每 tick 每 region 一次 Long 装箱
    private final ConcurrentHashMap<Long, java.util.concurrent.atomic.AtomicLong> regionTickCounters = new ConcurrentHashMap<>();

    // Mili: 每 region 的实体优先级调度器（按玩家距离分桶），懒初始化
    private final ConcurrentHashMap<Long, EntityPriorityScheduler> regionPriorities = new ConcurrentHashMap<>();

    // Mili: 时间/shard 预算超限控制流异常 —— 单例 + 关闭 stack trace，零开销跳出 forEachTickingEntity
    private static final TickBudgetExceededException BUDGET_EXCEEDED = new TickBudgetExceededException();

    // Mili: 复用缓冲的空数组常量（避免每次进入滚动路径都分配）
    private static final Entity[] EMPTY_ENTITY_ARRAY = new Entity[0];
    private static final long[] EMPTY_LONG_ARRAY = new long[0];

    /**
     * 分派实体 tick。
     */
    public void dispatch(long regionId,
                         RegionTickContext context,
                         ServerLevel level,
                         RegionizedWorldData regionizedWorldData) {
        // Mili: 虚拟线程 fallback —— 当前 dispatch 在 region tick thread 上跑，Folia 设置了
        // currentTickingWorldRegionizedData，但虚拟线程未来可能执行本 dispatch。
        // 显式设置 RegionDataThreadLocal，finally 清除（try-with-resources 模式）。
        final boolean threadLocalSet;
        if (RegionDataThreadLocal.getCurrent() == null && regionizedWorldData != null) {
            RegionDataThreadLocal.setCurrent(regionizedWorldData);
            threadLocalSet = true;
        } else {
            threadLocalSet = false;
        }
        try {
            dispatchInternal(regionId, context, level, regionizedWorldData);
        } finally {
            if (threadLocalSet) {
                RegionDataThreadLocal.clear();
            }
        }
    }

    /**
     * 实际 dispatch 逻辑 —— 由 dispatch() 调用（包装 RegionDataThreadLocal 设置/清除）。
     */
    private void dispatchInternal(long regionId,
                                   RegionTickContext context,
                                   ServerLevel level,
                                   RegionizedWorldData regionizedWorldData) {
        // Mili start - 现代化高性能实体 tick 系统（八层防卡死协同）
        //
        // ┌─────────────────────────────────────────────────────────────────────────┐
        // │ Layer 0（削峰）   滚动预算 + 跨 tick 轮转 —— 多实体区域 mspt 峰值削平     │
        // │ Layer 7（兜底）   全局时间/shard 预算   —— 类型无关本 tick 跳出          │
        // │ Layer 6（精细）   Kaiiju 类型级限流     —— removal 销毁 + limit 降频分片 │
        // │ Layer 5（分级）   按玩家距离分桶排序    —— 玩家近→远，远处 skip          │
        // │ Layer 4（治标）   玩家周围 chunk 预加载  —— chunk load 与移动并行        │
        // │ Layer 3（治本）   世界级硬上限清理       —— cap 触发按距离优先级 remove  │
        // │ Layer 2（监控）   LongAdder 高并发指标   —— ticked/skipped/removed/耗时  │
        // │ Layer 1（微观）   pushEntities 有界查询 + sensor 排序（上一轮已做）       │
        // └─────────────────────────────────────────────────────────────────────────┘
        //
        // 所有优化默认禁用：KaiijuEntityLimits.enabled=false（Kaiiju YAML）/
        // EntityTickPerformanceConfig 全 false/0/-1（原版行为），启用任意一项时按需激活，零功能回退。

        // Mili: Kaiiju tickLimiterStart/Finish 由外层 mili$tickRegion (line 1123 / line 1172)
        // 负责开/关 —— 这里**不**重复调用，避免 tickLimiterStart 被调两次（每次 region tick）。
        final boolean kaiijuEnabled = KaiijuEntityLimits.enabled;
        final EntityTickMetrics metrics = EntityTickPerformanceConfig.metricsEnabled
            ? regionMetrics.computeIfAbsent(regionId, k -> new EntityTickMetrics())
            : null;

        // ─── Layer 4：玩家周围 chunk 异步预加载（region tick 开头） ─────────────
        if (EntityTickPerformanceConfig.chunkPreloadEnabled) {
            try {
                PlayerChunkPreloader.preload(level, regionizedWorldData, context,
                    EntityTickPerformanceConfig.chunkPreloadRadiusChunks);
            } catch (Throwable t) {
                LOGGER.warn("[EntityTickDispatcher] PlayerChunkPreloader failed: {}", t.getMessage());
            }
        }

        // ─── Layer 4c：Nexus 区块需求预测（保守预取，需订阅） ─────────────
        // 复用同一 moonrise$loadChunksAsync 路径；未订阅玩家零开销。
        if (fun.bm.mili.nexus.chunk.NexusChunkIntelligenceHooks.isPredictionRunning()) {
            try {
                fun.bm.mili.nexus.chunk.NexusChunkIntelligenceHooks.onRegionTick(
                        level, regionizedWorldData, context);
            } catch (Throwable t) {
                LOGGER.warn("[EntityTickDispatcher] Nexus chunk prediction failed: {}", t.getMessage());
            }
        }

        // ─── Layer 5：实体优先级调度器（懒初始化） ───────────────────────────
        final boolean priorityEnabled = EntityTickPerformanceConfig.tickPriorityByDistance;
        final EntityPriorityScheduler priorityScheduler = priorityEnabled
            ? regionPriorities.computeIfAbsent(regionId, k -> new EntityPriorityScheduler(regionId, regionizedWorldData,
                EntityTickPerformanceConfig.tickPriorityBuckets,
                EntityTickPerformanceConfig.tickPriorityMaxDistanceChunks))
            : null;

        // ─── Layer 4b：新加载实体预激活 + 距离预算 ─────────────────────────────
        if (EntityTickPerformanceConfig.entityPreActivateEnabled && priorityScheduler != null) {
            try {
                EntityWarmupManager.warmup(level, regionizedWorldData, priorityScheduler);
            } catch (Throwable t) {
                LOGGER.warn("[EntityTickDispatcher] EntityWarmupManager failed: {}", t.getMessage());
            }
        }

        // ─── 获取当前 tick 的 ticking entities（按优先级排序，或原版顺序） ─────
        final long tickCounter = regionTickCounters
            .computeIfAbsent(regionId, k -> new java.util.concurrent.atomic.AtomicLong())
            .incrementAndGet();
        final Entity[] tickingEntities;
        final int skippedByPriority;
        if (priorityScheduler != null) {
            tickingEntities = priorityScheduler.getSortedTicking(tickCounter,
                EntityTickPerformanceConfig.tickPriorityRecalcIntervalTicks);
            skippedByPriority = priorityScheduler.getSkippedCount();
            if (metrics != null && skippedByPriority > 0) {
                metrics.recordSkippedBatch(skippedByPriority);
            }
        } else {
            tickingEntities = null; // 走 forEachTickingEntity 路径
            skippedByPriority = 0;
        }

        // ─── Layer 0：滚动预算削峰（多实体集中区域） ─────────────────────────
        // 仅在软预算启用且 region 实体规模达到门槛时介入；轻载 region 走原路径，行为零变化。
        final long smoothBudgetNanos =
                (long) (EntityTickPerformanceConfig.entityTickSmoothBudgetMs * 1_000_000.0);
        final boolean smoothEnabled = EntityTickPerformanceConfig.entityTickSmoothEnabled
                && smoothBudgetNanos > 0L
                && regionizedWorldData.getEntityCount()
                   >= EntityTickPerformanceConfig.entityTickSmoothMinEntities;
        final RegionRollout rollout = smoothEnabled
                ? rollouts.computeIfAbsent(regionId, k -> new RegionRollout())
                : null;

        final boolean budgetEnabled = EntityTickPerformanceConfig.entityTickBudgetMs > 0.0
            || EntityTickPerformanceConfig.entityTickShardSize > 0;
        final long budgetNanos = (long) (EntityTickPerformanceConfig.entityTickBudgetMs * 1_000_000.0);
        final int shardSize = EntityTickPerformanceConfig.entityTickShardSize;
        final long startNanos = (budgetEnabled || metrics != null) ? System.nanoTime() : 0L;
        final int[] tickedCounter = {0};

        // Mili start - perf: 单实体计时按需开启 —— metrics 关闭且慢实体告警阈值设为 0 时，
        // 热路径不再付出每实体两次 System.nanoTime() 的固定成本。
        final boolean perEntityTimed = metrics != null || RegionTickPoolConfig.perEntityWarnMs > 0L;
        final long slowEntityThresholdNanos = (long) (RegionTickPoolConfig.perEntityWarnMs * 1_000_000.0);
        // Mili end

        // 用于循环 ticking entities 的辅助 consumer
        final java.util.function.Consumer<Entity> tickAction = entity -> {
            if (entity.isRemoved()) return;
            if (level.tickRateManager().isEntityFrozen(entity)) return;

            long entityStartNanos = perEntityTimed ? System.nanoTime() : 0L;
            try {
                entity.checkDespawn();
            } catch (Throwable throwable) {
                LOGGER.error("[RegionTickPool] Entity checkDespawn failed for {} in region #{}", entity, regionId, throwable);
            }
            if (entity.isRemoved()) return;
            Entity vehicle = entity.getVehicle();
            if (vehicle != null) {
                if (!vehicle.isRemoved() && vehicle.hasPassenger(entity)) return;
                entity.stopRiding();
            }
            // Layer 6: Kaiiju 限流
            if (kaiijuEnabled) {
                KaiijuEntityThrottler.EntityThrottlerReturn throttle =
                    regionizedWorldData.entityThrottler.tickLimiterShouldSkip(entity);
                if (throttle.remove && !entity.hasCustomName()) {
                    entity.remove(Entity.RemovalReason.DISCARDED);
                    if (metrics != null) metrics.recordRemoved();
                    return;
                }
                if (throttle.skip) {
                    if (metrics != null) metrics.recordSkipped();
                    return;
                }
            }
            // Layer 7: 全局时间/shard 预算
            if (budgetEnabled) {
                if (shardSize > 0 && tickedCounter[0] >= shardSize) {
                    throw BUDGET_EXCEEDED;
                }
                if (budgetNanos > 0L && System.nanoTime() - startNanos > budgetNanos) {
                    throw BUDGET_EXCEEDED;
                }
            }
            level.guardEntityTick(level::tickNonPassenger, entity);
            tickedCounter[0]++;

            // Mili start - perf: 计时与慢实体诊断只在需要时进行（见 perEntityTimed）
            if (perEntityTimed) {
                long entityElapsedNanos = System.nanoTime() - entityStartNanos;
                if (metrics != null) metrics.recordTicked(entityElapsedNanos);
                if (entityElapsedNanos >= slowEntityThresholdNanos) {
                    recordSlowEntity(entity, entityElapsedNanos / 1_000_000, regionId);
                }
            }
            // Mili end
        };

        boolean budgetExceeded = false;
        try {
            if (smoothEnabled) {
                // Mili start - Layer 0：滚动预算 + 跨 tick 轮转，削平多实体集中区域的 tick/mspt 峰值。
                // 超预算的实体不丢弃，而是记锚点轮转到后续 tick 补齐（绝不永久跳过）。
                final Entity[] base;
                final int n;
                if (tickingEntities != null) {
                    // 已有优先级排序数组（近→远），直接在其上轮转：近处实体天然优先
                    base = tickingEntities;
                    n = tickingEntities.length;
                } else {
                    final int[] size = {0};
                    base = snapshotTicking(rollout, regionizedWorldData, size);
                    n = size[0];
                }
                if (metrics != null) metrics.recordSnapshotSize(n);
                final long[] ids = rollout.ensureIds(n);
                for (int i = 0; i < n; i++) {
                    ids[i] = base[i].getId();
                }
                final int deferred = rolloutTick(rollout, base, ids, n, smoothBudgetNanos, tickAction);
                if (deferred > 0 && metrics != null) {
                    metrics.recordDeferred(deferred);
                    metrics.recordRolloutTick();
                }
                // Mili end
            } else if (tickingEntities != null) {
                // 优先级排序路径：用 for 替代 forEachTickingEntity（与 Consumer 同语义但允许 throw 跳出）
                // P3 接入：依赖图拓扑序（载具先于乘客），仅同线程顺序重排
                if (RegionTickPoolConfig.entityDependencyOrder && tickingEntities.length > 1) {
                    tickInDependencyOrder(tickingEntities, tickAction);
                } else {
                    for (int i = 0; i < tickingEntities.length; i++) {
                        tickAction.accept(tickingEntities[i]);
                    }
                }
            } else {
                // 原版路径：forEachTickingEntity
                regionizedWorldData.forEachTickingEntity(tickAction);
            }
        } catch (TickBudgetExceededException e) {
            budgetExceeded = true;
        } finally {
            // Mili: tickLimiterFinish 由外层 mili$tickRegion line 1172 统一调用
            // （不依赖 dagResult，两条路径都会执行）—— 这里**不**调用，避免双边重复
            // finish 会让 continueFrom 翻倍、toTick 翻倍，彻底破坏限流逻辑
            if (metrics != null) {
                metrics.recordTickCompletion(budgetExceeded);
                metrics.recordLastTick(System.nanoTime() - startNanos);
            }
        }

        // Layer 3: 世界级硬上限清理
        if (EntityTickPerformanceConfig.entityCleanupCap > 0) {
            long now = System.currentTimeMillis();
            Long lastMs = lastCleanupMs.get(regionId);
            if (lastMs == null || now - lastMs >= EntityTickPerformanceConfig.entityCleanupIntervalMs) {
                lastCleanupMs.put(regionId, now);
                EntityCleanupManager.tick(level, regionizedWorldData,
                    EntityTickPerformanceConfig.entityCleanupCap,
                    EntityTickPerformanceConfig.entityCleanupMinPlayerDistance,
                    metrics);
            }
        }
        // Mili end

        // 限制慢实体诊断队列大小
        trimSlowEntityLog();
    }

    /**
     * P3 接入（安全边界内）：按依赖图拓扑序 tick 实体 —— 载具先于乘客。
     *
     * <p><b>边界声明</b>：实体 tick 依赖 Folia 的线程本地 region 数据
     * （{@code Level.getLocalPlayers()}），因此本方法<b>只做同一 region tick 线程上
     * 的顺序重排</b>，不做跨线程实体并行。Phase 拆分的跨线程实体模拟
     * （{@code EntitySimulator}）需要 Folia 侧线程注册与 NMS patch 支持才能安全启用。</p>
     *
     * <p>实现注意：{@link fun.bm.mili.lmili.thread.runtime.entity.EntityDependencyGraph#topologicalSort}
     * 基于 Kahn 算法，处于依赖环中的实体会被静默省略 —— 必须兜底回填（按原顺序），
     * 否则环上实体会被跳过 tick。</p>
     */
    private void tickInDependencyOrder(final Entity[] entities,
                                       final java.util.function.Consumer<Entity> tickAction) {
        final fun.bm.mili.lmili.thread.runtime.entity.EntityDependencyGraph graph =
                new fun.bm.mili.lmili.thread.runtime.entity.EntityDependencyGraph();
        // Mili start - perf: 原实现用 HashMap<Long,Entity>（每个 entry 两个包装对象），
        // 且每 tick 一个实体都要 O(n) 反查数组下标，整体 O(n²)/region/tick；
        // entityDependencyOrder 默认为 true，属生产热路径。改为 fastutil 原始类型映射
        // + id→下标直达，复杂度降为 O(n)，语义不变。
        final it.unimi.dsi.fastutil.longs.Long2ObjectMap<Entity> byId =
                new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>(entities.length * 2);
        final it.unimi.dsi.fastutil.longs.Long2IntMap idToIndex =
                new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap(entities.length * 2);
        idToIndex.defaultReturnValue(-1);
        for (int i = 0; i < entities.length; i++) {
            final Entity entity = entities[i];
            if (entity.isRemoved()) continue;
            final long id = entity.getId();
            byId.put(id, entity);
            idToIndex.put(id, i);
            final Entity vehicle = entity.getVehicle();
            if (vehicle != null && !vehicle.isRemoved()) {
                // 乘客依赖载具：拓扑序保证载具先被 tick
                graph.addDependency(id, vehicle.getId());
            }
        }

        final it.unimi.dsi.fastutil.longs.LongList ordered =
                graph.topologicalSortPrimitive(byId.keySet());
        final boolean[] ticked = new boolean[entities.length];
        for (int oi = 0, on = ordered.size(); oi < on; oi++) {
            final int index = idToIndex.get(ordered.getLong(oi));
            if (index < 0) continue;
            tickAction.accept(entities[index]);
            ticked[index] = true;
        }
        // Mili end
        // Kahn 环兜底：拓扑排序省略的实体（互相骑乘等环）按原顺序补 tick
        for (int i = 0; i < entities.length; i++) {
            if (!ticked[i]) {
                tickAction.accept(entities[i]);
            }
        }
    }

    /**
     * Layer 0：快照当前 region 的 ticking entities 到复用缓冲（避免每 tick 分配数组）。
     *
     * <p>容量上界取 {@code RegionizedWorldData.getEntityCount()}（{@code allEntities ⊇ ticking}），
     * 因此正常情况不会越界；该不变式由 Folia 的实体归属维护保证。</p>
     *
     * @param sizeOut 长度 1 的输出数组，带回实际快照实体数
     * @return 快照数组（前 {@code sizeOut[0]} 个元素有效）
     */
    private Entity[] snapshotTicking(final RegionRollout rollout,
                                     final RegionizedWorldData regionizedWorldData,
                                     final int[] sizeOut) {
        Entity[] buf = rollout.snapshot;
        final int cap = Math.max(0, regionizedWorldData.getEntityCount());
        if (buf.length < cap) {
            buf = new Entity[cap];
            rollout.snapshot = buf;
        }
        final Entity[] target = buf;
        final int[] count = {0};
        regionizedWorldData.forEachTickingEntity(entity -> target[count[0]++] = entity);
        sizeOut[0] = count[0];
        return target;
    }

    /**
     * Layer 0：从轮转窗口的锚点继续推进实体 tick，直到软预算耗尽或走完一整圈。
     *
     * <p><b>至少推进一个实体</b>：即使单个实体自身的 tick 就超过整轮预算，也保证游标前进，
     * 避免锚点卡死在同一位置、导致其后实体永远得不到 tick。</p>
     *
     * @param base        待 tick 的实体数组（已排序或快照顺序）
     * @param ids         与 {@code base} 同序的实体 id（用于锚点定位）
     * @param n           有效长度
     * @param budgetNanos 本轮软预算（纳秒，墙钟）
     * @return 本轮因软预算未 tick、顺延到后续 tick 的实体数（{@code 0} 表示走完一整圈）
     */
    private int rolloutTick(final RegionRollout rollout,
                            final Entity[] base,
                            final long[] ids,
                            final int n,
                            final long budgetNanos,
                            final java.util.function.Consumer<Entity> tickAction) {
        final RolloutWindow window = rollout.window;
        if (n <= 0) {
            window.complete();
            return 0;
        }
        final int start = window.isActive() ? window.locateStart(ids, n) : 0;
        final long startNanos = System.nanoTime();
        int i = start;
        do {
            tickAction.accept(base[i]);
            i++;
        } while (i < n && System.nanoTime() - startNanos <= budgetNanos);

        if (i >= n) {
            // 走完一整圈 —— 清空锚点，下一 tick 回到普通路径（新实体立即参与调度）
            window.complete();
            return 0;
        }
        // 锚点记录「最后一个已成功 tick 的实体」，下一 tick 从其之后继续
        window.pause(ids[i - 1]);
        return n - i;
    }

    /**
     * 记录慢实体的诊断信息。
     */
    private void recordSlowEntity(net.minecraft.world.entity.Entity entity, long elapsedMs, long regionId) {
        String entityInfo = String.format("%s[id=%d] at [%.1f, %.1f, %.1f] took %dms in region #%d",
                entity.getType().toString(), entity.getId(),
                entity.getX(), entity.getY(), entity.getZ(),
                elapsedMs, regionId);
        // 修复：使用有界队列，队列满时自动丢弃最旧条目
        if (!slowEntities.offer(entityInfo)) {
            // 队列已满，移除最旧条目后重新尝试
            slowEntities.poll();
            slowEntities.offer(entityInfo);
        }
    }

    /**
     * 限制慢实体诊断队列大小（保留最近 N 条）。
     * 修复：ArrayBlockingQueue 本身有界，无需手动 trim。
     * 保留此方法用于兼容性。
     */
    private void trimSlowEntityLog() {
        // ArrayBlockingQueue 自动维护大小限制，无需手动清理
    }

    /**
     * 获取慢实体诊断信息。
     */
    public ArrayList<String> getSlowEntityDiagnostics() {
        return new ArrayList<>(slowEntities);
    }

    /**
     * region 销毁钩子 —— 由 {@link RegionTickDispatcher#unregisterRegion} 调用。
     *
     * <p>清理该 region 在 EntityTickDispatcher 内部的 per-region 状态：
     * <ul>
     *   <li>{@link EntityPriorityScheduler} 实例（按 regionId 缓存的优先级调度器）</li>
     *   <li>region 指标（{@link EntityTickMetrics}）</li>
     *   <li>上次清理时间戳（{@code lastCleanupMs}）</li>
     *   <li>region tick 计数器（{@code regionTickCounters}）</li>
     *   <li>滚动预算状态（{@link RegionRollout}，含游标与快照缓冲）</li>
     * </ul>
     *
     * <p>不清理 {@code slowEntities} 队列 —— 慢实体诊断是跨 region 全局日志，保留供运维事后分析。
     */
    public void onRegionDestroyed(final long regionId) {
        final EntityPriorityScheduler scheduler = regionPriorities.remove(regionId);
        if (scheduler != null) {
            scheduler.clear();
        }
        regionMetrics.remove(regionId);
        lastCleanupMs.remove(regionId);
        regionTickCounters.remove(regionId);
        rollouts.remove(regionId);
        LOGGER.debug("[EntityTickDispatcher] Cleaned up per-region state for region #{}", regionId);
    }

    /**
     * 获取统计信息。
     */
    public Map<String, Object> getStats() {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("slow_entity_diagnostics", new ArrayList<>(slowEntities));
        // Mili: 每 region 指标快照 —— 运维诊断 / 自适应调优用
        final Map<Long, Map<String, Object>> regionStats = new LinkedHashMap<>();
        regionMetrics.forEach((regionId, m) -> regionStats.put(regionId, m.snapshot()));
        stats.put("region_entity_metrics", regionStats);
        return stats;
    }

    /**
     * 获取指定 region 的指标快照（不存在则返回 null）。
     */
    public Map<String, Object> getRegionMetrics(final long regionId) {
        final EntityTickMetrics m = regionMetrics.get(regionId);
        return m == null ? null : m.snapshot();
    }

    /**
     * per-region 滚动预算状态（Layer 0）。
     *
     * <p><b>线程</b>：实例归属于单个 region，只在该 region 的 tick 线程上读写
     * （与 {@link EntityPriorityScheduler} 相同的假设），不做同步；
     * region 销毁时由 {@link #onRegionDestroyed} 移除。</p>
     */
    private static final class RegionRollout {
        /** 跨 tick 轮转窗口（锚点 + 定位） */
        final RolloutWindow window = new RolloutWindow();
        /** 复用的 ticking实体 快照缓冲 */
        Entity[] snapshot = EMPTY_ENTITY_ARRAY;
        /** 与 {@link #snapshot} 同序的实体 id 缓冲（用于锚点定位） */
        long[] ids = EMPTY_LONG_ARRAY;

        long[] ensureIds(final int minCap) {
            if (this.ids.length < minCap) {
                this.ids = new long[minCap];
            }
            return this.ids;
        }
    }

    /**
     * 时间/shard 预算超限控制流异常 —— 单例 + 关闭 stack trace，零开销跳出 forEachTickingEntity。
     * 不参与正常错误处理，仅作控制流信号。
     */
    private static final class TickBudgetExceededException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        TickBudgetExceededException() {
            // disable stack trace + suppression + writable —— 纯控制流异常
            super(null, null, false, false);
        }
        // 再次防御性关闭 fillInStackTrace，防止子类/JVM 反射启用
        @Override
        public synchronized Throwable fillInStackTrace() {
            return this;
        }
    }
}
