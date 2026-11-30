package fun.bm.mili.api;

import org.jetbrains.annotations.NotNull;

/**
 * 可调度的单次任务句柄 —— 让 {@link Mili#scheduler()} 的最短调用路径也"可控"。
 *
 * <p><strong>为什么需要它</strong>：{@link Scheduler} 的基础方法
 * （{@code runAsync}/{@code runDelayed}）返回 {@code void}，插件既无法在插件禁用前
 * 撤销已排期的任务，也无法知道任务到底是跑完了还是被丢弃了。底层的
 * {@code MiliScheduler.submit/scheduleDelayed} 本身就返回带状态的
 * {@code TaskHandle}，本接口只是把这份能力以稳定、最小的形式开放出来：
 * 不引入第二套调度器，也不改变既有方法的语义。</p>
 *
 * <p><strong>用法</strong>：
 * <pre>{@code
 * CancellableTask handle = Mili.scheduler().runDelayedCancellable(() -> doWork(), 5, TimeUnit.SECONDS);
 * // ...
 * if (handle.cancel()) {
 *     // 任务不会再执行
 * }
 * }</pre>
 *
 * <p><strong>语义约定</strong>：
 * <ul>
 *   <li>{@link #cancel()} 返回 {@code true} 表示任务确实被撤销（尚未开始执行）；
 *       返回 {@code false} 表示任务已在执行或已完成，取消没有生效。</li>
 *   <li>提交被拒绝（插件未注册/已禁用/配额耗尽）时不会抛异常，而是返回一个
 *       {@linkplain #isCancelled() 已取消}的句柄——与 {@code runAsync/runDelayed}
 *       吞掉安全异常、只记日志的行为保持一致。</li>
 *   <li>{@link #isDone()} 对失败与取消都返回 {@code true}（终态即完成）。</li>
 * </ul>
 *
 * @since 2.0.0
 */
public interface CancellableTask {

    /**
     * 不可取消、且永远不会进入终态的句柄 —— 用于 {@code Scheduler} 的默认实现，
     * 使旧实现无需改动即可满足新接口。
     */
    @NotNull
    CancellableTask NONE = new CancellableTask() {
        @Override
        public boolean cancel() {
            return false;
        }

        @Override
        public boolean isCancelled() {
            return false;
        }

        @Override
        public boolean isDone() {
            return false;
        }
    };

    /**
     * 尝试取消该任务。
     *
     * @return {@code true} 表示任务不会再执行；{@code false} 表示任务已在执行或已终结
     */
    boolean cancel();

    /**
     * @return 任务是否已被取消（含"提交被拒绝"造成的取消）
     */
    boolean isCancelled();

    /**
     * @return 任务是否已进入终态（成功、失败或取消）
     */
    boolean isDone();
}
