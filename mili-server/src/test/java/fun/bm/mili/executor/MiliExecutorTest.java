package fun.bm.mili.executor;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Mili start - regression tests for the unified executors (Batch 1 refactor).
 * <p>Guards the two properties the refactor promised: threads carry recognisable
 * {@code Mili-*} names, and {@link MiliExecutor#shutdownAll()} really stops accepting work.</p>
 */
class MiliExecutorTest {

    @Test
    void poolsAreAvailableAndNamed() throws Exception {
        ExecutorService io = MiliExecutor.io();
        assertNotNull(io);
        AtomicReference<String> threadName = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        io.execute(() -> {
            threadName.set(Thread.currentThread().getName());
            latch.countDown();
        });
        assertTrue(latch.await(5, TimeUnit.SECONDS), "task on io pool did not run");
        assertTrue(threadName.get() != null && threadName.get().startsWith("Mili-IO-"),
                "unexpected thread name: " + threadName.get());

        assertNotNull(MiliExecutor.compute());
        assertNotNull(MiliExecutor.scheduled());
        assertNotNull(MiliExecutor.dedicated("test"));
    }

    @Test
    void shutdownAllStopsAcceptingWork() {
        MiliExecutor.shutdownAll();
        assertThrows(RejectedExecutionException.class,
                () -> MiliExecutor.io().execute(() -> { }));
    }
}
