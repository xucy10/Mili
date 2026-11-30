package fun.bm.mili.api;

import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.TimeUnit;

/**
 * Mili scheduler - suspend-style API for plugin developers.
 *
 * <p>Compare with Folia dual-callback pattern:</p>
 *
 * <p>Old Folia: dual callbacks, easy to forget the retired branch.
 * Mili: suspend-style, virtual thread backed, looks sync but non-blocking.</p>
 *
 * <p>Get the instance via {@link Mili}.</p>
 */
public interface Scheduler {

    /**
     * Get the scheduler bound to a specific entity.
     *
     * <p>Returned scheduler will bind tasks to this entity, executing them
     * in the entity current region. If the entity has died or been removed,
     * subsequent run calls will throw EntityOrphanedException.</p>
     *
     * @param entity the entity to bind to
     * @return the entity scheduler
     * @throws IllegalArgumentException if entity is null
     */
    @NotNull EntityScheduler forEntity(@NotNull Entity entity);

    /**
     * Run a task at the given location.
     *
     * <p>If the location is loaded and the region is being ticked,
     * the task will execute in the current or next tick.
     * Tasks run on virtual threads and can use EntityTaskContext suspend features.</p>
     *
     * @param location the location where the task should run (must be loaded)
     * @param task the task to execute
     */
    void runAt(@NotNull Location location, @NotNull java.util.function.Consumer<EntityTaskContext> task);

    /**
     * Run a task asynchronously, unrelated to any entity.
     *
     * <p>Tasks run on virtual threads, suitable for IO-heavy or blocking operations
     * (database queries, HTTP requests, etc). These will not block the main tick thread
     * because virtual threads yield the carrier automatically on blocking.</p>
     *
     * @param task the task to run
     */
    void runAsync(@NotNull Runnable task);

    /**
     * Run a task asynchronously after the given delay, unrelated to any entity.
     *
     * <p>The task is handed to the authoritative LMili scheduler and becomes due
     * only after {@code delay} elapses — it does <b>not</b> occupy a worker or a
     * virtual thread while waiting. Delayed tasks are tracked per plugin and are
     * cancelled if the owning plugin is disabled before they run.</p>
     *
     * @param task  the task to run
     * @param delay the delay before the task becomes due
     * @param unit  the time unit of {@code delay}
     * @throws IllegalArgumentException if {@code delay} is negative
     */
    void runDelayed(@NotNull Runnable task, long delay, @NotNull TimeUnit unit);

    /**
     * 提交一个异步任务并返回可取消句柄。
     *
     * <p>语义与 {@link #runAsync(Runnable)} 完全一致，区别只在于能把底层
     * {@code TaskHandle} 交回调用方：插件可以在插件禁用前撤销任务，或查询任务是
     * 否已进入终态。提交被拒绝时返回一个 {@linkplain CancellableTask#isCancelled()
     * 已取消}的句柄（不抛异常），与 {@code runAsync} 的行为保持一致。</p>
     *
     * @param task 要执行的任务
     * @return 该任务的可取消句柄
     */
    default @NotNull CancellableTask runAsyncCancellable(@NotNull Runnable task) {
        this.runAsync(task);
        return CancellableTask.NONE;
    }

    /**
     * 延迟提交一个异步任务并返回可取消句柄。
     *
     * <p>语义与 {@link #runDelayed(Runnable, long, TimeUnit)} 一致；返回的句柄在
     * 任务到期前取消即生效（不会在执行开始后才被取消动作追上）。提交被拒绝时
     * 返回一个已取消句柄（不抛异常）。</p>
     *
     * @param task  要执行的任务
     * @param delay 延迟时间
     * @param unit  时间单位
     * @return 该任务的可取消句柄
     * @throws IllegalArgumentException 如果 {@code delay} 为负
     */
    default @NotNull CancellableTask runDelayedCancellable(@NotNull Runnable task, long delay, @NotNull TimeUnit unit) {
        this.runDelayed(task, delay, unit);
        return CancellableTask.NONE;
    }

    /**
     * @return Mili scheduler version identifier
     */
    @NotNull String version();
}
