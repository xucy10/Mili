package fun.bm.mili.nexus.compute;

/**
 * 计算任务执行器抽象 —— 让引擎不直接依赖任何具体线程设施，便于测试替换。
 *
 * <p>生产实现 {@code HubComputeRunner} 走 LMili 协调器的 {@code HubTaskScheduler}
 * （虚拟线程），符合“调度必须走 LMili 自有设施”的约束；测试用
 * {@code DirectComputeRunner} 同步执行。
 */
public interface ComputeRunner {

    /** 提交一个计算任务体（可能异步执行）。 */
    void execute(Runnable task);

    /** 在 {@code delayMillis} 后运行看门狗（用于超时取消）。 */
    void scheduleWatchdog(Runnable watchdog, long delayMillis);
}
