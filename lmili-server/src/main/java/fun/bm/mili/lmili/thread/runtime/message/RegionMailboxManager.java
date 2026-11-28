package fun.bm.mili.lmili.thread.runtime.message;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * RegionMailbox 管理器 —— P2 跨 Region 邮箱的装配点与全局注册表。
 *
 * <p><b>填补的缺口</b>：{@link RegionMailbox} 与 {@link CrossRegionMessage} 此前
 * 没有任何生产者/消费者（全仓 0 处 send/drain 接线）。本管理器把邮箱挂到真实路径上：
 * <ul>
 *   <li><b>生产者</b>：{@code CrossRegionHelper} 的两个溢出点（总队列满 / 目标 region
 *       队列满）—— 溢出事件不再丢弃，改投目标 region 的邮箱；</li>
 *   <li><b>消费者</b>：{@code CrossRegionHelper.onRegionTick}（目标 region owner 线程的
 *       tick 边界，patch 已接线）—— 先补投邮箱溢出事件，再走正常 pending 队列。</li>
 * </ul>
 *
 * <p><b>键选择</b>：邮箱按 {@code RegionizedWorldData} 身份键控（跨区事件的目标即为
 * 该对象）。{@code regionId} 仅用于诊断，取 identityHashCode。</p>
 *
 * <p><b>内存边界</b>：邮箱总数上限 {@value #MAX_MAILBOXES}；超限时 send 返回 false，
 * 调用方退回原丢弃语义。邮箱生命周期由 region 卸载钩子管理
 * （{@code CrossRegionHelper.onRegionUnload} → {@link #unregister}）——
 * drain 刻意不移除空邮箱（复核 S1：移除与并发 send 竞争会丢消息）。</p>
 */
public final class RegionMailboxManager {

    private static final int MAX_MAILBOXES = 1024;

    private static final ConcurrentHashMap<Object, RegionMailbox> MAILBOXES = new ConcurrentHashMap<>();

    private static final LongAdder spilledCount = new LongAdder();
    private static final LongAdder drainedCount = new LongAdder();
    private static final LongAdder overflowDropped = new LongAdder();

    private RegionMailboxManager() {}

    /**
     * 投递一条跨 Region 消息到目标邮箱。
     *
     * @param targetKey 目标 region 键（RegionizedWorldData）
     * @param message   消息（operation 在目标 owner 线程 drain 时执行）
     * @return true 投递成功；false 邮箱不可用（容量上限 / 空参数），调用方应走原降级路径
     */
    public static boolean send(Object targetKey, CrossRegionMessage message) {
        if (targetKey == null || message == null) {
            return false;
        }
        final RegionMailbox mailbox = MAILBOXES.computeIfAbsent(targetKey, key -> {
            if (MAILBOXES.size() >= MAX_MAILBOXES) {
                return null;
            }
            return new RegionMailbox(System.identityHashCode(key));
        });
        if (mailbox == null) {
            overflowDropped.increment();
            return false;
        }
        mailbox.receive(message);
        spilledCount.increment();
        return true;
    }

    /**
     * 补投目标 region 邮箱中的全部溢出消息。
     *
     * <p><b>必须由目标 region 的 owner 线程调用</b>（tick 边界），与
     * {@code RegionMailbox.processAll} 的线程契约一致。</p>
     *
     * <p><b>设计决策（复核 S1 修正）</b>：此处<b>不移除</b>空邮箱。原先"空即移除"
     * 的三步（processAll → pendingCount 检查 → remove）非原子，与并发 send 竞争时
     * 会把刚收到的新消息连同邮箱一起移除（消息丢失 + taskUuid 泄漏）。
     * 邮箱的生命周期改由 region 卸载钩子（{@code CrossRegionHelper.onRegionUnload}
     * → {@link #unregister}）管理：存活 region 的空邮箱是合法常驻状态，
     * 总量由 {@link #MAX_MAILBOXES} 上界约束。</p>
     *
     * @param targetKey 目标 region 键
     * @return 实际补投的消息数量
     */
    public static int drain(Object targetKey) {
        if (targetKey == null) {
            return 0;
        }
        final RegionMailbox mailbox = MAILBOXES.get(targetKey);
        if (mailbox == null) {
            return 0;
        }
        final int processed = mailbox.processAll();
        if (processed > 0) {
            drainedCount.add(processed);
        }
        return processed;
    }

    /** region 销毁时显式清理（防御性；正常路径由 drain 的空清理兜住）。 */
    public static void unregister(Object targetKey) {
        if (targetKey != null) {
            MAILBOXES.remove(targetKey);
        }
    }

    public static long getSpilledCount() { return spilledCount.sum(); }
    public static long getDrainedCount() { return drainedCount.sum(); }
    public static long getOverflowDropped() { return overflowDropped.sum(); }
    public static int getMailboxCount() { return MAILBOXES.size(); }
}
