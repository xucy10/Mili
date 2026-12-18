package fun.bm.mili.nexus.event;

import fun.bm.mili.nexus.protocol.ProtocolException;
import fun.bm.mili.nexus.protocol.WireIO;

import java.nio.ByteBuffer;

/**
 * 客户端事件消息编解码。
 *
 * <h3>ClientEvent（客户端 → 服务端）</h3>
 * <pre>utf type | byte flags | int dataLength | bytes data</pre>
 *
 * <p>{@code type} 是插件自定义的事件类型名（如 {@code gui.close}、{@code hud.click}），
 * 由服务端按注册关系分发给订阅它的处理器；{@code flags} 保留，bit0 表示
 * “需要回执”。载荷上限 {@link #MAX_DATA_BYTES}，超出即视为非法请求。
 */
public final class EventMessages {

    /** 单个事件载荷的最大字节数。 */
    public static final int MAX_DATA_BYTES = 8192;

    private EventMessages() {
    }

    /** flag bit：请求服务端回执。 */
    public static final int FLAG_REPLY_REQUESTED = 0x01;

    /** 客户端事件。 */
    public record ClientEvent(String type, int flags, byte[] data) {

        public byte[] encode() {
            final int length = this.data == null ? 0 : this.data.length;
            if (length > MAX_DATA_BYTES) {
                throw new ProtocolException("client event data too large: " + length
                        + " > " + MAX_DATA_BYTES);
            }
            final ByteBuffer buffer = ByteBuffer.allocate(3 + 64 + 4 + length);
            WireIO.writeUtf(buffer, this.type == null ? "" : this.type, 64);
            buffer.put((byte) Math.max(0, Math.min(0xFF, this.flags)));
            buffer.putInt(length);
            if (length > 0) {
                buffer.put(this.data);
            }
            return trim(buffer);
        }

        public static ClientEvent decode(final byte[] raw) {
            if (raw == null || raw.length < 7) {
                throw new ProtocolException("client event too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(raw);
            final String type = WireIO.readUtf(buffer, 64);
            final int flags = buffer.get() & 0xFF;
            final int length = buffer.getInt();
            if (length < 0 || length > MAX_DATA_BYTES) {
                throw new ProtocolException("client event data length out of range: " + length);
            }
            final byte[] data = length == 0 ? null : WireIO.readBytes(buffer, length);
            return new ClientEvent(type, flags, data);
        }
    }

    /** 服务端对请求回执的应答负载。 */
    public record EventReceipt(String type, int code, String message) {

        public byte[] encode() {
            final ByteBuffer buffer = ByteBuffer.allocate(64 + 8 + 256);
            WireIO.writeUtf(buffer, this.type == null ? "" : this.type, 64);
            buffer.putInt(this.code);
            WireIO.writeUtf(buffer, this.message == null ? "" : this.message, WireIO.MAX_STRING_CHARS);
            return trim(buffer);
        }

        public static EventReceipt decode(final byte[] raw) {
            if (raw == null || raw.length < 6) {
                throw new ProtocolException("event receipt too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(raw);
            final String type = WireIO.readUtf(buffer, 64);
            final int code = buffer.getInt();
            final String message = buffer.remaining() >= 2
                    ? WireIO.readUtf(buffer, WireIO.MAX_STRING_CHARS) : "";
            return new EventReceipt(type, code, message);
        }
    }

    private static byte[] trim(final ByteBuffer buffer) {
        final byte[] bytes = new byte[buffer.position()];
        System.arraycopy(buffer.array(), 0, bytes, 0, bytes.length);
        return bytes;
    }
}
