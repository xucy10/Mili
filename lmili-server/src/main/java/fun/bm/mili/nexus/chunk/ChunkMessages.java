package fun.bm.mili.nexus.chunk;

import fun.bm.mili.chunk.ChunkKey;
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
 *
 * <h3>ChunkPosition（客户端 → 服务端，周期位置上报）</h3>
 * <pre>float posX | float posY | float posZ</pre>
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

    /**
     * 玩家位置上报（客户端周期发送）。
     *
     * <p>只承载水平/垂直坐标，不含速度与视角；服务端自行从连续上报差分估算速度，
     * 并与本地权威位置交叉校验（偏差过大时回退到本地数据）。
     */
    public record ChunkPosition(float posX, float posY, float posZ) {

        public byte[] encode() {
            final ByteBuffer buffer = ByteBuffer.allocate(12);
            buffer.putFloat(this.posX);
            buffer.putFloat(this.posY);
            buffer.putFloat(this.posZ);
            return buffer.array();
        }

        public static ChunkPosition decode(final byte[] data) {
            if (data == null || data.length < 12) {
                throw new ProtocolException("chunk position too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            return new ChunkPosition(buffer.getFloat(), buffer.getFloat(), buffer.getFloat());
        }

        /** 非有限值（NaN/无穷）视为非法上报。 */
        public boolean valid() {
            return Float.isFinite(this.posX) && Float.isFinite(this.posY) && Float.isFinite(this.posZ);
        }
    }
}
