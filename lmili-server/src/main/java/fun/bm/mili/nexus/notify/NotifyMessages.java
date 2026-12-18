package fun.bm.mili.nexus.notify;

import fun.bm.mili.nexus.protocol.ProtocolException;
import fun.bm.mili.nexus.protocol.WireIO;

import java.nio.ByteBuffer;

/**
 * 服务端通知消息编解码。
 *
 * <h3>ServerNotify（服务端 → 客户端）</h3>
 * <pre>utf kind | utf title | utf body | utf icon | int durationMs | utf requestId</pre>
 *
 * <p>{@code kind} 决定呈现方式（{@code CHAT} / {@code TITLE} / {@code SUBTITLE} /
 * {@code ACTIONBAR} / {@code TOAST}）；{@code icon} 为可选的物品/材质标识，仅部分
 * 呈现方式使用，缺省为空串。{@code requestId} 由调用方生成，用于诊断关联。
 */
public final class NotifyMessages {

    private NotifyMessages() {
    }

    /** 呈现方式。 */
    public static final class Kind {
        public static final String CHAT = "CHAT";
        public static final String TITLE = "TITLE";
        public static final String SUBTITLE = "SUBTITLE";
        public static final String ACTIONBAR = "ACTIONBAR";
        public static final String TOAST = "TOAST";

        private Kind() {
        }
    }

    /** 服务端通知。 */
    public record ServerNotify(String kind, String title, String body, String icon,
                               int durationMs, String requestId) {

        public byte[] encode() {
            final ByteBuffer buffer = ByteBuffer.allocate(32 + 128 + 512 + 64 + 4 + 64);
            WireIO.writeUtf(buffer, this.kind == null ? "" : this.kind, 32);
            WireIO.writeUtf(buffer, this.title == null ? "" : this.title, 128);
            WireIO.writeUtf(buffer, this.body == null ? "" : this.body, 512);
            WireIO.writeUtf(buffer, this.icon == null ? "" : this.icon, 64);
            buffer.putInt(Math.max(0, this.durationMs));
            WireIO.writeUtf(buffer, this.requestId == null ? "" : this.requestId, 64);
            return trim(buffer);
        }

        public static ServerNotify decode(final byte[] raw) {
            if (raw == null || raw.length < 6) {
                throw new ProtocolException("server notify too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(raw);
            final String kind = WireIO.readUtf(buffer, 32);
            final String title = WireIO.readUtf(buffer, 128);
            final String body = WireIO.readUtf(buffer, 512);
            final String icon = WireIO.readUtf(buffer, 64);
            final int durationMs = buffer.remaining() >= 4 ? buffer.getInt() : 0;
            final String requestId = buffer.remaining() >= 2
                    ? WireIO.readUtf(buffer, 64) : "";
            return new ServerNotify(kind, title, body, icon, durationMs, requestId);
        }
    }

    /** 客户端对通知的可见性回执（可选路径，当前只统计）。 */
    public record NotifyAck(String requestId, int code) {

        public byte[] encode() {
            final ByteBuffer buffer = ByteBuffer.allocate(64 + 4);
            WireIO.writeUtf(buffer, this.requestId == null ? "" : this.requestId, 64);
            buffer.putInt(this.code);
            return trim(buffer);
        }

        public static NotifyAck decode(final byte[] raw) {
            if (raw == null || raw.length < 2) {
                throw new ProtocolException("notify ack too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(raw);
            final String requestId = WireIO.readUtf(buffer, 64);
            final int code = buffer.remaining() >= 4 ? buffer.getInt() : 0;
            return new NotifyAck(requestId, code);
        }
    }

    private static byte[] trim(final ByteBuffer buffer) {
        final byte[] bytes = new byte[buffer.position()];
        System.arraycopy(buffer.array(), 0, bytes, 0, bytes.length);
        return bytes;
    }
}
