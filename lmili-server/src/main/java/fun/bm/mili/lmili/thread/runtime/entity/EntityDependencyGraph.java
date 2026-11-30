package fun.bm.mili.lmili.thread.runtime.entity;

import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;

import java.util.*;

/**
 * Entity 依赖图 —— 表达 Entity 之间的依赖关系。
 *
 * <p>如果：
 * <pre>
 * Entity A
 *    │
 *    ▼
 * Collision
 *    │
 *    ▼
 * Entity B
 * </pre>
 *
 * <p>不能简单：{@code A || B}
 *
 * <p>必须表达：{@code A → Collision → B}
 *
 * <h3>使用场景</h3>
 * <ul>
 *   <li>碰撞检测依赖：A 碰撞 B 时，A 必须在 B 之前完成 Movement</li>
 *   <li>骑乘关系：乘客依赖坐骑的移动</li>
 *   <li>攻击关系：攻击者的伤害计算依赖被攻击者的位置</li>
 * </ul>
 */
public final class EntityDependencyGraph {

    // Mili start - perf: 原实现用 ConcurrentHashMap<Long, Set<Long>>，每个依赖边产生
    // key/value/Set/元素共多个包装对象；而本图在 region tick 热路径上每 tick 新建并填充。
    // 改为 fastutil 原始类型结构（key 为 long），语义不变。
    /** Entity 依赖关系：entityId -> 依赖此 Entity 的其他 Entity */
    private final Long2ObjectMap<LongSet> dependencies = new Long2ObjectOpenHashMap<>();

    /** Entity 被依赖关系：entityId -> 此 Entity 依赖的其他 Entity */
    private final Long2ObjectMap<LongSet> dependents = new Long2ObjectOpenHashMap<>();
    // Mili end

    /**
     * 添加依赖关系。
     *
     * @param dependent 依赖者
     * @param dependency 被依赖者
     */
    public void addDependency(long dependent, long dependency) {
        this.dependencies.computeIfAbsent(dependency, k -> new LongOpenHashSet()).add(dependent);
        this.dependents.computeIfAbsent(dependent, k -> new LongOpenHashSet()).add(dependency);
    }

    /**
     * 移除依赖关系。
     */
    public void removeDependency(long dependent, long dependency) {
        LongSet deps = this.dependencies.get(dependency);
        if (deps != null) {
            deps.remove(dependent);
        }
        LongSet depts = this.dependents.get(dependent);
        if (depts != null) {
            depts.remove(dependency);
        }
    }

    /**
     * 获取依赖于指定 Entity 的所有 Entity。
     */
    public Set<Long> getDependents(long entityId) {
        LongSet set = this.dependencies.get(entityId);
        return set != null ? Collections.unmodifiableSet(set) : Collections.emptySet();
    }

    /**
     * 获取指定 Entity 依赖的所有 Entity。
     */
    public Set<Long> getDependencies(long entityId) {
        LongSet set = this.dependents.get(entityId);
        return set != null ? Collections.unmodifiableSet(set) : Collections.emptySet();
    }

    /**
     * 移除 Entity 的所有依赖关系。
     */
    public void removeEntity(long entityId) {
        // 移除此 Entity 作为依赖者的关系
        LongSet deps = this.dependents.remove(entityId);
        if (deps != null) {
            for (final long dep : deps) {
                LongSet set = this.dependencies.get(dep);
                if (set != null) {
                    set.remove(entityId);
                }
            }
        }

        // 移除此 Entity 作为被依赖者的关系
        LongSet depts = this.dependencies.remove(entityId);
        if (depts != null) {
            for (final long dept : depts) {
                LongSet set = this.dependents.get(dept);
                if (set != null) {
                    set.remove(entityId);
                }
            }
        }
    }

    /**
     * 拓扑排序 —— 返回 ExecutionOrder。
     *
     * <p>保证：如果 A 依赖 B，则 B 在 A 之前执行。
     */
    public List<Long> topologicalSort(Collection<Long> entityIds) {
        // Kahn's algorithm
        Map<Long, Integer> inDegree = new HashMap<>();
        Map<Long, Set<Long>> adj = new HashMap<>();

        // 初始化
        for (Long id : entityIds) {
            inDegree.put(id, 0);
            adj.put(id, new HashSet<>());
        }

        // 构建子图
        for (Long id : entityIds) {
            Set<Long> deps = getDependencies(id);
            for (Long dep : deps) {
                if (inDegree.containsKey(dep)) {
                    adj.get(dep).add(id);
                    inDegree.put(id, inDegree.get(id) + 1);
                }
            }
        }

        // BFS
        Queue<Long> queue = new LinkedList<>();
        for (Map.Entry<Long, Integer> entry : inDegree.entrySet()) {
            if (entry.getValue() == 0) {
                queue.offer(entry.getKey());
            }
        }

        List<Long> result = new ArrayList<>();
        while (!queue.isEmpty()) {
            Long current = queue.poll();
            result.add(current);

            for (Long neighbor : adj.get(current)) {
                int newDegree = inDegree.get(neighbor) - 1;
                inDegree.put(neighbor, newDegree);
                if (newDegree == 0) {
                    queue.offer(neighbor);
                }
            }
        }

        return result;
    }

    /**
     * 原始类型拓扑排序 —— 语义同 {@link #topologicalSort(Collection)}，但全程使用 fastutil 原始容器，
     * 避免热路径上每个实体/每条边产生 Long 装箱与 HashSet 包装对象。
     *
     * <p>实现为独立方法而非改写原方法：保留旧签名供非热路径/既有调用者使用；
     * 本方法假定 {@code entityIds} 为不重复的 long 集合视图（通常来自
     * {@code Long2ObjectMap.keySet()}），且图中不存在与外部实体相连的孤立依赖。</p>
     */
    public LongList topologicalSortPrimitive(LongSet entityIds) {
        final int n = entityIds.size();
        if (n == 0) {
            return new LongArrayList(0);
        }

        // 1. 入参数组化 + id -> index（仅纳入入参集合内的节点，外部依赖自动忽略）
        final long[] ids = new long[n];
        final Long2IntMap index = new Long2IntOpenHashMap(n * 2);
        index.defaultReturnValue(-1);
        final int[] inDegree = new int[n];
        final Long2ObjectMap<LongSet> adj = new Long2ObjectOpenHashMap<>(Math.max(8, n / 2));

        int i = 0;
        for (final long id : entityIds) {
            ids[i] = id;
            index.put(id, i);
            i++;
        }

        // 2. 子图构建：dependent -> dependency 视为 dependency 先于 dependent
        for (i = 0; i < n; i++) {
            final LongSet deps = this.dependents.get(ids[i]);
            if (deps == null) {
                continue;
            }
            for (final long dep : deps) {
                final int depIdx = index.get(dep);
                if (depIdx < 0) {
                    continue;
                }
                LongSet out = adj.get(dep);
                if (out == null) {
                    out = new LongOpenHashSet(2);
                    adj.put(dep, out);
                }
                out.add(ids[i]);
                inDegree[i]++;
            }
        }

        // 3. Kahn BFS（FIFO 保持稳定序）
        final LongArrayFIFOQueue queue = new LongArrayFIFOQueue(n);
        for (i = 0; i < n; i++) {
            if (inDegree[i] == 0) {
                queue.enqueue(ids[i]);
            }
        }

        final LongList result = new LongArrayList(n);
        while (!queue.isEmpty()) {
            final long current = queue.dequeueLong();
            result.add(current);

            final LongSet neighbors = adj.get(current);
            if (neighbors == null) {
                continue;
            }
            for (final long neighbor : neighbors) {
                final int nIdx = index.get(neighbor);
                if (nIdx >= 0 && --inDegree[nIdx] == 0) {
                    queue.enqueue(neighbor);
                }
            }
        }

        return result;
    }

    /**
     * 清除所有依赖关系。
     */
    public void clear() {
        dependencies.clear();
        dependents.clear();
    }

    /**
     * 获取 Entity 数量。
     */
    public int size() {
        return dependents.size();
    }
}
