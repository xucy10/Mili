package fun.bm.mili.nexus.chunk;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 单个玩家的区块三态追踪器。
 *
 * <p>三态严格区分：
 * <ul>
 *   <li>{@link Phase#REQUESTED}：服务端已提交保守预取请求（可能仍在排队）；</li>
 *   <li>{@link Phase#GENERATED}：Moonrise 异步加载回调返回了该区块
 *       （服务端权威状态已就绪，但尚未证明玩家收到）；</li>
 *   <li>{@link Phase#ACKED}：客户端回执证明玩家已收到该区块包。</li>
 * </ul>
 *
 * <p>任何情况下都不把 {@code REQUESTED} 当成“玩家可见”，也不绕过原版区块生命周期。
 * 全部方法 {@code synchronized}；容量按 LRU 限制，避免长期挂机内存膨胀。
 */
public final class ChunkStateTracker {

    /** 区块状态阶段。 */
    public enum Phase {
        REQUESTED,
        GENERATED,
        ACKED
    }

    /** 不可变快照。 */
    public record Snapshot(int tracked, int generated, int acked) {

        /** 曾被请求的区块总数（每个条目对应一次预取请求）。 */
        public int requested() {
            return this.tracked;
        }

        /** 尚未被玩家回执接收的数量。 */
        public int pending() {
            return this.tracked - this.acked;
        }

        /** 命中率 = acked / tracked（空时返回 0）。 */
        public double hitRate() {
            return this.tracked == 0 ? 0.0D : Math.min(1.0D, (double) this.acked / this.tracked);
        }
    }

    private static final int DEFAULT_CAPACITY = 512;
    private static final long DEFAULT_MAX_AGE_MS = 600_000L;

    private final LinkedHashMap<Long, Entry> chunks;
    private final long maxAgeMillis;
    /** 最近一次 ACK 迁移的 GENERATED→ACKED 时延缓存，供诊断统计读取。 */
    private long lastAckDelayMillis = -1L;

    public ChunkStateTracker() {
        this(DEFAULT_CAPACITY, DEFAULT_MAX_AGE_MS);
    }

    public ChunkStateTracker(final int capacity, final long maxAgeMillis) {
        this.maxAgeMillis = maxAgeMillis;
        this.chunks = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(final Map.Entry<Long, ChunkStateTracker.Entry> eldest) {
                return this.size() > capacity;
            }
        };
    }

    /** 标记预取请求已提交；已存在则返回 false（去重）。 */
    public synchronized boolean markRequested(final long chunkKey) {
        final Entry entry = this.chunks.get(chunkKey);
        if (entry != null) {
            return false;
        }
        this.chunks.put(chunkKey, new Entry(Phase.REQUESTED, System.currentTimeMillis()));
        return true;
    }

    /** 标记区块已由异步加载回调确认生成（服务端权威状态就绪）。 */
    public synchronized boolean markGenerated(final long chunkKey) {
        final Entry entry = this.chunks.get(chunkKey);
        if (entry == null || entry.phase == Phase.ACKED) {
            return false;
        }
        final long now = System.currentTimeMillis();
        entry.phase = Phase.GENERATED;
        entry.timestamp = now;
        entry.generatedAtMillis = now;
        return true;
    }

    /** 标记玩家已接收该区块（客户端回执）。 */
    public synchronized boolean markAcked(final long chunkKey) {
        final Entry entry = this.chunks.get(chunkKey);
        if (entry == null || entry.phase == Phase.ACKED) {
            this.lastAckDelayMillis = -1L;
            return false;
        }
        final long now = System.currentTimeMillis();
        // GENERATED→ACKED 的时延是预取价值的直接证据；无生成时间戳时记 0。
        this.lastAckDelayMillis = entry.generatedAtMillis > 0L
                ? Math.max(0L, now - entry.generatedAtMillis) : 0L;
        entry.phase = Phase.ACKED;
        entry.timestamp = now;
        return true;
    }

    /** 最近一次成功 ACK 迁移相对 GENERATED 的时延毫秒；未迁移或无记录时为 -1。 */
    public synchronized long lastAckDelayMillis() {
        return this.lastAckDelayMillis;
    }

    /** 清理过期条目（超过 {@code maxAgeMillis} 未推进状态）。 */
    public synchronized int pruneStale() {
        final long now = System.currentTimeMillis();
        int removed = 0;
        final var iterator = this.chunks.entrySet().iterator();
        while (iterator.hasNext()) {
            final Entry entry = iterator.next().getValue();
            if (now - entry.timestamp >= this.maxAgeMillis && entry.phase != Phase.ACKED) {
                iterator.remove();
                removed++;
            }
        }
        return removed;
    }

    public synchronized Snapshot snapshot() {
        int generated = 0;
        int acked = 0;
        for (final Entry entry : this.chunks.values()) {
            switch (entry.phase) {
                case REQUESTED -> {
                }
                case GENERATED -> generated++;
                case ACKED -> acked++;
            }
        }
        // 三态互斥：每条记录只处于 REQUESTED/GENERATED/ACKED 之一
        return new Snapshot(this.chunks.size(), generated, acked);
    }

    public synchronized void clear() {
        this.chunks.clear();
    }

    private static final class Entry {
        private Phase phase;
        private long timestamp;
        private long generatedAtMillis;

        private Entry(final Phase phase, final long timestamp) {
            this.phase = phase;
            this.timestamp = timestamp;
            this.generatedAtMillis = 0L;
        }
    }
}
