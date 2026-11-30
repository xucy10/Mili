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
            // 协议层任何异常都不得影响网络线程
            LOGGER.warn("[Nexus] inbound handling failed: {}", t.toString());
            return true;
        }
    }
}
