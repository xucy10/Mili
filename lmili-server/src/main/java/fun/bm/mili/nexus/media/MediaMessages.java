package fun.bm.mili.nexus.media;

import fun.bm.mili.nexus.protocol.ProtocolException;
import fun.bm.mili.nexus.protocol.WireIO;

import java.nio.ByteBuffer;

/**
 * 媒体控制消息编解码。
 *
 * <p>字段顺序即协议文档顺序，所有字符串与数值在解码时校验范围。
 */
public final class MediaMessages {

    private MediaMessages() {
    }

    /** 反馈码（客户端 → 服务端）。 */
    public static final class FeedbackCode {
        public static final int UNKNOWN = 0;
        public static final int MISSING_RESOURCE = 1;
        public static final int DECODE_ERROR = 2;
        public static final int UNSUPPORTED_FORMAT = 3;
        public static final int PLAYBACK_ERROR = 4;

        private FeedbackCode() {
        }
    }

    /** MEDIA_PLAY 负载。 */
    public record MediaPlay(String trackId, String resourceId, MediaScope scope,
                            float volume, boolean loop, int startMs, int regionRadiusChunks) {

        public byte[] encode() {
            final ByteBuffer buffer = ByteBuffer.allocate(64 + 256);
            WireIO.writeUtf(buffer, this.trackId, 64);
            WireIO.writeUtf(buffer, this.resourceId, 128);
            buffer.put((byte) this.scope.id());
            buffer.putFloat(this.volume);
            buffer.put((byte) (this.loop ? 1 : 0));
            buffer.putInt(this.startMs);
            buffer.putInt(this.regionRadiusChunks);
            return trim(buffer);
        }

        public static MediaPlay decode(final byte[] data) {
            if (data == null || data.length < 2) {
                throw new ProtocolException("media play too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            final String trackId = WireIO.readUtf(buffer, 64);
            final String resourceId = WireIO.readUtf(buffer, 128);
            final MediaScope scope = MediaScope.fromId(buffer.get() & 0xFF);
            final float volume = buffer.getFloat();
            final boolean loop = (buffer.get() & 0xFF) != 0;
            final int startMs = buffer.getInt();
            final int regionRadius = buffer.remaining() >= 4 ? buffer.getInt() : 0;
            return new MediaPlay(trackId, resourceId, scope, volume, loop, startMs, regionRadius);
        }
    }

    /** 轨道级控制负载（STOP/PAUSE/RESUME）。 */
    public record MediaTrackControl(String trackId) {

        public byte[] encode() {
            final ByteBuffer buffer = ByteBuffer.allocate(64);
            WireIO.writeUtf(buffer, this.trackId, 64);
            return trim(buffer);
        }

        public static MediaTrackControl decode(final byte[] data) {
            if (data == null || data.length < 2) {
                throw new ProtocolException("media control too short");
            }
            return new MediaTrackControl(WireIO.readUtf(ByteBuffer.wrap(data), 64));
        }
    }

    /** MEDIA_VOLUME 负载。 */
    public record MediaVolume(String trackId, float volume) {

        public byte[] encode() {
            final ByteBuffer buffer = ByteBuffer.allocate(68);
            WireIO.writeUtf(buffer, this.trackId, 64);
            buffer.putFloat(this.volume);
            return trim(buffer);
        }

        public static MediaVolume decode(final byte[] data) {
            if (data == null || data.length < 6) {
                throw new ProtocolException("media volume too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            final String trackId = WireIO.readUtf(buffer, 64);
            return new MediaVolume(trackId, buffer.getFloat());
        }
    }

    /** MEDIA_LOOP 负载。 */
    public record MediaLoop(String trackId, boolean loop) {

        public byte[] encode() {
            final ByteBuffer buffer = ByteBuffer.allocate(65);
            WireIO.writeUtf(buffer, this.trackId, 64);
            buffer.put((byte) (this.loop ? 1 : 0));
            return trim(buffer);
        }

        public static MediaLoop decode(final byte[] data) {
            if (data == null || data.length < 3) {
                throw new ProtocolException("media loop too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            final String trackId = WireIO.readUtf(buffer, 64);
            return new MediaLoop(trackId, (buffer.get() & 0xFF) != 0);
        }
    }

    /** MEDIA_SEEK 负载。 */
    public record MediaSeek(String trackId, int positionMs) {

        public byte[] encode() {
            final ByteBuffer buffer = ByteBuffer.allocate(68);
            WireIO.writeUtf(buffer, this.trackId, 64);
            buffer.putInt(this.positionMs);
            return trim(buffer);
        }

        public static MediaSeek decode(final byte[] data) {
            if (data == null || data.length < 6) {
                throw new ProtocolException("media seek too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            final String trackId = WireIO.readUtf(buffer, 64);
            return new MediaSeek(trackId, buffer.getInt());
        }
    }

    /** MEDIA_FEEDBACK 负载（客户端 → 服务端）。 */
    public record MediaFeedback(String trackId, int code) {

        public byte[] encode() {
            final ByteBuffer buffer = ByteBuffer.allocate(68);
            WireIO.writeUtf(buffer, this.trackId, 64);
            buffer.putInt(this.code);
            return trim(buffer);
        }

        public static MediaFeedback decode(final byte[] data) {
            if (data == null || data.length < 6) {
                throw new ProtocolException("media feedback too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            final String trackId = WireIO.readUtf(buffer, 64);
            return new MediaFeedback(trackId, buffer.getInt());
        }
    }

    /** 服务端下发的完整状态快照（MEDIA_STATE）。 */
    public record MediaState(String trackId, String resourceId, MediaScope scope, float volume,
                             boolean loop, boolean playing, boolean paused, int positionMs,
                             boolean failed, String errorMessage) {

        public byte[] encode() {
            final ByteBuffer buffer = ByteBuffer.allocate(96 + 256);
            WireIO.writeUtf(buffer, this.trackId, 64);
            WireIO.writeUtf(buffer, this.resourceId, 128);
            buffer.put((byte) this.scope.id());
            buffer.putFloat(this.volume);
            buffer.put((byte) ((this.loop ? 1 : 0) | (this.playing ? 2 : 0) | (this.paused ? 4 : 0)));
            buffer.putInt(this.positionMs);
            buffer.put((byte) (this.failed ? 1 : 0));
            WireIO.writeUtf(buffer, this.errorMessage == null ? "" : this.errorMessage, WireIO.MAX_STRING_CHARS);
            return trim(buffer);
        }

        public static MediaState decode(final byte[] data) {
            if (data == null || data.length < 3) {
                throw new ProtocolException("media state too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            final String trackId = WireIO.readUtf(buffer, 64);
            final String resourceId = WireIO.readUtf(buffer, 128);
            final MediaScope scope = MediaScope.fromId(buffer.get() & 0xFF);
            final float volume = buffer.getFloat();
            final int flags = buffer.get() & 0xFF;
            final int positionMs = buffer.getInt();
            final boolean failed = (buffer.get() & 0xFF) != 0;
            final String errorMessage = buffer.remaining() >= 2
                    ? WireIO.readUtf(buffer, WireIO.MAX_STRING_CHARS) : "";
            return new MediaState(trackId, resourceId, scope, volume,
                    (flags & 1) != 0, (flags & 2) != 0, (flags & 4) != 0,
                    positionMs, failed, errorMessage);
        }
    }

    private static byte[] trim(final ByteBuffer buffer) {
        final byte[] bytes = new byte[buffer.position()];
        System.arraycopy(buffer.array(), 0, bytes, 0, bytes.length);
        return bytes;
    }
}
