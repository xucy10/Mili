package fun.bm.mili.nexus.compute;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * 带 TTL 的 LRU 缓存 —— 用于共享计算结果。
 *
 * <p>访问顺序由 {@link LinkedHashMap} 的 accessOrder 维护；过期项在
 * {@link #get}、{@link #put} 与 {@link #purgeExpired()} 时惰性清除，
 * 不引入后台线程。全部方法 {@code synchronized}，可在多个区域/网络线程间共享。
 *
 * @param <K> 键类型
 * @param <V> 值类型
 */
public final class TtlLruCache<K, V> {

    /** 不可变统计快照。 */
    public record Stats(long hits, long misses, long puts, long evictions,
                        long expirations, long purges, int size) {
    }

    private final LinkedHashMap<K, Entry<V>> map;
    private final int capacity;
    private final long ttlMillis;
    private final LongAdder hits = new LongAdder();
    private final LongAdder misses = new LongAdder();
    private final LongAdder puts = new LongAdder();
    private final LongAdder evictions = new LongAdder();
    private final LongAdder expirations = new LongAdder();
    private final LongAdder purges = new LongAdder();

    public TtlLruCache(final int capacity, final long ttlMillis) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive");
        }
        if (ttlMillis <= 0L) {
            throw new IllegalArgumentException("ttlMillis must be positive");
        }
        this.capacity = capacity;
        this.ttlMillis = ttlMillis;
        this.map = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(final Map.Entry<K, TtlLruCache.Entry<V>> eldest) {
                if (this.size() > capacity) {
                    evictions.increment();
                    return true;
                }
                return false;
            }
        };
    }

    /** 读取并刷新访问顺序；过期返回 {@code null} 并计数。 */
    public synchronized V get(final K key) {
        final Entry<V> entry = this.map.get(key);
        if (entry == null) {
            this.misses.increment();
            return null;
        }
        if (isExpired(entry)) {
            this.map.remove(key);
            this.expirations.increment();
            this.misses.increment();
            return null;
        }
        this.hits.increment();
        return entry.value;
    }

    /** 写入并刷新访问顺序。 */
    public synchronized void put(final K key, final V value) {
        if (key == null || value == null) {
            throw new IllegalArgumentException("key and value must be non-null");
        }
        this.map.put(key, new Entry<>(value, System.currentTimeMillis() + this.ttlMillis));
        this.puts.increment();
    }

    /** 显式移除。 */
    public synchronized V remove(final K key) {
        final Entry<V> removed = this.map.remove(key);
        return removed == null ? null : removed.value;
    }

    /** 主动清除全部过期项（诊断命令或周期任务调用）。 */
    public synchronized int purgeExpired() {
        final long now = System.currentTimeMillis();
        int removed = 0;
        final var iterator = this.map.entrySet().iterator();
        while (iterator.hasNext()) {
            final Entry<V> entry = iterator.next().getValue();
            if (now >= entry.expireAt) {
                iterator.remove();
                this.expirations.increment();
                removed++;
            }
        }
        if (removed > 0) {
            this.purges.increment();
        }
        return removed;
    }

    public synchronized int size() {
        return this.map.size();
    }

    public synchronized void clear() {
        this.map.clear();
    }

    public synchronized Stats stats() {
        return new Stats(this.hits.sum(), this.misses.sum(), this.puts.sum(),
                this.evictions.sum(), this.expirations.sum(), this.purges.sum(), this.map.size());
    }

    private boolean isExpired(final Entry<V> entry) {
        return System.currentTimeMillis() >= entry.expireAt;
    }

    private static final class Entry<V> {
        private final V value;
        private final long expireAt;

        private Entry(final V value, final long expireAt) {
            this.value = value;
            this.expireAt = expireAt;
        }
    }
}
