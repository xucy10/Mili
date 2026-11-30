package fun.bm.mili.nexus.compute;

import fun.bm.mili.nexus.protocol.ProtocolException;
import fun.bm.mili.nexus.protocol.WireIO;

import java.nio.ByteBuffer;

/**
 * 共享计算服务的强类型消息编解码。
 *
 * <h3>ComputeSubmit（客户端 → 服务端）</h3>
 * <pre>utf taskId | int worldVersion | byte visibility(0=self,1=global) | int inputLength | bytes input</pre>
 *
 * <h3>ComputeResult（服务端 → 客户端）</h3>
 * <pre>int status | int implVersion | byte flags(bit0=cached) | int resultLength | bytes result | utf message</pre>
 *
 * <h3>ComputeCancel（客户端 → 服务端）</h3>
 * <pre>int requestId</pre>
 */
public final class ComputeMessages {

    private ComputeMessages() {
    }

    /** 计算状态码。 */
    public static final class Status {
        public static final int OK = 0;
        public static final int ERROR = 1;
        public static final int BUSY = 2;
        public static final int TIMEOUT = 3;
        public static final int CANCELLED = 4;
        public static final int UNKNOWN_TASK = 5;
        public static final int INVALID_REQUEST = 6;
        public static final int FORBIDDEN = 7;

        private Status() {
        }
    }

    /** 计算请求。 */
    public record ComputeSubmit(String taskId, long worldVersion, boolean personal, byte[] input) {

        public byte[] encode() {
            final ByteBuffer buffer = ByteBuffer.allocate(8 + 64 + 256 * 1024);
            WireIO.writeUtf(buffer, this.taskId == null ? "" : this.taskId, 64);
            buffer.putInt((int) Math.max(0L, Math.min(Integer.MAX_VALUE, this.worldVersion)));
            buffer.put((byte) (this.personal ? 0 : 1));
            buffer.putInt(this.input == null ? 0 : this.input.length);
            if (this.input != null && this.input.length > 0) {
                buffer.put(this.input);
            }
            return trim(buffer);
        }

        public static ComputeSubmit decode(final byte[] data, final int maxInputBytes) {
            if (data == null || data.length < 9) {
                throw new ProtocolException("compute submit too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            final String taskId = WireIO.readUtf(buffer, 64);
            final long worldVersion = buffer.getInt() & 0xFFFFFFFFL;
            final boolean personal = (buffer.get() & 0xFF) == 0;
            final int inputLength = buffer.getInt();
            if (inputLength < 0 || inputLength > maxInputBytes) {
                throw new ProtocolException("compute input length out of range: " + inputLength);
            }
            final byte[] input = WireIO.readBytes(buffer, inputLength);
            return new ComputeSubmit(taskId, worldVersion, personal, input);
        }
    }

    /** 计算结果。 */
    public record ComputeResult(int status, int implVersion, boolean cached,
                                byte[] result, String message) {

        public static ComputeResult ok(final int implVersion, final byte[] result, final boolean cached) {
            return new ComputeResult(Status.OK, implVersion, cached, result, "");
        }

        public static ComputeResult failure(final int status, final String message) {
            return new ComputeResult(status, 0, false, null, message == null ? "" : message);
        }

        public byte[] encode() {
            final int resultLength = this.result == null ? 0 : this.result.length;
            final ByteBuffer buffer = ByteBuffer.allocate(10 + resultLength + 256);
            buffer.putInt(this.status);
            buffer.putInt(this.implVersion);
            buffer.put((byte) (this.cached ? 1 : 0));
            buffer.putInt(resultLength);
            if (resultLength > 0) {
                buffer.put(this.result);
            }
            WireIO.writeUtf(buffer, this.message == null ? "" : this.message, WireIO.MAX_STRING_CHARS);
            return trim(buffer);
        }

        public static ComputeResult decode(final byte[] data) {
            if (data == null || data.length < 10) {
                throw new ProtocolException("compute result too short");
            }
            final ByteBuffer buffer = ByteBuffer.wrap(data);
            final int status = buffer.getInt();
            final int implVersion = buffer.getInt();
            final boolean cached = (buffer.get() & 0xFF) != 0;
            final int resultLength = buffer.getInt();
            final byte[] result = resultLength == 0 ? null : WireIO.readBytes(buffer, resultLength);
            final String message = buffer.remaining() >= 2
                    ? WireIO.readUtf(buffer, WireIO.MAX_STRING_CHARS) : "";
            return new ComputeResult(status, implVersion, cached, result, message);
        }
    }

    /** 取消请求（当前实现为尽力而为：仍在队列中的任务会被丢弃）。 */
    public record ComputeCancel(int requestId) {

        public byte[] encode() {
            final ByteBuffer buffer = ByteBuffer.allocate(4);
            buffer.putInt(this.requestId);
            return buffer.array();
        }

        public static ComputeCancel decode(final byte[] data) {
            if (data == null || data.length < 4) {
                throw new ProtocolException("compute cancel too short");
            }
            return new ComputeCancel(ByteBuffer.wrap(data).getInt());
        }
    }

    private static byte[] trim(final ByteBuffer buffer) {
        final byte[] bytes = new byte[buffer.position()];
        System.arraycopy(buffer.array(), 0, bytes, 0, bytes.length);
        return bytes;
    }
}
