package fun.bm.mili.api;

import fun.bm.mili.api.content.ContentTickRegistry;
import org.bukkit.Location;
import org.bukkit.World;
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
     * 获取绑定到指定区块的调度器（Mili start - fix：开放给插件的区块级调度能力）。
     *
     * <p>返回的调度器把任务落到目标区块所属区域的 tick 上下文执行，任务体内可以直接
     * 读写该区域的世界状态，但每次提交都必须能归因到一个已注册且允许调度的插件身份，
     * 并消耗该身份的并发、在途与提交预算额度；超出即被拒绝，绝不排队等待。</p>
     *
     * <p>未装配实现（例如运行在非 Folia 平台或功能关闭）时返回静默丢弃的
     * {@link BlockScheduler#NOOP}：提交不会抛异常，但也不会执行，调用方需以
     * {@link #version()} 与 {@link Mili#isSupported()} 判断可用性。</p>
     *
     * @param world  目标世界（必须已注册）
     * @param chunkX 区块 X
     * @param chunkZ 区块 Z
     * @return 该区块的调度器；不会为 null
     */
    default @NotNull BlockScheduler forChunk(@NotNull World world, int chunkX, int chunkZ) {
        return BlockScheduler.NOOP;
    }

    /**
     * 获取内容时间刻登记入口（Mili start - fix：新增内容的专有时间刻）。
     *
     * <p>用于植物、自定义方块等需要按固定周期在自身所在位置执行的逻辑。登记模板后
     * 通过句柄把具体坐标 {@code track} 进去；实例随区块卸载自动失效，超预算自动顺延
     * 并计入审计。未装配实现返回静默丢弃的 {@link ContentTickRegistry#NOOP}。</p>
     *
     * @return 内容 tick 登记入口；不会为 null
     */
    default @NotNull ContentTickRegistry contentTicking() {
        return ContentTickRegistry.NOOP;
    }

    /**
     * @return Mili scheduler version identifier
     */
    @NotNull String version();
}
