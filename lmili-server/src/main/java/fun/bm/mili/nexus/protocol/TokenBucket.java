package fun.bm.mili.nexus.protocol;

/**
 * 令牌桶限流器 —— 用于入站字节/帧速率与出站背压。
 *
 * <p>容量按会话配置；允许突发到满桶，之后以固定速率恢复。
 * 线程安全：内部状态全部由 {@code synchronized} 保护。
 */
public final class TokenBucket {

    private final int capacity;
    private final double refillTokensPerNano;
    private double tokens;
    private long lastRefillNanos;

    /**
     * @param capacity        桶容量（突发上限）
     * @param refillPerSecond 每秒恢复的令牌数
     */
    public TokenBucket(final int capacity, final double refillPerSecond) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive");
        }
        if (refillPerSecond <= 0.0D) {
            throw new IllegalArgumentException("refillPerSecond must be positive");
        }
        this.capacity = capacity;
        this.refillTokensPerNano = refillPerSecond / 1_000_000_000.0D;
        this.tokens = capacity;
        this.lastRefillNanos = System.nanoTime();
    }

    /** 立即尝试获取 {@code requested} 个令牌。 */
    public synchronized boolean tryAcquire(final int requested) {
        if (requested <= 0) {
            return true;
        }
        refill();
        if (this.tokens >= requested) {
            this.tokens -= requested;
            return true;
        }
        return false;
    }

    /**
     * 在超时内阻塞等待令牌。
     *
     * @return 是否在超时前获得令牌
     * @throws InterruptedException 等待被中断
     */
    public synchronized boolean tryAcquire(final int requested, final long timeoutNanos) throws InterruptedException {
        if (requested <= 0) {
            return true;
        }
        if (requested > this.capacity) {
            return false;
        }
        final long deadline = System.nanoTime() + Math.max(0L, timeoutNanos);
        while (true) {
            refill();
            if (this.tokens >= requested) {
                this.tokens -= requested;
                return true;
            }
            final long now = System.nanoTime();
            if (now >= deadline) {
                return false;
            }
            final long waitNanos = Math.min(deadline - now, 1_000_000L);
            wait(waitNanos / 1_000_000L, (int) (waitNanos % 1_000_000L));
        }
    }

    /** 当前可用令牌数（含本次补充）。 */
    public synchronized double available() {
        refill();
        return this.tokens;
    }

    private void refill() {
        final long now = System.nanoTime();
        final long elapsed = now - this.lastRefillNanos;
        if (elapsed > 0L) {
            this.tokens = Math.min(this.capacity, this.tokens + elapsed * this.refillTokensPerNano);
            this.lastRefillNanos = now;
        }
    }
}
