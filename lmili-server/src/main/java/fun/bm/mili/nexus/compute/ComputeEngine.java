package fun.bm.mili.nexus.compute;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

/**
 * 共享计算引擎 —— 白名单任务执行 + 缓存 + 单飞 + 超时取消 + 背压。
 *
 * <h3>关键语义</h3>
 * <ul>
 *   <li><b>缓存键</b>：taskId + implVersion + 输入 SHA-256 + worldVersion + 可见域；</li>
 *   <li><b>单飞</b>：同键并发请求合并到同一个 {@link CompletableFuture}，只执行一次；</li>
 *   <li><b>背压</b>：{@link Semaphore} 限制在途计算数，超出立即返回 BUSY（不排队阻塞网络线程）；</li>
 *   <li><b>超时</b>：看门狗到期把 future 置为 TIMEOUT 并释放许可；迟到的执行结果被丢弃且不入缓存；</li>
 *   <li><b>取消</b>：{@link #cancel(int)} 对尚未完成的请求生效（尽力而为）。</li>
 * </ul>
 */
public final class ComputeEngine {

    /** 引擎统计快照。 */
    public record Stats(long submits, long cacheHits, long singleFlightJoins, long busy,
                        long timeouts, long failures, long oks, long cancels,
                        int inFlight, int pendingRequests) {
    }

    private final ComputeTaskRegistry registry;
    private final TtlLruCache<CacheKey, byte[]> cache;
    private final Semaphore permits;
    private final long timeoutMillis;
    private final ComputeRunner runner;

    private final ConcurrentHashMap<CacheKey, CompletableFuture<byte[]>> inFlight = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, CompletableFuture<byte[]>> requests = new ConcurrentHashMap<>();
    private final AtomicLong requestIds = new AtomicLong();
    private final LongAdder submits = new LongAdder();
    private final LongAdder cacheHits = new LongAdder();
    private final LongAdder singleFlightJoins = new LongAdder();
    private final LongAdder busy = new LongAdder();
    private final LongAdder timeouts = new LongAdder();
    private final LongAdder failures = new LongAdder();
    private final LongAdder oks = new LongAdder();
    private final LongAdder cancels = new LongAdder();

    public ComputeEngine(final ComputeTaskRegistry registry,
                         final TtlLruCache<CacheKey, byte[]> cache,
                         final int maxInFlight,
                         final long timeoutMillis,
                         final ComputeRunner runner) {
        if (maxInFlight <= 0) {
            throw new IllegalArgumentException("maxInFlight must be positive");
        }
        if (timeoutMillis <= 0L) {
            throw new IllegalArgumentException("timeoutMillis must be positive");
        }
        this.registry = registry;
        this.cache = cache;
        this.permits = new Semaphore(maxInFlight);
        this.timeoutMillis = timeoutMillis;
        this.runner = runner;
    }

    /**
     * 提交一次计算请求。
     *
     * @param owner        请求者 UUID（用于 SELF 可见域隔离）
     * @param worldVersion 世界数据版本（缓存键分量）
     * @param submit       强类型请求
     * @param respond      结果回调（可能被多次调用？不会——每次请求恰好一次）
     * @return 请求 id，可用于 {@link #cancel(int)}
     */
    public int submit(final UUID owner, final long worldVersion,
                      final ComputeMessages.ComputeSubmit submit,
                      final Consumer<ComputeMessages.ComputeResult> respond) {
        this.submits.increment();
        if (submit == null || submit.taskId() == null || submit.taskId().isEmpty()) {
            respond.accept(ComputeMessages.ComputeResult.failure(
                    ComputeMessages.Status.INVALID_REQUEST, "taskId required"));
            return -1;
        }
        final ComputeTask task = this.registry.find(submit.taskId()).orElse(null);
        if (task == null) {
            respond.accept(ComputeMessages.ComputeResult.failure(
                    ComputeMessages.Status.UNKNOWN_TASK, "unknown task: " + submit.taskId()));
            return -1;
        }
        final byte[] input = submit.input() == null ? new byte[0] : submit.input();
        if (input.length > task.maxInputBytes()) {
            respond.accept(ComputeMessages.ComputeResult.failure(
                    ComputeMessages.Status.INVALID_REQUEST,
                    "input too large: " + input.length + " > " + task.maxInputBytes()));
            return -1;
        }

        final boolean personal = submit.personal() || task.visibility() == ComputeTask.Visibility.SELF;
        final String domain = personal ? CacheKey.personalDomain(owner) : CacheKey.globalDomain();
        final CacheKey key = new CacheKey(task.id(), task.implVersion(),
                InputHasher.sha256Hex(input), Math.max(0L, worldVersion), domain);

        final byte[] cached = this.cache.get(key);
        if (cached != null) {
            this.cacheHits.increment();
            this.oks.increment();
            respond.accept(ComputeMessages.ComputeResult.ok(task.implVersion(), cached, true));
            return -1;
        }

        final CompletableFuture<byte[]> existing = this.inFlight.get(key);
        if (existing != null) {
            this.singleFlightJoins.increment();
            existing.whenComplete((result, error) -> respond.accept(toResult(task, result, error, false)));
            return -1;
        }

        final int requestId = (int) this.requestIds.incrementAndGet();
        final CompletableFuture<byte[]> future = new CompletableFuture<>();
        final CompletableFuture<byte[]> raced = this.inFlight.putIfAbsent(key, future);
        if (raced != null) {
            this.singleFlightJoins.increment();
            raced.whenComplete((result, error) -> respond.accept(toResult(task, result, error, false)));
            return -1;
        }
        if (!this.permits.tryAcquire()) {
            this.inFlight.remove(key, future);
            this.busy.increment();
            respond.accept(ComputeMessages.ComputeResult.failure(
                    ComputeMessages.Status.BUSY, "compute overloaded, retry later"));
            return -1;
        }
        this.requests.put(requestId, future);

        final AtomicBoolean finished = new AtomicBoolean(false);
        final AtomicBoolean released = new AtomicBoolean(false);
        final Runnable release = () -> {
            if (released.compareAndSet(false, true)) {
                this.permits.release();
            }
        };

        this.runner.scheduleWatchdog(() -> {
            if (finished.compareAndSet(false, true)) {
                future.completeExceptionally(new TimeoutException("compute timed out after " + this.timeoutMillis + "ms"));
            }
            release.run();
        }, this.timeoutMillis);

        final Runnable computeBody = () -> {
            try {
                final byte[] output = task.execute(input);
                // 取消/超时后 future 已 done：不再写缓存、不再回写结果，
                // 避免被取消的请求污染共享缓存。
                if (!future.isDone() && finished.compareAndSet(false, true)) {
                    this.cache.put(key, output);
                    future.complete(output);
                }
            } catch (final Throwable t) {
                if (finished.compareAndSet(false, true)) {
                    future.completeExceptionally(t);
                }
            } finally {
                release.run();
            }
        };
        this.runner.execute(computeBody);

        future.whenComplete((result, error) -> {
            this.requests.remove(requestId, future);
            this.inFlight.remove(key, future);
            // 取消计数只在 cancel(int) 成功路径累加一次，避免与 whenComplete 双计。
            respond.accept(toResult(task, result, error, false));
        });
        return requestId;
    }

    /**
     * 尽力取消一个请求。
     *
     * @return 是否命中尚未完成的请求
     */
    public boolean cancel(final int requestId) {
        final CompletableFuture<byte[]> future = this.requests.get(requestId);
        if (future == null || future.isDone()) {
            return false;
        }
        final boolean cancelled = future.cancel(false);
        if (cancelled) {
            this.cancels.increment();
        }
        return cancelled;
    }

    /** 主动清理过期缓存条目。 */
    public int purgeExpiredCache() {
        return this.cache.purgeExpired();
    }

    public Stats stats() {
        return new Stats(this.submits.sum(), this.cacheHits.sum(), this.singleFlightJoins.sum(),
                this.busy.sum(), this.timeouts.sum(), this.failures.sum(), this.oks.sum(),
                this.cancels.sum(), this.inFlight.size(), this.requests.size());
    }

    private ComputeMessages.ComputeResult toResult(final ComputeTask task,
                                                   final byte[] result,
                                                   final Throwable error,
                                                   final boolean cached) {
        if (error == null && result != null) {
            this.oks.increment();
            return ComputeMessages.ComputeResult.ok(task.implVersion(), result, cached);
        }
        if (error instanceof TimeoutException) {
            this.timeouts.increment();
            return ComputeMessages.ComputeResult.failure(ComputeMessages.Status.TIMEOUT, String.valueOf(error.getMessage()));
        }
        if (error instanceof java.util.concurrent.CancellationException) {
            return ComputeMessages.ComputeResult.failure(ComputeMessages.Status.CANCELLED, "cancelled");
        }
        this.failures.increment();
        return ComputeMessages.ComputeResult.failure(ComputeMessages.Status.ERROR,
                error == null ? "unknown" : String.valueOf(error.getMessage()));
    }
}
