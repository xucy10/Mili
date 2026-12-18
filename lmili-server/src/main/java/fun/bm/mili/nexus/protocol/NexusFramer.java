package fun.bm.mili.nexus.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * Nexus 帧编码器/解码器 —— 负责分片、重组、CRC 校验与协议版本检查。
 *
 * <h3>帧布局（大端）</h3>
 * <pre>
 * offset  size  field
 * 0       4     magic = 'N','X','S',0x01
 * 4       1     protocol version
 * 5       1     wire type id
 * 6       2     flags (bit0 = fragmented)
 * 8       4     sequence id（同一逻辑消息的所有分片共享）
 * 12      4     fragment index（0 起）
 * 16      2     fragment total
 * 18      4     payload length（不含头与 CRC）
 * 22      N     payload
 * 22+N    4     CRC32(header + payload)
 * </pre>
 *
 * <p><b>线程模型</b>：每个会话独享一个 framer。解码（网络线程）与 {@link #clear()}
 * （连接退出监听器/定时任务，可能是任意线程）可能并发，因此涉及 {@code partials}
 * 的读写入口均加了内部同步；{@link #encode} 不触碰重组状态，无需同步。
     * （Mili start - fix：S-23 —— 此前 decode 与 clear 可并发访问 partials。）
 */
public final class NexusFramer {

    /** 帧头固定长度（payload 之前）。 */
    public static final int HEADER_SIZE = 22;

    /** 分片标志位。 */
    public static final short FLAG_FRAGMENTED = 0x0001;

    /** 解码结果种类。 */
    public enum DecodeKind {
        /** 得到完整逻辑消息。 */
        COMPLETE,
        /** 这是一个分片，等待其余分片。 */
        PENDING,
        /** 帧非法；{@link Decoded#error()} 说明原因。 */
        ERROR
    }

    /** 解码结果。 */
    public record Decoded(DecodeKind kind, WireType type, int sequenceId, byte[] payload, String error) {

        static Decoded complete(final WireType type, final int sequenceId, final byte[] payload) {
            return new Decoded(DecodeKind.COMPLETE, type, sequenceId, payload, null);
        }

        static Decoded pending() {
            return new Decoded(DecodeKind.PENDING, null, -1, null, null);
        }

        static Decoded error(final String error) {
            return new Decoded(DecodeKind.ERROR, null, -1, null, error);
        }

        public boolean isComplete() {
            return this.kind == DecodeKind.COMPLETE;
        }

        public boolean isError() {
            return this.kind == DecodeKind.ERROR;
        }
    }

    private final int maxFramePayload;
    private final int maxFragments;
    private final int maxReassembled;
    private final long fragmentTimeoutMs;
    private final Map<Integer, Partial> partials = new LinkedHashMap<>();
    private long incompleteHighWater;

    public NexusFramer() {
        this(NexusProtocol.MAX_FRAME_PAYLOAD, NexusProtocol.MAX_FRAGMENTS,
                NexusProtocol.MAX_REASSEMBLED_BYTES, NexusProtocol.FRAGMENT_TIMEOUT_MS);
    }

    public NexusFramer(final int maxFramePayload, final int maxFragments,
                       final int maxReassembled, final long fragmentTimeoutMs) {
        if (maxFramePayload <= 0 || maxFramePayload > 1_048_576) {
            throw new IllegalArgumentException("maxFramePayload out of range");
        }
        if (maxFragments <= 0 || maxFragments > 65535) {
            throw new IllegalArgumentException("maxFragments out of range");
        }
        if (maxReassembled < maxFramePayload) {
            throw new IllegalArgumentException("maxReassembled must be >= maxFramePayload");
        }
        if (fragmentTimeoutMs <= 0L) {
            throw new IllegalArgumentException("fragmentTimeoutMs must be positive");
        }
        this.maxFramePayload = maxFramePayload;
        this.maxFragments = maxFragments;
        this.maxReassembled = maxReassembled;
        this.fragmentTimeoutMs = fragmentTimeoutMs;
    }

    /**
     * 编码一个逻辑消息为 1..N 个帧。
     *
     * @throws ProtocolException 载荷超出可分片上限
     */
    public List<byte[]> encode(final WireType type, final int sequenceId, final byte[] payload) {
        if (type == null) {
            throw new ProtocolException("wire type is null");
        }
        if (payload == null) {
            throw new ProtocolException("payload is null");
        }
        final int total = Math.max(1, (payload.length + this.maxFramePayload - 1) / this.maxFramePayload);
        if (total > this.maxFragments) {
            throw new ProtocolException("payload requires " + total + " fragments (limit " + this.maxFragments + ")");
        }
        final short flags = total > 1 ? FLAG_FRAGMENTED : 0;
        final List<byte[]> frames = new ArrayList<>(total);
        for (int index = 0; index < total; index++) {
            final int offset = index * this.maxFramePayload;
            final int length = payload.length == 0 ? 0 : Math.min(this.maxFramePayload, payload.length - offset);
            final ByteBuffer header = ByteBuffer.allocate(HEADER_SIZE);
            header.putInt(NexusProtocol.MAGIC);
            header.put((byte) NexusProtocol.PROTOCOL_VERSION);
            header.put((byte) type.id());
            header.putShort(flags);
            header.putInt(sequenceId);
            header.putInt(index);
            header.putShort((short) total);
            header.putInt(length);

            final byte[] frame = new byte[HEADER_SIZE + length + 4];
            System.arraycopy(header.array(), 0, frame, 0, HEADER_SIZE);
            if (length > 0) {
                System.arraycopy(payload, offset, frame, HEADER_SIZE, length);
            }
            final CRC32 crc = new CRC32();
            crc.update(frame, 0, HEADER_SIZE + length);
            ByteBuffer.wrap(frame, HEADER_SIZE + length, 4).putInt((int) crc.getValue());
            frames.add(frame);
        }
        return frames;
    }

    /**
     * 解码一帧。分片消息在收齐前返回 {@link DecodeKind#PENDING}，
     * 收齐后返回 {@link DecodeKind#COMPLETE} 并携带完整载荷。
     */
    public synchronized Decoded decode(final byte[] raw) {
        if (raw == null || raw.length < HEADER_SIZE + 4) {
            return Decoded.error("frame shorter than header+crc");
        }
        if (raw.length > HEADER_SIZE + this.maxFramePayload + 4) {
            return Decoded.error("frame exceeds max payload size");
        }
        final ByteBuffer buffer = ByteBuffer.wrap(raw);
        final int magic = buffer.getInt();
        if (magic != NexusProtocol.MAGIC) {
            return Decoded.error("bad magic");
        }
        final int version = buffer.get() & 0xFF;
        if (version != NexusProtocol.PROTOCOL_VERSION) {
            return Decoded.error("protocol version mismatch: " + version);
        }
        final int typeId = buffer.get() & 0xFF;
        final WireType type = WireType.byId(typeId);
        if (type == null) {
            return Decoded.error("unknown wire type: " + typeId);
        }
        final int flags = buffer.getShort() & 0xFFFF;
        final int sequenceId = buffer.getInt();
        final int fragmentIndex = buffer.getInt();
        final int fragmentTotal = buffer.getShort() & 0xFFFF;
        final int payloadLength = buffer.getInt();

        if (fragmentIndex < 0 || fragmentTotal <= 0 || fragmentIndex >= fragmentTotal) {
            return Decoded.error("bad fragment coordinates");
        }
        final boolean fragmented = (flags & FLAG_FRAGMENTED) != 0;
        if (fragmented) {
            if (fragmentTotal < 2) {
                return Decoded.error("fragmented flag set but total < 2");
            }
            if (fragmentTotal > this.maxFragments) {
                return Decoded.error("fragment total exceeds limit: " + fragmentTotal);
            }
        } else if (fragmentTotal != 1 || fragmentIndex != 0) {
            return Decoded.error("unfragmented frame must have total=1,index=0");
        }
        if (payloadLength != raw.length - HEADER_SIZE - 4) {
            return Decoded.error("payload length does not match frame size");
        }
        if (payloadLength > this.maxFramePayload) {
            return Decoded.error("frame payload exceeds limit: " + payloadLength);
        }
        final CRC32 crc = new CRC32();
        crc.update(raw, 0, raw.length - 4);
        final int actualCrc = ByteBuffer.wrap(raw, raw.length - 4, 4).getInt();
        if ((int) crc.getValue() != actualCrc) {
            return Decoded.error("crc mismatch");
        }
        final byte[] chunk = new byte[payloadLength];
        buffer.get(chunk);

        if (!fragmented) {
            return Decoded.complete(type, sequenceId, chunk);
        }
        return assemble(type, sequenceId, fragmentIndex, fragmentTotal, chunk);
    }

    private Decoded assemble(final WireType type, final int sequenceId,
                             final int fragmentIndex, final int fragmentTotal,
                             final byte[] chunk) {
        final long now = System.currentTimeMillis();
        pruneExpired(now);
        Partial partial = this.partials.get(sequenceId);
        if (partial == null) {
            if (this.partials.size() >= NexusProtocol.MAX_INCOMPLETE_PARTIALS) {
                evictOldest(now);
            }
            partial = new Partial(type, sequenceId, fragmentTotal, now);
            this.partials.put(sequenceId, partial);
            if (this.partials.size() > this.incompleteHighWater) {
                this.incompleteHighWater = this.partials.size();
            }
        }
        if (partial.fragmentTotal != fragmentTotal) {
            return Decoded.error("fragment total changed mid-message");
        }
        if (partial.type != type) {
            return Decoded.error("fragment wire type changed mid-message");
        }
        if (partial.parts[fragmentIndex] != null) {
            return Decoded.error("duplicate fragment index " + fragmentIndex);
        }
        partial.parts[fragmentIndex] = chunk;
        partial.lastUpdateAt = now;

        int assembled = 0;
        for (final byte[] part : partial.parts) {
            if (part == null) {
                return Decoded.pending();
            }
            assembled += part.length;
        }
        if (assembled > this.maxReassembled) {
            this.partials.remove(sequenceId);
            return Decoded.error("reassembled message exceeds limit: " + assembled);
        }
        final byte[] whole = new byte[assembled];
        int cursor = 0;
        for (final byte[] part : partial.parts) {
            System.arraycopy(part, 0, whole, cursor, part.length);
            cursor += part.length;
        }
        this.partials.remove(sequenceId);
        return Decoded.complete(type, sequenceId, whole);
    }

    private void pruneExpired(final long now) {
        final Iterator<Map.Entry<Integer, Partial>> iterator = this.partials.entrySet().iterator();
        while (iterator.hasNext()) {
            final Partial partial = iterator.next().getValue();
            if (now - partial.createdAt >= this.fragmentTimeoutMs) {
                iterator.remove();
            }
        }
    }

    private void evictOldest(final long now) {
        final Iterator<Map.Entry<Integer, Partial>> iterator = this.partials.entrySet().iterator();
        if (iterator.hasNext()) {
            iterator.next();
            iterator.remove();
        }
    }

    /** 当前未完成重组数量。 */
    public synchronized int incompleteCount() {
        return this.partials.size();
    }

    /** 历史未完成重组峰值（诊断用）。 */
    public synchronized long incompleteHighWater() {
        return this.incompleteHighWater;
    }

    /** 清空所有未完成重组（会话结束时调用；与 decode 互斥）。 */
    public synchronized void clear() {
        this.partials.clear();
    }

    private static final class Partial {
        private final WireType type;
        private final int sequenceId;
        private final int fragmentTotal;
        private final byte[][] parts;
        private final long createdAt;
        private long lastUpdateAt;

        private Partial(final WireType type, final int sequenceId, final int fragmentTotal, final long createdAt) {
            this.type = type;
            this.sequenceId = sequenceId;
            this.fragmentTotal = fragmentTotal;
            this.parts = new byte[fragmentTotal][];
            this.createdAt = createdAt;
            this.lastUpdateAt = createdAt;
        }
    }
}
