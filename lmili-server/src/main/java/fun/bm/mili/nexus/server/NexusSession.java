package fun.bm.mili.nexus.server;

import fun.bm.mili.nexus.protocol.CapabilitySet;
import fun.bm.mili.nexus.protocol.NexusFramer;
import fun.bm.mili.nexus.protocol.NexusProtocol;
import fun.bm.mili.nexus.protocol.TokenBucket;
import fun.bm.mili.nexus.protocol.WireType;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.server.level.ServerPlayer;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 单个玩家的 Nexus 会话 —— 帧编解码、限流、握手状态与出站发送。
 *
 * <p><b>线程模型</b>：入站由网络线程驱动；出站可从任意线程调用。
 * {@link #send} 内部对 framer 加锁（framer 非线程安全），其余状态用原子类型。
 */
public final class NexusSession {

    private final UUID playerId;
    private final ServerPlayer player;
    private final String playerName;
    private final NexusFramer framer;
    private final TokenBucket inboundBytes;
    private final TokenBucket outboundBytes;
    private final NexusMetrics metrics;
    private final AtomicLong sequenceIds = new AtomicLong();
    private final AtomicLong lastActivityMillis = new AtomicLong(System.currentTimeMillis());
    private final long createdAtMillis = System.currentTimeMillis();
    private volatile boolean handshaked;
    private volatile CapabilitySet capabilities = CapabilitySet.none();
    private volatile int negotiatedProtocolVersion = -1;
    private volatile long incompleteHighWater;

    public NexusSession(final ServerPlayer player, final int inboundBytesPerSecond,
                        final int inboundBytesBurst, final int outboundBytesPerSecond,
                        final NexusMetrics metrics) {
        this.player = player;
        this.playerId = player.getUUID();
        this.playerName = player.getName().getString();
        this.framer = new NexusFramer();
        this.inboundBytes = new TokenBucket(inboundBytesBurst, inboundBytesPerSecond);
        this.outboundBytes = new TokenBucket(Math.max(4096, inboundBytesBurst), Math.max(65536, outboundBytesPerSecond));
        this.metrics = metrics;
    }

    public UUID playerId() {
        return this.playerId;
    }

    public ServerPlayer player() {
        return this.player;
    }

    public String playerName() {
        return this.playerName;
    }

    public boolean isHandshaked() {
        return this.handshaked;
    }

    public void markHandshaken(final CapabilitySet capabilities, final int protocolVersion) {
        this.capabilities = capabilities == null ? CapabilitySet.none() : capabilities;
        this.negotiatedProtocolVersion = protocolVersion;
        this.handshaked = true;
    }

    public CapabilitySet capabilities() {
        return this.capabilities;
    }

    public boolean hasCapability(final long capabilityBit) {
        return this.capabilities.has(capabilityBit);
    }

    public int negotiatedProtocolVersion() {
        return this.negotiatedProtocolVersion;
    }

    /** 入站限流：按字节消耗令牌。 */
    public boolean tryConsumeInbound(final int bytes) {
        final boolean allowed = this.inboundBytes.tryAcquire(bytes);
        if (!allowed) {
            this.metrics.recordRateLimited();
        }
        return allowed;
    }

    /** 解码一个原始入站负载；返回完整消息或分片等待状态。 */
    public NexusFramer.Decoded decode(final byte[] raw) {
        final NexusFramer.Decoded decoded = this.framer.decode(raw);
        this.incompleteHighWater = Math.max(this.incompleteHighWater, this.framer.incompleteHighWater());
        return decoded;
    }

    /**
     * 发送一条逻辑消息（自动分片）。
     *
     * @return 是否全部帧都成功入队
     */
    public boolean send(final WireType type, final byte[] payload) {
        final List<byte[]> frames;
        synchronized (this.framer) {
            frames = this.framer.encode(type, (int) this.sequenceIds.getAndIncrement(), payload);
        }
        for (final byte[] frame : frames) {
            if (!this.outboundBytes.tryAcquire(frame.length)) {
                this.metrics.recordFrameDropped();
                return false;
            }
            if (this.player == null || this.player.connection == null) {
                return false;
            }
            this.player.connection.send(new ClientboundCustomPayloadPacket(
                    new fun.bm.mili.nexus.protocol.NexusPayload(frame)));
            this.metrics.recordFrameOut(frame.length);
        }
        return true;
    }

    public boolean sendError(final int code, final String message) {
        return this.send(WireType.ERROR, new fun.bm.mili.nexus.protocol.HandshakeMessages.ErrorEnvelope(code, message).encode());
    }

    public boolean sendUnsupportedVersion() {
        return this.sendError(fun.bm.mili.nexus.protocol.HandshakeMessages.ErrorCode.UNSUPPORTED_VERSION,
                "protocol version mismatch");
    }

    public long incompleteHighWater() {
        return this.incompleteHighWater;
    }

    public long createdAtMillis() {
        return this.createdAtMillis;
    }

    public void touch() {
        this.lastActivityMillis.set(System.currentTimeMillis());
    }

    public long lastActivityMillis() {
        return this.lastActivityMillis.get();
    }

    /** 会话结束时释放重组缓冲。 */
    public void close() {
        this.framer.clear();
    }
}
