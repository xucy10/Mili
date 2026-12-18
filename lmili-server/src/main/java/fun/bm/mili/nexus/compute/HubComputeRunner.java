package fun.bm.mili.nexus.compute;

import fun.bm.mili.lmili.api.LMili;
import fun.bm.mili.lmili.coordinator.HubTaskScheduler;
import fun.bm.mili.lmili.thread.scheduler.security.SchedulerGuard;
import fun.bm.mili.lmili.thread.scheduler.security.SchedulerGuard.Admission;
import fun.bm.mili.lmili.thread.scheduler.security.SchedulerGuard.Reservation;
import fun.bm.mili.lmili.thread.scheduler.security.SchedulerGuard.Source;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * 生产用执行器 —— 把计算任务与超时看门狗交给 LMili 协调器的
 * {@link HubTaskScheduler}（独立虚拟线程），不触碰 Bukkit 调度器、不自建线程池。
 *
 * <p>Mili start - fix: 提交前经 {@link SchedulerGuard} 以 {@code lmili.system}/{@link Source#INTERNAL}
 * 取名额并在任务结束时释放。此前 Nexus 计算完全不过守卫（不计数、无上限），是
 * 「其他组件污染统一任务管理器」的一条隐蔽通道；现在至少纳入全局在途名额与诊断计数。</p>
 */
public final class HubComputeRunner implements ComputeRunner {

    private final HubTaskScheduler tasks;

    public HubComputeRunner(final HubTaskScheduler tasks) {
        this.tasks = tasks;
    }

    @Override
    public void execute(final Runnable task) {
        final Reservation reservation = admit("nexus-compute");
        this.tasks.schedule("nexus-compute", 0L, TimeUnit.MILLISECONDS, () -> {
            try {
                task.run();
            } finally {
                release(reservation);
            }
        });
    }

    @Override
    public void scheduleWatchdog(final Runnable watchdog, final long delayMillis) {
        final Reservation reservation = admit("nexus-compute-timeout");
        this.tasks.schedule("nexus-compute-timeout", Math.max(0L, delayMillis), TimeUnit.MILLISECONDS,
                () -> {
                    try {
                        watchdog.run();
                    } finally {
                        release(reservation);
                    }
                });
    }

    private static Reservation admit(final String name) {
        final Admission admission = SchedulerGuard.getInstance()
                .admit(LMili.SYSTEM_OWNER_ID, Source.INTERNAL);
        if (!admission.allowed()) {
            throw new RejectedExecutionException(
                    "[Nexus] " + name + " denied by SchedulerGuard: " + admission.reason());
        }
        return admission.reservation();
    }

    private static void release(final Reservation reservation) {
        SchedulerGuard.getInstance().release(reservation);
    }
}
