package fun.bm.mili.lmili.coordinator;

import com.mojang.logging.LogUtils;
import org.slf4j.Logger;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 协调器周期任务原语 —— Folia 下**真正可用**的定时任务能力。
 *
 * <p><b>为什么需要它</b>：项目里现有的两条周期任务路径在 Folia 下都不可靠：
 * <ol>
 *   <li>{@code Bukkit.getScheduler().runTaskTimer(...)} ——
 *       {@code CraftScheduler.handle()} 第一行就抛 {@code UnsupportedOperationException}，
 *       直接抛异常；</li>
 *   <li>{@code LMiliGlobalRegionScheduler.runAtFixedRate(...)} ——
 *       实现是"简化实现：仅执行一次"，周期语义<b>根本没生效</b>。</li>
 * </ol>
 * 因此凡是"需要周期跑一下"的组件，此前要么接不上、要么静默只跑一次。
 *
 * <p><b>本原语的语义</b>：
 * <ul>
 *   <li>基于<b>独立虚拟线程</b>调度器（JDK 25），不占用 region tick 线程，
 *       也不触碰任何 region 拥有的数据 —— 组件的任务必须是<b>线程安全</b>的；</li>
 *   <li>异常隔离：单次执行抛异常只记日志，<b>不终止</b>周期；</li>
 *   <li>幂等取消；组件停止时由协调器统一取消。</li>
 * </ul>
 *
 * <p><b>线程安全提醒</b>：任务体若要访问 world / entity / chunk 数据，
 * 必须自行走 region 上下文（Folia 的所有权约束），不能在这里直接访问。
 */
public final class HubTaskScheduler implements AutoCloseable {

    private static final Logger LOGGER = LogUtils.getLogger();

    private final ScheduledExecutorService executor;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public HubTaskScheduler(final String name) {
        // Mili start - fix: OfVirtual 没有 daemon(boolean)（虚拟线程天然 daemon，
        // 该方法只存在于 OfPlatform）；调用它导致 CI 编译失败。
        final ThreadFactory factory = Thread.ofVirtual()
                .name(name + "-", 0)
                .factory();
        // Mili end
        this.executor = Executors.newScheduledThreadPool(1, factory);
    }

    /**
     * 注册一个周期任务。
     *
     * @param name         任务名（诊断用）
     * @param initialDelay 首次执行延迟
     * @param period       周期间隔
     * @param unit         时间单位
     * @param task         任务体（异常被隔离并记录）
     * @return 任务句柄（可取消）；若调度器已关闭返回 {@code null}
     */
    public ScheduledFuture<?> scheduleAtFixedRate(final String name,
                                                  final long initialDelay,
                                                  final long period,
                                                  final TimeUnit unit,
                                                  final Runnable task) {
        if (this.closed.get()) {
            return null;
        }
        try {
            return this.executor.scheduleAtFixedRate(() -> {
                try {
                    task.run();
                } catch (Throwable t) {
                    // 隔离：单次异常不得终止周期任务
                    LOGGER.warn("[HubTaskScheduler] Task '{}' threw (continuing)", name, t);
                }
            }, initialDelay, period, unit);
        } catch (Throwable t) {
            LOGGER.warn("[HubTaskScheduler] Failed to schedule task '{}'", name, t);
            return null;
        }
    }

    /**
     * 注册一个延迟任务（一次性）。
     *
     * @param name  任务名
     * @param delay 延迟
     * @param unit  时间单位
     * @param task  任务体
     * @return 任务句柄
     */
    public ScheduledFuture<?> schedule(final String name,
                                       final long delay,
                                       final TimeUnit unit,
                                       final Runnable task) {
        if (this.closed.get()) {
            return null;
        }
        try {
            return this.executor.schedule(() -> {
                try {
                    task.run();
                } catch (Throwable t) {
                    LOGGER.warn("[HubTaskScheduler] Task '{}' threw", name, t);
                }
            }, delay, unit);
        } catch (Throwable t) {
            LOGGER.warn("[HubTaskScheduler] Failed to schedule delayed task '{}'", name, t);
            return null;
        }
    }

    /** 关闭调度器（取消全部任务；幂等） */
    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        try {
            this.executor.shutdownNow();
        } catch (Throwable t) {
            LOGGER.warn("[HubTaskScheduler] Shutdown failed", t);
        }
    }

    /** 调度器是否已关闭 */
    public boolean isClosed() {
        return this.closed.get();
    }
}
