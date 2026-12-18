package fun.bm.mili.nexus.notify;

import fun.bm.mili.config.modules.nexus.NexusConfig;
import fun.bm.mili.nexus.protocol.CapabilitySet;
import fun.bm.mili.nexus.protocol.WireType;
import fun.bm.mili.nexus.server.NexusManager;
import fun.bm.mili.nexus.server.NexusSession;

import java.util.UUID;
import java.util.concurrent.atomic.LongAdder;

/**
 * 服务端通知服务 —— 把结构化通知下发给指定玩家或全体已握手玩家。
 *
 * <p>通知不经过聊天栏强制呈现：客户端 Mod 按 {@code kind} 选择呈现方式，
 * 是否显示、如何显示完全由客户端决定；服务端只负责可靠投递与计数。
 */
public final class NotifyService {

    /** 投递结果。 */
    public enum Outcome {
        /** 已交给客户端。 */
        SENT,
        /** 目标会话不存在（玩家未进服或未装载 Nexus）。 */
        NO_SESSION,
        /** 会话未协商通知能力。 */
        CAPABILITY_MISSING,
        /** 服务/模块未启用。 */
        DISABLED,
        /** 出站限流丢弃。 */
        DROPPED
    }

    /** 便捷构造：动作栏文本。 */
    public static NotifyMessages.ServerNotify actionbar(final String body, final int durationMs) {
        return new NotifyMessages.ServerNotify(NotifyMessages.Kind.ACTIONBAR, "", body, "",
                durationMs, "");
    }

    /** 便捷构造：标题 + 副标题。 */
    public static NotifyMessages.ServerNotify title(final String title, final String subtitle,
                                                    final int durationMs) {
        return new NotifyMessages.ServerNotify(NotifyMessages.Kind.TITLE, title, subtitle, "",
                durationMs, "");
    }

    /** 便捷构造：toast。 */
    public static NotifyMessages.ServerNotify toast(final String title, final String body) {
        return new NotifyMessages.ServerNotify(NotifyMessages.Kind.TOAST, title, body, "",
                0, "");
    }

    private final NexusManager manager;
    private final LongAdder sent = new LongAdder();
    private final LongAdder dropped = new LongAdder();

    public NotifyService(final NexusManager manager) {
        this.manager = manager;
    }

    public boolean isRunning() {
        return this.manager != null && this.manager.isEnabled();
    }

    /** 下发通知给单个玩家。 */
    public Outcome send(final UUID playerId, final NotifyMessages.ServerNotify notify) {
        if (!isRunning()) {
            return Outcome.DISABLED;
        }
        // Mili start - fix: 兑现模块级开关（改造前 notifyEnabled 无消费方）
        if (!NexusConfig.notifyEnabled) {
            return Outcome.DISABLED;
        }
        final NexusSession session = this.manager.sessionFor(playerId);
        if (session == null || !session.isHandshaked()) {
            return Outcome.NO_SESSION;
        }
        if (!session.hasCapability(CapabilitySet.NOTIFY)) {
            return Outcome.CAPABILITY_MISSING;
        }
        // Mili start - fix（S-33）：单播此前不更新统计，导致监控只反映广播；
        // 统一走与广播相同的 sent/dropped 记账入口。
        if (session.send(WireType.SERVER_NOTIFY, notify.encode())) {
            this.sent.increment();
            return Outcome.SENT;
        }
        this.dropped.increment();
        return Outcome.DROPPED;
    }

    /** 广播给所有已握手且具备通知能力的玩家。 */
    public int broadcast(final NotifyMessages.ServerNotify notify) {
        if (!isRunning()) {
            return 0;
        }
        if (!NexusConfig.notifyEnabled) {
            return 0;
        }
        int delivered = 0;
        for (final NexusSession session : this.manager.sessions()) {
            if (!session.isHandshaked() || !session.hasCapability(CapabilitySet.NOTIFY)) {
                continue;
            }
            if (session.send(WireType.SERVER_NOTIFY, notify.encode())) {
                delivered++;
                this.sent.increment();
            } else {
                this.dropped.increment();
            }
        }
        return delivered;
    }

    public String diagnostics() {
        return String.format("sent=%d dropped=%d", this.sent.sum(), this.dropped.sum());
    }
}
