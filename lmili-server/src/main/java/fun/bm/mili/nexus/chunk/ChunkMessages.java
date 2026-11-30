package fun.bm.mili.nexus.chunk;

import fun.bm.mili.nexus.protocol.ProtocolException;

import java.nio.ByteBuffer;

/**
 * 区块智能消息编解码。
 *
 * <h3>ChunkSubscribe（客户端 → 服务端）</h3>
 * <pre>byte enable | int radiusChunks | int lookaheadChunks</pre>
 *
 * <h3>ChunkAck（客户端 → 服务端，玩家在收到区块包后回执）</h3>
 * <pre>int chunkX | int chunkZ</pre>
 *
 * <h3>ChunkStateUpdate（服务端 → 客户端）</h3>
 * <pre>int requested | int generated | int acked | int pending | int predictedChunkX | int predictedChunkZ | byte hasPrediction</pre>
 */
public final class ChunkMessages {

    private ChunkMessages() {
    }

    /** 订阅请求。 */
    public record ChunkSubscribe(boolean enable, int radiusChunks, int lookaheadChunks) {

        public byte[] encode() {
            final ByteBuffer buffer = ByteBuffer.allocate(9);
            buffer.put((byte) (this.enable ? 1 : 0));
            buffer.putInt(this.radiusChunks);
            buffer.putInt(this.lookaheadChunks);
            return buffer.array();
        }

        public static ChunkSubscribe decode(final byte[] data) {
            if (data == null || data.length < 9) {
                throw new ProtocolException("chunk subscribe too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            final boolean enable = (buffer.get() & 0xFF) != 0;
            final int radius = buffer.getInt();
            final int lookahead = buffer.getInt();
            return new ChunkSubscribe(enable, radius, lookahead);
        }
    }

    /** 玩家已接收区块回执。 */
    public record ChunkAck(int chunkX, int chunkZ) {

        public byte[] encode() {
            final ByteBuffer buffer = ByteBuffer.allocate(8);
            buffer.putInt(this.chunkX);
            buffer.putInt(this.chunkZ);
            return buffer.array();
        }

        public static ChunkAck decode(final byte[] data) {
            if (data == null || data.length < 8) {
                throw new ProtocolException("chunk ack too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            return new ChunkAck(buffer.getInt(), buffer.getInt());
        }

        public long pack() {
            return ChunkKey.pack(this.chunkX, this.chunkZ);
        }
    }

    /** 服务端推送给客户端的状态更新。 */
    public record ChunkStateUpdate(int requested, int generated, int acked, int pending,
                                   int predictedChunkX, int predictedChunkZ, boolean hasPrediction) {

        public byte[] encode() {
            // 6 个 int + 1 个 byte = 25 字节；不是 21。
            final ByteBuffer buffer = ByteBuffer.allocate(25);
            buffer.putInt(this.requested);
            buffer.putInt(this.generated);
            buffer.putInt(this.acked);
            buffer.putInt(this.pending);
            buffer.putInt(this.predictedChunkX);
            buffer.putInt(this.predictedChunkZ);
            buffer.put((byte) (this.hasPrediction ? 1 : 0));
            return buffer.array();
        }

        public static ChunkStateUpdate decode(final byte[] data) {
            if (data == null || data.length < 25) {
                throw new ProtocolException("chunk state update too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            return new ChunkStateUpdate(buffer.getInt(), buffer.getInt(), buffer.getInt(),
                    buffer.getInt(), buffer.getInt(), buffer.getInt(), (buffer.get() & 0xFF) != 0);
        }
    }

    /** 区块 key 打包工具。 */
    public static final class ChunkKey {
        private ChunkKey() {
        }

        public static long pack(final int chunkX, final int chunkZ) {
            return ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
        }

        public static int unpackX(final long key) {
            return (int) (key >> 32);
        }

        public static int unpackZ(final long key) {
            return (int) key;
        }
    }
}
