package fun.bm.mili.nexus.passthrough;

import fun.bm.mili.nexus.protocol.ProtocolException;
import fun.bm.mili.nexus.protocol.WireIO;

import java.nio.ByteBuffer;

/**
 * 通用透传消息编解码。
 *
 * <h3>Passthrough（双向，方向由发送方决定）</h3>
 * <pre>utf channel | int payloadLength | bytes payload</pre>
 *
 * <p>通道名是插件自定义的路由键（如 {@code myplugin:sync}）。服务端按通道名把
 * 入站透传派发给已注册的处理器；出站由插件直接指定目标会话。载荷上限
 * {@link #MAX_PAYLOAD_BYTES}，超出即拒绝。
 */
public final class PassthroughMessages {

    /** 单个透传载荷的最大字节数。 */
    public static final int MAX_PAYLOAD_BYTES = 32 * 1024;

    private PassthroughMessages() {
    }

    /** 双向透传帧。 */
    public record Passthrough(String channel, byte[] payload) {

        public byte[] encode() {
            final int length = this.payload == null ? 0 : this.payload.length;
            if (length > MAX_PAYLOAD_BYTES) {
                throw new ProtocolException("passthrough payload too large: " + length
                        + " > " + MAX_PAYLOAD_BYTES);
            }
            final ByteBuffer buffer = ByteBuffer.allocate(64 + 4 + length);
            WireIO.writeUtf(buffer, this.channel == null ? "" : this.channel, 64);
            buffer.putInt(length);
            if (length > 0) {
                buffer.put(this.payload);
            }
            return trim(buffer);
        }

        public static Passthrough decode(final byte[] raw) {
            if (raw == null || raw.length < 6) {
                throw new ProtocolException("passthrough too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(raw);
            final String channel = WireIO.readUtf(buffer, 64);
            final int length = buffer.getInt();
            if (length < 0 || length > MAX_PAYLOAD_BYTES) {
                throw new ProtocolException("passthrough payload length out of range: " + length);
            }
            final byte[] payload = length == 0 ? null : WireIO.readBytes(buffer, length);
            return new Passthrough(channel, payload);
        }
    }

    private static byte[] trim(final ByteBuffer buffer) {
        final byte[] bytes = new byte[buffer.position()];
        System.arraycopy(buffer.array(), 0, bytes, 0, bytes.length);
        return bytes;
    }
}
