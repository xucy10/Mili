package fun.bm.mili.executor;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Mili start - unified background executors.
 *
 * <p>Every thread the optimisation stack creates used to be a bare {@code new Thread} or a
 * hand-rolled {@code Executors.newXxx} buried inside a subsystem, which made three things
 * impossible: a single shutdown story, a recognisable thread name in crash reports and
 * watchdog output, and any central accounting of what is still running. This class is the
 * one place that creates Mili's own threads.</p>
 *
 * <p>Rules for callers (see docs/ARCHITECTURE_REFACTOR_PLAN.md):</p>
 * <ul>
 *   <li>{@link #io()} is for work that never touches world state (compression, encoding,
 *       statistics, network). Never look up chunks, entities or players from it.</li>
 *   <li>{@link #compute()} is for CPU-bound batch work; world-touching follow-up must be
 *       dispatched back through Folia's region scheduler.</li>
 *   <li>{@link #scheduled()} drives periodic maintenance; keep tasks short and budget-aware
 *       so a slow task cannot pile up.</li>
 * </ul>
 *
 * <p>Threads are named {@code Mili-IO-*}, {@code Mili-Compute-*}, {@code Mili-Sched-*} so
 * thread dumps point at the subsystem without a hex hunt.</p>
 */
public final class MiliExecutor {

    private static final Logger LOGGER = Logger.getLogger("Mili");

    private static final ExecutorService IO = Executors.newFixedThreadPool(2, named("Mili-IO"));
    private static final ExecutorService COMPUTE = Executors.newFixedThreadPool(
            Math.max(1, Runtime.getRuntime().availableProcessors() - 1), named("Mili-Compute"));
    private static final ScheduledExecutorService SCHEDULED =
            Executors.newScheduledThreadPool(2, named("Mili-Sched"));

    /**
     * Long-lived driver loops (adaptive-TPS sampler, cross-region dispatcher, scheduler driver).
     * Each gets its own single thread so a blocking loop can never consume the shared pools.
     */
    private static final Map<String, ExecutorService> DEDICATED = new ConcurrentHashMap<>();

    private MiliExecutor() {}

    /** Named single-thread executor for a long-running driver loop. Cached per name. */
    public static ExecutorService dedicated(String name) {
        return DEDICATED.computeIfAbsent(name, key -> Executors.newSingleThreadExecutor(named("Mili-" + key)));
    }

    /** Fire-and-forget IO / no-world-state work. */
    public static ExecutorService io() {
        return IO;
    }

    /** CPU-bound batch work that stays off world state. */
    public static ExecutorService compute() {
        return COMPUTE;
    }

    /** Periodic maintenance with a fixed cadence. */
    public static ScheduledExecutorService scheduled() {
        return SCHEDULED;
    }

    /**
     * Best-effort draining shutdown, invoked from {@code MiliOptimizations.shutdown()}.
     * Tasks get a short grace period; whatever is still running is cancelled so a stuck
     * subsystem cannot keep the JVM alive after the server stops.
     */
    public static void shutdownAll() {
        shutdown(IO, "IO");
        shutdown(COMPUTE, "Compute");
        shutdown(SCHEDULED, "Sched");
        DEDICATED.forEach((name, pool) -> shutdown(pool, "Dedicated-" + name));
        DEDICATED.clear();
    }

    private static void shutdown(ExecutorService pool, String name) {
        pool.shutdown();
        try {
            if (!pool.awaitTermination(5, TimeUnit.SECONDS)) {
                pool.shutdownNow();
                if (!pool.awaitTermination(5, TimeUnit.SECONDS)) {
                    LOGGER.warning("[Mili] Executor " + name + " did not terminate in time");
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pool.shutdownNow();
        }
    }

    private static ThreadFactory named(String prefix) {
        AtomicInteger counter = new AtomicInteger();
        return task -> {
            Thread thread = new Thread(task, prefix + "-" + counter.incrementAndGet());
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((t, error) ->
                    LOGGER.log(Level.WARNING, "[Mili] Uncaught failure on " + t.getName(), error));
            return thread;
        };
    }
}
