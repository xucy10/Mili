package fun.bm.mili.nexus.protocol;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/**
 * Nexus 自定义负载载体 —— 频道 {@code lmili:nexus} 的原始字节帧。
 *
 * <p>26.2 的官方 {@code custom_payload} 编解码对未注册类型一律退化为
 * {@link net.minecraft.network.protocol.common.custom.DiscardedPayload}（内容被丢弃），
 * 因此 Nexus 必须在 {@code CustomPacketPayload.codec} 的类型表中登记自己的
 * {@code TypeAndCodec}（见 {@code src/minecraft} 下的核心补丁），两端才能收发带数据的帧。
 *
 * <p>线格式本身由 {@link NexusFramer} 负责，本类只做字节容器与流编解码。
 */
public record NexusPayload(byte[] data) implements CustomPacketPayload {

    /** Nexus 频道负载类型。 */
    public static final CustomPacketPayload.Type<NexusPayload> TYPE =
            new CustomPacketPayload.Type<>(NexusProtocol.CHANNEL_IDENTIFIER);

    /** 帧字节编解码：写入/读取剩余全部字节。 */
    public static final StreamCodec<FriendlyByteBuf, NexusPayload> CODEC = CustomPacketPayload.codec(
            (payload, buffer) -> buffer.writeByteArray(payload.data()),
            buffer -> new NexusPayload(buffer.readByteArray()));

    @Override
    public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
