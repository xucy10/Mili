package fun.bm.mili.lmili.thread.runtime.entity;

import com.mojang.logging.LogUtils;
import org.slf4j.Logger;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Entity 并行模拟器 —— 按 Phase 拆分 Entity Tick。
 *
 * <p>流程：
 * <ol>
 *   <li>收集所有 Entity</li>
 *   <li>构建依赖图（EntityDependencyGraph）</li>
 *   <li>按 Phase 顺序执行：</li>
 *   <ul>
 *     <li>Phase 内并行处理 Entity</li>
 *     <li>Phase 间同步（CountDownLatch）</li>
 *   </ul>
 *   <li>Commit 阶段提交状态</li>
 * </ol>
 *
 * <h3>线程安全</h3>
 * <p>每个 Phase 内部可以并行，Phase 间需要同步。
 */
public final class EntitySimulator {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 线程池 */
    private final ExecutorService executor;

    /** Entity 依赖图 */
    private final EntityDependencyGraph dependencyGraph;

    /** 是否正在运行 */
    private final AtomicBoolean running = new AtomicBoolean(true);

    /** 超时时间（毫秒） */
    private final long timeoutMillis;

    // Mili start - P3 缺口补齐：阶段完成记录（dependenciesSatisfied 的真实数据源）
    /** 当前 tick 周期内各实体已完成的 Phase；tickEntities 开始时清空 */
    private final ConcurrentHashMap<Long, java.util.Set<EntitySimulationPhase>> completedPhases =
            new ConcurrentHashMap<>();

    /** 当前 tick 周期参与的实体集合 —— 依赖实体不在集合中时不阻塞 */
    private volatile java.util.Set<Long> currentTickEntityIds = java.util.Set.of();
    // Mili end

    /** Phase 执行顺序（executionOrder 缓存） */
    private static final EntitySimulationPhase[] PHASE_ORDER = EntitySimulationPhase.executionOrder();

    /**
     * 创建 Entity 模拟器。
     *
     * @param executor        线程池
     * @param dependencyGraph Entity 依赖图
     * @param timeoutMillis   超时时间
     */
    public EntitySimulator(ExecutorService executor,
                            EntityDependencyGraph dependencyGraph,
                            long timeoutMillis) {
        this.executor = executor;
        this.dependencyGraph = dependencyGraph;
        this.timeoutMillis = timeoutMillis;
    }

    /**
     * 创建默认 Entity 模拟器。
     */
    public EntitySimulator(ExecutorService executor) {
        this(executor, new EntityDependencyGraph(), 50);
    }

    /**
     * 执行一个完整的 Entity Tick 周期。
     *
     * @param entities     要 Tick 的 Entity 列表
     * @param tickFunction 每个 Entity 每个 Phase 的执行函数
     * @return true 如果成功完成
     */
    public boolean tickEntities(List<EntityTickData> entities,
                                 EntityTickFunction tickFunction) {
        if (!running.get()) return false;

        // P3 缺口补齐：每个 tick 周期重置阶段完成记录与参与实体集合
        completedPhases.clear();
        currentTickEntityIds = java.util.Collections.unmodifiableSet(
                entities.stream().map(EntityTickData::entityId)
                        .collect(java.util.stream.Collectors.toSet()));

        // 按 Phase 顺序执行
        for (EntitySimulationPhase phase : EntitySimulationPhase.executionOrder()) {
            if (!running.get()) return false;

            if (!executePhase(phase, entities, tickFunction)) {
                return false;
            }
        }

        return true;
    }

    /**
     * 执行一个 Phase。
     *
     * @param phase        当前阶段
     * @param entities     Entity 列表
     * @param tickFunction 执行函数
     * @return true 如果成功完成
     */
    private boolean executePhase(EntitySimulationPhase phase,
                                  List<EntityTickData> entities,
                                  EntityTickFunction tickFunction) {
        // 拓扑排序（考虑依赖关系）
        List<Long> sortedEntityIds = dependencyGraph.topologicalSort(
                entities.stream().map(EntityTickData::entityId).toList()
        );

        // 创建 CountDownLatch
        CountDownLatch latch = new CountDownLatch(entities.size());

        // 提交所有 Entity 的当前 Phase 任务
        for (EntityTickData entity : entities) {
            executor.submit(() -> {
                try {
                    // 检查依赖是否已满足
                    if (dependenciesSatisfied(entity.entityId(), phase)) {
                        tickFunction.tick(phase, entity);
                    }
                } catch (Throwable t) {
                    // Mili start - fix: 原先 catch(Exception) 后完全静默（无任何日志），
                    // 实体 Phase 异常无法观测且 Error 会杀死提交线程。改为记录并捕获 Throwable。
                    LOGGER.error("[EntitySimulator] Phase {} tick failed for entity {}",
                            phase, entity.entityId(), t);
                    // Mili end
                } finally {
                    // P3 缺口补齐：记录本实体已完成当前 Phase（dependenciesSatisfied 数据源）。
                    // 依赖未满足而跳过的情况也标记完成 —— Phase 间屏障（latch）保证全局推进，
                    // 跳过的实体的重试语义由上层调用方决定，不能让单个实体卡死整个屏障。
                    completedPhases.computeIfAbsent(entity.entityId(),
                            k -> ConcurrentHashMap.newKeySet()).add(phase);
                    latch.countDown();
                }
            });
        }

        // 等待所有 Entity 完成当前 Phase
        try {
            return latch.await(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 检查 Entity 的依赖是否已满足。
     *
     * <p><b>P3 缺口补齐</b>：此前是恒返回 {@code true} 的占位实现（注释自认"简化实现"）。
     * 真实语义：本实体依赖的所有实体（{@link EntityDependencyGraph} 中的边）
     * 必须已完成当前 Phase 的<b>前一阶段</b>。Phase 间由 {@code CountDownLatch}
     * 屏障同步 —— 正常情况下该检查恒真；若未来移除屏障改为细粒度推进，
     * 本检查即提供真实的依赖门控。</p>
     *
     * <p>宽容规则：依赖实体不在本 tick 参与集合中时不阻塞（无法等待缺席者）。</p>
     */
    private boolean dependenciesSatisfied(long entityId, EntitySimulationPhase phase) {
        final java.util.Set<Long> dependencies = dependencyGraph.getDependencies(entityId);
        if (dependencies.isEmpty()) {
            return true;
        }
        final EntitySimulationPhase previous = previousPhaseOf(phase);
        if (previous == null) {
            return true; // 第一个阶段无前置
        }
        for (Long dependency : dependencies) {
            if (!currentTickEntityIds.contains(dependency)) {
                continue; // 依赖实体不参与本 tick → 不阻塞
            }
            final java.util.Set<EntitySimulationPhase> done = completedPhases.get(dependency);
            if (done == null || !done.contains(previous)) {
                return false;
            }
        }
        return true;
    }

    /** 返回执行顺序中 phase 的前一阶段；首阶段返回 null。 */
    private static EntitySimulationPhase previousPhaseOf(EntitySimulationPhase phase) {
        for (int i = 0; i < PHASE_ORDER.length; i++) {
            if (PHASE_ORDER[i] == phase) {
                return i > 0 ? PHASE_ORDER[i - 1] : null;
            }
        }
        return null;
    }

    /**
     * 停止模拟器。
     */
    public void stop() {
        running.set(false);
    }

    public boolean isRunning() {
        return running.get();
    }

    /**
     * Entity Tick 数据。
     */
    public record EntityTickData(
            long entityId,
            long regionId,
            long generationId,
            Object entityHandle // 实际的 Entity 句柄，由 NMS 提供
    ) {}

    /**
     * Entity Tick 函数。
     */
    @FunctionalInterface
    public interface EntityTickFunction {
        /**
         * 执行 Entity 的一个 Phase。
         *
         * @param phase  当前阶段
         * @param entity Entity 数据
         */
        void tick(EntitySimulationPhase phase, EntityTickData entity);
    }
}
