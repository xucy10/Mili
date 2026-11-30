package fun.bm.mili.nexus.compute;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * 测试用执行器 —— 计算任务内联执行，看门狗用独立虚拟线程调度器延迟触发。
 */
public final class DirectComputeRunner implements ComputeRunner, AutoCloseable {

    private final ScheduledExecutorService watchdogs;

    public DirectComputeRunner() {
        final ThreadFactory factory = Thread.ofVirtual().name("nexus-test-watchdog-", 0).factory();
        this.watchdogs = Executors.newScheduledThreadPool(1, factory);
    }

    @Override
    public void execute(final Runnable task) {
        task.run();
    }

    @Override
    public void scheduleWatchdog(final Runnable watchdog, final long delayMillis) {
        this.watchdogs.schedule(watchdog, Math.max(0L, delayMillis), TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() {
        this.watchdogs.shutdownNow();
    }
}
