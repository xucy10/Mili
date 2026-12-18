package fun.bm.mili.nexus.server;

import com.mojang.logging.LogUtils;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;

/**
 * Nexus 传输入口 —— NMS 入站钩子调用的唯一静态门面。
 *
 * <p>只做“是否接管”的判断与异常隔离；具体解析、限流、路由全在
 * {@link NexusManager}。出站不经过此类，直接由会话发送原版
 * {@code ClientboundCustomPayloadPacket}。
 */
public final class NexusTransport {

    private static final Logger LOGGER = LogUtils.getLogger();

    private NexusTransport() {
    }

    /** 入站异常日志最小间隔（毫秒）；期间只记 debug，避免恶意/损坏客户端刷屏。 */
    private static final long WARN_INTERVAL_MS = 60_000L;

    private static final java.util.concurrent.atomic.AtomicLong LAST_WARN_AT = new java.util.concurrent.atomic.AtomicLong(0L);

    /**
     * 处理入站原始负载。
     *
     * @return {@code true} 表示该负载属于 Nexus 频道且已被（或应被）接管，
     *         调用方不应再交给 Paper 插件消息分发
     */
    public static boolean handleInbound(final ServerPlayer player, final byte[] data) {
        final NexusManager manager = NexusManager.get();
        if (manager == null || !manager.isEnabled()) {
            return false;
        }
        try {
            return manager.onRawPacket(player, data);
        } catch (final Throwable t) {
            // 协议层任何异常都不得影响网络线程；异常日志限流，防止刷屏。
            logInboundFailure(t);
            return true;
        }
    }

    /** 限流入站异常日志：窗口内首条记 warn，其余仅 debug。 */
    private static void logInboundFailure(final Throwable t) {
        final long now = System.currentTimeMillis();
        final long last = LAST_WARN_AT.get();
        if (now - last >= WARN_INTERVAL_MS && LAST_WARN_AT.compareAndSet(last, now)) {
            LOGGER.warn("[Nexus] inbound handling failed (rate-limited): {}", t.toString());
        } else {
            LOGGER.debug("[Nexus] inbound handling failed: {}", t.toString());
        }
    }
}
