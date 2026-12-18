package fun.bm.mili.nexus.resourcepack;

import fun.bm.mili.nexus.protocol.ProtocolException;
import fun.bm.mili.nexus.protocol.WireIO;

import java.nio.ByteBuffer;

/**
 * 资源包协同消息编解码。
 *
 * <h3>ResourcePackPush（服务端 → 客户端）</h3>
 * <pre>utf id | utf url | utf sha1 | long sizeBytes | byte required | utf prompt</pre>
 *
 * <h3>ResourcePackProgress（客户端 → 服务端）</h3>
 * <pre>utf id | byte stage | long bytesDownloaded | utf message</pre>
 *
 * <h3>ResourcePackResult（客户端 → 服务端）</h3>
 * <pre>utf id | byte result | utf message</pre>
 */
public final class ResourcePackMessages {

    private ResourcePackMessages() {
    }

    /** 下载阶段。 */
    public static final class Stage {
        public static final int PENDING = 0;
        public static final int DOWNLOADING = 1;
        public static final int DONE = 2;
        public static final int FAILED = 3;

        private Stage() {
        }
    }

    /** 最终结果码。 */
    public static final class Result {
        public static final int SUCCESS = 0;
        public static final int FAILED = 1;
        public static final int DECLINED = 2;
        public static final int DISCARDED = 3;

        private Result() {
        }
    }

    /** 服务端下发的资源包描述符。 */
    public record ResourcePackPush(String id, String url, String sha1, long sizeBytes,
                                   boolean required, String prompt) {

        public byte[] encode() {
            final ByteBuffer buffer = ByteBuffer.allocate(64 + 512 + 64 + 8 + 1 + 256);
            WireIO.writeUtf(buffer, this.id == null ? "" : this.id, 64);
            WireIO.writeUtf(buffer, this.url == null ? "" : this.url, 512);
            WireIO.writeUtf(buffer, this.sha1 == null ? "" : this.sha1, 64);
            buffer.putLong(Math.max(0L, this.sizeBytes));
            buffer.put((byte) (this.required ? 1 : 0));
            WireIO.writeUtf(buffer, this.prompt == null ? "" : this.prompt, 256);
            return trim(buffer);
        }

        public static ResourcePackPush decode(final byte[] raw) {
            if (raw == null || raw.length < 9) {
                throw new ProtocolException("resource pack push too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(raw);
            final String id = WireIO.readUtf(buffer, 64);
            final String url = WireIO.readUtf(buffer, 512);
            final String sha1 = WireIO.readUtf(buffer, 64);
            final long sizeBytes = buffer.getLong();
            final boolean required = (buffer.get() & 0xFF) != 0;
            final String prompt = buffer.remaining() >= 2
                    ? WireIO.readUtf(buffer, 256) : "";
            return new ResourcePackPush(id, url, sha1, sizeBytes, required, prompt);
        }
    }

    /** 客户端下载进度。 */
    public record ResourcePackProgress(String id, int stage, long bytesDownloaded, String message) {

        public byte[] encode() {
            final ByteBuffer buffer = ByteBuffer.allocate(64 + 1 + 8 + 256);
            WireIO.writeUtf(buffer, this.id == null ? "" : this.id, 64);
            buffer.put((byte) Math.max(0, Math.min(0xFF, this.stage)));
            buffer.putLong(Math.max(0L, this.bytesDownloaded));
            WireIO.writeUtf(buffer, this.message == null ? "" : this.message, 256);
            return trim(buffer);
        }

        public static ResourcePackProgress decode(final byte[] raw) {
            if (raw == null || raw.length < 9) {
                throw new ProtocolException("resource pack progress too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(raw);
            final String id = WireIO.readUtf(buffer, 64);
            final int stage = buffer.get() & 0xFF;
            final long bytesDownloaded = buffer.getLong();
            final String message = buffer.remaining() >= 2
                    ? WireIO.readUtf(buffer, 256) : "";
            return new ResourcePackProgress(id, stage, bytesDownloaded, message);
        }
    }

    /** 客户端最终结果。 */
    public record ResourcePackResult(String id, int result, String message) {

        public byte[] encode() {
            final ByteBuffer buffer = ByteBuffer.allocate(64 + 1 + 256);
            WireIO.writeUtf(buffer, this.id == null ? "" : this.id, 64);
            buffer.put((byte) Math.max(0, Math.min(0xFF, this.result)));
            WireIO.writeUtf(buffer, this.message == null ? "" : this.message, 256);
            return trim(buffer);
        }

        public static ResourcePackResult decode(final byte[] raw) {
            if (raw == null || raw.length < 3) {
                throw new ProtocolException("resource pack result too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(raw);
            final String id = WireIO.readUtf(buffer, 64);
            final int result = buffer.get() & 0xFF;
            final String message = buffer.remaining() >= 2
                    ? WireIO.readUtf(buffer, 256) : "";
            return new ResourcePackResult(id, result, message);
        }
    }

    private static byte[] trim(final ByteBuffer buffer) {
        final byte[] bytes = new byte[buffer.position()];
        System.arraycopy(buffer.array(), 0, bytes, 0, bytes.length);
        return bytes;
    }
}
