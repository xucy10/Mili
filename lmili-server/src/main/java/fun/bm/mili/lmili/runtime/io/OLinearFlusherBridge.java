package fun.bm.mili.lmili.runtime.io;

import com.mojang.logging.LogUtils;
import fun.bm.mili.lmili.data.OptimizedLinearRegionFile;
import fun.bm.mili.lmili.utils.OptimizedLinearRegionFileFlusher;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * O-Linear flusher 桥 —— 把现有 {@link OptimizedLinearRegionFileFlusher} 接进反馈环
 * （ARCHITECTURE_AdaptiveRuntime.md §3.16：反馈环的"O-Linear 侧"，最关键的新类）。
 *
 * <p>设计原则（D-08）：<strong>不改造 flusher 内部</strong>，通过可选观察者钩子
 * （{@link FlusherObserver}）在 flusher 的 checker 周期末尾回调本桥；本桥统计计数器并暴露
 * {@link IOStateProbe}。若 flusher 未注入钩子（兼容旧路径），本桥仍可工作（计数为零）。
 *
 * <p>优先级数据流（D-22）：regionId → FlushPriority 映射表（ConcurrentHashMap），由
 * {@link PersistencePriority#evaluate}（合成公式）+ PolicyController 裁决后经
 * IOController.setFlushPriority 写入；flusher 派发 sync 前经本桥查询：
 * IO_PRESSURE 下 LOW/DEFERRED 任务暂缓派发（记入 pending）。本桥只消费最终等级，<strong>不参与打分</strong>。
 */
public final class OLinearFlusherBridge implements IOStateProbe, FlusherObserver {

    private static final Logger LOGGER = LogUtils.getLogger();

    // ---- 计数器（IO worker 线程写，LongAdder 无锁）----
    private final LongAdder totalSyncs = new LongAdder();
    private final LongAdder totalSyncNanos = new LongAdder();
    private final LongAdder totalBytesWritten = new LongAdder();
    private final LongAdder activeSyncs = new LongAdder();   // 进 add / 出 subtract
    // Mili start - fix: 已提交进 Executor 但仍在等待队列、尚未开跑的 sync 数。
    // 此前 queueDepth = activeSyncs + pending，漏掉了这一段，导致排水判断可能过早认定排空。
    private final LongAdder queuedSyncs = new LongAdder();
    // Mili end
    private final LongAdder deferredSyncs = new LongAdder();
    private final LongAdder cycleCount = new LongAdder();
    // p99：环形直方图（2048 槽，纳秒对数分桶），采样读
    private final P99Histogram latencyHistogram = new P99Histogram();

    // ---- 优先级映射 ----
    // Mili start - fix: 键空间分离 —— 文件稳定键、regionId、优先级各自独立索引，
    // 不再让同一张 Map 的 value 在「regionId」与「stableFileKey」之间被覆盖。
    /** 文件稳定键 → 该文件的显式 flush 优先级（缺省视为未指定）。 */
    private final ConcurrentHashMap<Long, FlushPriority> priorities = new ConcurrentHashMap<>();
    /** regionId → 区域级 flush 优先级（策略层下发的键）。 */
    private final ConcurrentHashMap<Long, FlushPriority> regionPriorities = new ConcurrentHashMap<>();
    /** regionId → 属于该区域的受管文件集合。 */
    private final ConcurrentHashMap<Long, Set<OptimizedLinearRegionFile>> regionFiles = new ConcurrentHashMap<>();
    // Mili end

    /**
     * P1-1 / C3：region 销毁时清理该 region 的优先级、文件映射与待处理集合。
     */
    public void onRegionDestroyed(long regionId) {
        this.regionPriorities.remove(regionId);
        final Set<OptimizedLinearRegionFile> files = this.regionFiles.remove(regionId);
        if (files != null) {
            for (final OptimizedLinearRegionFile file : files) {
                final Long key = this.fileKeys.remove(file);
                this.fileRegions.remove(file);
                if (key != null) {
                    this.priorities.remove(key);
                    this.pending.remove(key);
                }
            }
        }
    }

    // ================= 文件注册钩子（FlusherObserver） =================

    /**
     * 受管文件加入 —— 建立 file→regionId 映射，使优先级/延期机制真正生效。
     *
     * <p><b>修复的核心缺陷</b>：此前文件只进入 flusher 的本地集合，
     * 桥的 {@link #fileRegions} 永远为空 ⇒ {@link #onDispatch} 永远 fail-open ⇒
     * "IO_PRESSURE 下按优先级延期 flush" 的反馈环从未生效。
     *
     * <p><b>regionId 推导</b>：region 文件覆盖 32×32 区块（{@code REGION_SHIFT = 5}），
     * 与 Folia 的 region id 不是同一坐标系 —— 因此这里用文件自身的<b>稳定标识</b>
     * （master 文件路径的哈希）作为键，保证同一文件在生命周期内映射稳定，
     * 且 region 销毁时能按同一键精确清理。
     */
    @Override
    public void onFileAdded(final OptimizedLinearRegionFile file) {
        if (file == null) {
            return;
        }
        final long key = stableFileKey(file);
        this.fileKeys.put(file, key);
        // 新文件默认按 NORMAL 优先级进入；后续可由 IOController.setFlushPriority 覆盖
        this.priorities.putIfAbsent(key, FlushPriority.NORMAL);
        // 若该文件已在 registerFile 中登记过 regionId，则立即应用区域级优先级
        final Long regionId = this.fileRegions.get(file);
        if (regionId != null) {
            final FlushPriority rp = this.regionPriorities.get(regionId);
            if (rp != null && rp != FlushPriority.NORMAL) {
                this.priorities.put(key, rp);
            }
        }
    }

    /**
     * 受管文件移除 —— 清理映射，避免残留（region 文件会随世界卸载而关闭）。
     */
    @Override
    public void onFileRemoved(final OptimizedLinearRegionFile file) {
        if (file == null) {
            return;
        }
        final Long key = this.fileKeys.remove(file);
        final Long regionId = this.fileRegions.remove(file);
        if (regionId != null) {
            final Set<OptimizedLinearRegionFile> files = this.regionFiles.get(regionId);
            if (files != null) {
                files.remove(file);
                if (files.isEmpty()) {
                    this.regionFiles.remove(regionId, files);
                }
            }
        }
        if (key != null) {
            this.priorities.remove(key);
            this.pending.remove(key);
        }
    }

    /**
     * 文件稳定键 —— 由 master 文件路径派生，与 Folia region id 无关。
     *
     * <p>用路径字符串的哈希而非 {@code hashCode()}（后者受对象身份影响，不稳定）。
     */
    private static long stableFileKey(final OptimizedLinearRegionFile file) {
        try {
            final String path = file.getMasterFilePathString();
            return path == null ? System.identityHashCode(file) : path.hashCode() & 0x7FFFFFFFFFFFFFFFL;
        } catch (Throwable t) {
            return System.identityHashCode(file) & 0x7FFFFFFFFFFFFFFFL;
        }
    }

    // ---- 文件映射（Mili start - fix：file→stableKey 与 file→regionId 分离）----
    /** 文件 → 稳定键（OLinear 内部粒度；派发/延期/完成回调查这个）。 */
    private final ConcurrentHashMap<OptimizedLinearRegionFile, Long> fileKeys = new ConcurrentHashMap<>();
    /** 文件 → Folia region id（策略层粒度；由 registerFile 建立）。 */
    private final ConcurrentHashMap<OptimizedLinearRegionFile, Long> fileRegions = new ConcurrentHashMap<>();
    // Mili end

    // ---- 待同步区（排队中/延后中的 region 集合）----
    private final ConcurrentHashMap.KeySetView<Long, Boolean> pending = ConcurrentHashMap.newKeySet();

    // ---- 现有 flusher 引用（包装，不修改内部；可能晚绑定）----
    private volatile OptimizedLinearRegionFileFlusher flusher;

    // ---- 压力标记（由 IOController 经受控通道写入）----
    private volatile boolean ioPressure = false;

    // Mili start - fix: 策略层 oLinearEnabled 的真实接线开关。
    // false 时派发不再受 IO 压力延期（反馈环停用），避免「快照变了但执行器没变」。
    private volatile boolean adaptiveEnabled = true;
    // Mili end
    private volatile GlobalFlushPolicy globalPolicy = GlobalFlushPolicy.DEFAULTS;

    // ---- 窗口统计（bytesPerSecond）----
    private final AtomicLong lastWindowNanos = new AtomicLong(System.nanoTime());
    private final AtomicLong lastWindowBytes = new AtomicLong(0);
    private final AtomicLong lastWindowSyncs = new AtomicLong(0);

    public OLinearFlusherBridge(@Nullable OptimizedLinearRegionFileFlusher flusher) {
        this.flusher = flusher;
    }

    /** 晚绑定 flusher（RegionFormatConfig 装配期回调；幂等） */
    public void attachFlusher(@Nullable OptimizedLinearRegionFileFlusher f) {
        if (f != null) {
            this.flusher = f;
        }
    }

    @Nullable
    public OptimizedLinearRegionFileFlusher flusher() {
        return flusher;
    }

    // ================= FlusherObserver 实现（flusher checker/IO worker 回调） =================

    /** 每个 checker 周期调用一次（flusher 单线程，天然串行） */
    @Override
    public void onCycleFinished(long cycleNanos) {
        cycleCount.increment();
        // 周期边界：无状态维护（计数保持累计；窗口统计在 sample() 计算）
    }

    /**
     * sync 派发前回调：IO_PRESSURE 下 LOW/DEFERRED（经全局策略映射后）暂缓派发。
     * 返回 false 时 flusher 会 clearBeingSynced()，下周期可重估 —— 数据不丢失。
     *
     * <p><b>优先级来源</b>：优先取该文件被显式指定的优先级（{@link #setPriority}）；
     * 未指定时按<b>脏龄</b>动态推导 —— 距上次 sync 越久越该优先落盘，
     * 刚写过的文件可以安全延后。这是 OLinear 优先级最本质的输入，
     * 让 IO_PRESSURE 下的延期决策<b>真正有区分度</b>
     * （此前所有文件都是 NORMAL，映射后仍不低于 LOW，延期机制形同虚设）。
     */
    @Override
    public boolean onDispatch(OptimizedLinearRegionFile file) {
        if (!adaptiveEnabled || !ioPressure) {
            return true;
        }
        final Long key = fileKeys.get(file);
        if (key == null) {
            return true; // 未注册文件：fail-open，不干预
        }
        final FlushPriority p = effectivePriority(file, key);
        if (globalPolicy.shouldDefer(p, true)) {
            pending.add(key);
            deferredSyncs.increment();
            return false;
        }
        return true;
    }

    /**
     * 计算文件的有效 flush 优先级。
     *
     * <p>显式优先级（{@link #setPriority}）优先；否则按脏龄推导：
     * <ul>
     *   <li>距上次 sync ≥ 60s → HIGH（数据陈旧，优先落盘）；</li>
     *   <li>≥ 15s → NORMAL；</li>
     *   <li>&lt; 15s → LOW（刚写过，IO 紧张时可延后）。</li>
     * </ul>
     */
    private FlushPriority effectivePriority(final OptimizedLinearRegionFile file, final long key) {
        // 1) 文件级显式优先级（registerFile / setPriority 传播）
        final FlushPriority explicit = this.priorities.get(key);
        // 2) 区域级优先级（策略层按 regionId 下发）—— 仅当文件级为「未指定 NORMAL」时生效
        FlushPriority candidate = (explicit != null && explicit != FlushPriority.NORMAL)
                ? explicit : null;
        if (candidate == null) {
            final Long regionId = this.fileRegions.get(file);
            if (regionId != null) {
                final FlushPriority rp = this.regionPriorities.get(regionId);
                if (rp != null && rp != FlushPriority.NORMAL) {
                    candidate = rp;
                }
            }
        }
        try {
            // Mili start - perf/testability: 判定抽为纯函数（行为不变），便于边界单测
            return derivePriorityByAge(file.getLastSynced(), file.getLastWritten(),
                    System.nanoTime(), candidate);
            // Mili end
        } catch (Throwable t) {
            return candidate != null ? candidate : FlushPriority.NORMAL;
        }
    }

    /** 脏龄阈值：≥60s 视为陈旧（HIGH），≥15s 视为 NORMAL，更近则为 LOW。 */
    static final long AGE_HIGH_MS = 60_000L;
    static final long AGE_NORMAL_MS = 15_000L;

    /**
     * 按脏龄推导 flush 优先级（Mili start - perf/testability）。
     *
     * <p>显式优先级（非 NORMAL）优先；否则：</p>
     * <ul>
     *   <li>无脏数据（{@code lastWritten <= lastSynced}）→ HIGH（无需延期）；</li>
     *   <li>距上次同步 ≥ 60s → HIGH；</li>
     *   <li>≥ 15s → NORMAL；</li>
     *   <li>更近 → LOW（刚写过，IO 紧张时可延后）。</li>
     * </ul>
     *
     * <p>抽为纯函数后运行期行为完全不变。</p>
     */
    static FlushPriority derivePriorityByAge(final long lastSynced,
                                             final long lastWritten,
                                             final long nowNanos,
                                             final FlushPriority explicit) {
        if (explicit != null && explicit != FlushPriority.NORMAL) {
            return explicit;
        }
        if (lastWritten <= lastSynced) {
            return FlushPriority.HIGH;
        }
        final long ageMillis = (nowNanos - lastSynced) / 1_000_000L;
        if (ageMillis >= AGE_HIGH_MS) {
            return FlushPriority.HIGH;
        }
        if (ageMillis >= AGE_NORMAL_MS) {
            return FlushPriority.NORMAL;
        }
        return FlushPriority.LOW;
    }

    /** sync 完成回调（成功/失败都调用；IO worker 线程） */
    @Override
    public void onSyncCompleted(OptimizedLinearRegionFile file, long nanos, long bytes, boolean success) {
        totalSyncs.increment();
        totalSyncNanos.add(nanos);
        if (bytes > 0) {
            totalBytesWritten.add(bytes);
        }
        activeSyncs.decrement();
        latencyHistogram.record(nanos);
        final Long key = fileKeys.get(file);
        if (key != null) {
            pending.remove(key);
        }
        if (!success) {
            LOGGER.warn("[OLinearFlusherBridge] sync failed for {}", file);
        }
    }

    /** 入队记账（flusher 成功把 sync 提交进 Executor 后调用；计入 queuedSyncs） */
    @Override
    public void onSyncQueued() {
        queuedSyncs.increment();
    }

    /** 派发记账入口（flusher 侧在 onDispatch=true 后调用本桥以跟踪 activeSyncs） */
    @Override
    public void onSyncDispatched() {
        // 任务已开跑：从「等待队列」转入「执行中」
        queuedSyncs.decrement();
        activeSyncs.increment();
    }

    // ================= IOStateProbe（MetricsController 每控制周期采样） =================

    /** 无锁拍快照（仅加法器与原子读；窗口统计在采样点结算） */
    @Override
    public IOState sample() {
        final long now = System.nanoTime();
        // Mili start - fix: 队列深度 = Executor 等待队列（queuedSyncs）+ 执行中（activeSyncs）+ IO 压力延后（pending）
        final long queueDepth = queuedSyncs.sum() + activeSyncs.sum() + pending.size();
        // Mili end
        final long p99 = latencyHistogram.p99();
        final IoSaturationLevel level = computeLevel(queueDepth, p99);

        // bytesPerSecond / syncedRegions 窗口（相对上次采样）
        final long windowNanos = Math.max(1, now - lastWindowNanos.get());
        final long bytes = totalBytesWritten.sum();
        final long syncs = totalSyncs.sum();
        final long bytesPerSecond = (long) ((bytes - lastWindowBytes.get()) * 1_000_000_000.0 / windowNanos);
        final long syncedRegions = syncs - lastWindowSyncs.get();
        lastWindowNanos.set(now);
        lastWindowBytes.set(bytes);
        lastWindowSyncs.set(syncs);

        final long avg = totalSyncs.sum() > 0 ? totalSyncNanos.sum() / totalSyncs.sum() : 0;
        final int poolSize = flusher != null ? flusher.ioPoolSize() : 0;
        return new IOState(
                queueDepth,
                (int) activeSyncs.sum(),
                poolSize,
                avg,
                p99,
                Math.max(0, bytesPerSecond),
                pending.size(),
                level.atLeast(IoSaturationLevel.SATURATED),
                level,
                syncedRegions,
                now
        );
    }

    /** 确定性分级映射（§4.2 公式） */
    public static IoSaturationLevel computeLevel(long queueDepth, long p99Nanos) {
        if (queueDepth >= 5000 || p99Nanos >= 200_000_000L) {
            return IoSaturationLevel.CRITICAL;
        }
        if (queueDepth >= 2000 || p99Nanos >= 80_000_000L) {
            return IoSaturationLevel.SATURATED;
        }
        if (queueDepth >= 500 || p99Nanos >= 20_000_000L) {
            return IoSaturationLevel.BUSY;
        }
        return IoSaturationLevel.NORMAL;
    }

    // ================= 控制器接口（仅 IOController/PolicyController 调用） =================

    /**
     * 设置某 region 的 flush 优先级。
     *
     * <p><b>键空间说明</b>：region 文件覆盖 32×32 区块，与 Folia region id
     * <b>不在同一坐标系</b>。因此这里的键有两种语义：
     * <ul>
     *   <li><b>文件稳定键</b>（{@link #onFileAdded} 建立的）—— 由
     *       {@link #registerFile} 或文件自身路径派生，是 OLinear 内部的天然粒度；</li>
     *   <li><b>Folia region id</b> —— 策略层（{@code PolicyController}）下发的键。</li>
     * </ul>
     * 两者写入同一张表；{@link #effectivePriority} 优先取<b>显式</b>设置的非 NORMAL 值，
     * 因此策略层与文件粒度可以共存而不互相覆盖。
     *
     * @param regionId 区域键（文件稳定键或 Folia region id）
     * @param p        优先级
     */
    public void setPriority(long regionId, FlushPriority p) {
        if (p == null) {
            return;
        }
        // Mili start - fix: regionId 与文件稳定键分离 —— 区域级优先级单独存，
        // 并立即传播到该区域当前所有受管文件（否则策略层下发的优先级永远命中不到派发路径）。
        regionPriorities.put(regionId, p);
        final Set<OptimizedLinearRegionFile> files = regionFiles.get(regionId);
        if (files != null) {
            for (final OptimizedLinearRegionFile file : files) {
                final Long key = fileKeys.get(file);
                if (key != null) {
                    priorities.put(key, p);
                }
            }
        }
        // Mili end
    }

    public FlushPriority priorityOf(long regionId) {
        // 区域级优先；兼容旧调用方直接以文件稳定键查询的场景
        final FlushPriority rp = regionPriorities.get(regionId);
        if (rp != null) {
            return rp;
        }
        return priorities.getOrDefault(regionId, FlushPriority.NORMAL);
    }

    /** 是否应延期该 region 的 flush（IO_PRESSURE 且（映射后）优先级 ≤ LOW 时 true） */
    public boolean shouldDefer(long regionId) {
        if (!adaptiveEnabled || !ioPressure) {
            return false;
        }
        return globalPolicy.shouldDefer(priorityOf(regionId), true);
    }

    /** 压力标记（由 IOController.setIoPressureMode 经受控通道写入） */
    public void setIoPressure(boolean pressure) {
        this.ioPressure = pressure;
    }

    /** OLinear 自适应反馈开关（策略层 oLinearEnabled 下发生效） */
    public void setAdaptiveEnabled(boolean enabled) {
        this.adaptiveEnabled = enabled;
    }

    public boolean isAdaptiveEnabled() {
        return adaptiveEnabled;
    }

    public boolean isIoPressure() {
        return ioPressure;
    }

    /** 全局 flush 策略（IO_PRESSURE 状态动作写入） */
    public void setGlobalPolicy(GlobalFlushPolicy policy) {
        if (policy != null) {
            this.globalPolicy = policy;
        }
    }

    public GlobalFlushPolicy globalPolicy() {
        return globalPolicy;
    }

    /** 注册一个受管 region 文件（初始优先级按合成公式由 IOController 计算后调用本方法设置） */
    public void registerFile(OptimizedLinearRegionFile file, long regionId, FlushPriority initialPriority) {
        if (file == null) {
            return;
        }
        // Mili start - fix: file→regionId 与 file→stableFileKey 分离建立，互不覆盖
        final long key = stableFileKey(file);
        fileRegions.put(file, regionId);
        fileKeys.put(file, key);
        regionFiles.computeIfAbsent(regionId, k -> ConcurrentHashMap.newKeySet()).add(file);
        FlushPriority effective = initialPriority != null ? initialPriority : FlushPriority.NORMAL;
        final FlushPriority rp = regionPriorities.get(regionId);
        if (rp != null && rp != FlushPriority.NORMAL) {
            effective = rp;
        }
        priorities.put(key, effective);
        // Mili end
        final OptimizedLinearRegionFileFlusher f = flusher;
        if (f != null) {
            f.addFile(file);
        }
    }

    public void unregisterFile(OptimizedLinearRegionFile file) {
        if (file == null) {
            return;
        }
        onFileRemoved(file);
        final OptimizedLinearRegionFileFlusher f = flusher;
        if (f != null) {
            f.removeFile(file);
        }
    }

    /** 进入关闭：清空延期，全部标记紧急（由 IOController.drainForShutdown 驱动；幂等） */
    public void markAllCritical() {
        pending.clear();
        // Mili start - fix: 两张优先级表都要提升，不能只遍历文件级
        for (Long key : priorities.keySet()) {
            priorities.put(key, FlushPriority.CRITICAL);
        }
        for (Long regionId : regionPriorities.keySet()) {
            regionPriorities.put(regionId, FlushPriority.CRITICAL);
        }
        // Mili end
        this.ioPressure = false; // 关闭期间不再延期
    }

    /** 待处理 region 数（shutdown 排水观测） */
    public int pendingCount() {
        return pending.size();
    }

    public long activeSyncCount() {
        return activeSyncs.sum();
    }

    public long deferredCount() {
        return deferredSyncs.sum();
    }

    /** 动态 worker 数（Phase 4；委托 flusher.resize，默认 fixed 池 no-op 语义） */
    public void setWorkerCount(int n) {
        final OptimizedLinearRegionFileFlusher f = flusher;
        if (f != null) {
            f.resize(n);
        }
    }
}
