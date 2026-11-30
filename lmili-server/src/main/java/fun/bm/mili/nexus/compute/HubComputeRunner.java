package fun.bm.mili.nexus.compute;

import fun.bm.mili.lmili.coordinator.HubTaskScheduler;

/**
 * 生产用执行器 —— 把计算任务与超时看门狗交给 LMili 协调器的
 * {@link HubTaskScheduler}（独立虚拟线程），不触碰 Bukkit 调度器、不自建线程池。
 */
public final class HubComputeRunner implements ComputeRunner {

    private final HubTaskScheduler tasks;

    public HubComputeRunner(final HubTaskScheduler tasks) {
        this.tasks = tasks;
    }

    @Override
    public void execute(final Runnable task) {
        this.tasks.schedule("nexus-compute", 0L, java.util.concurrent.TimeUnit.MILLISECONDS, task);
    }

    @Override
    public void scheduleWatchdog(final Runnable watchdog, final long delayMillis) {
        this.tasks.schedule("nexus-compute-timeout", Math.max(0L, delayMillis),
                java.util.concurrent.TimeUnit.MILLISECONDS, watchdog);
    }
}
