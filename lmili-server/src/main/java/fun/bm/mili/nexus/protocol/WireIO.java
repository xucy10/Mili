package fun.bm.mili.nexus.protocol;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * 协议字节读写原语 —— 纯 {@link ByteBuffer} 包装，不引入任何序列化框架。
 *
 * <p>所有长度字段都是显式的、有上限的，读取时先验证剩余长度再分配数组，
 * 避免恶意/损坏帧触发超大分配。
 */
public final class WireIO {

    /** UTF 字符串最大字符数（握手串、错误消息都远小于此）。 */
    public static final int MAX_STRING_CHARS = 256;

    private WireIO() {
    }

    /** 写入一个受长度前缀约束的 UTF-8 字符串。 */
    public static void writeUtf(final ByteBuffer buffer, final String value, final int maxChars) {
        if (value == null) {
            throw new ProtocolException("null string");
        }
        if (value.length() > maxChars) {
            throw new ProtocolException("string too long: " + value.length() + " > " + maxChars);
        }
        final byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 0xFFFF) {
            throw new ProtocolException("encoded string too long");
        }
        buffer.putShort((short) bytes.length);
        buffer.put(bytes);
    }

    /**
     * 读取一个受长度前缀约束的 UTF-8 字符串。
     *
     * @throws ProtocolException 长度越界或剩余字节不足
     */
    public static String readUtf(final ByteBuffer buffer, final int maxChars) {
        if (buffer.remaining() < 2) {
            throw new ProtocolException("missing string length");
        }
        final int length = buffer.getShort() & 0xFFFF;
        if (length > buffer.remaining()) {
            throw new ProtocolException("string length exceeds remaining bytes: " + length);
        }
        final byte[] bytes = new byte[length];
        buffer.get(bytes);
        final String value = new String(bytes, StandardCharsets.UTF_8);
        if (value.length() > maxChars) {
            throw new ProtocolException("string exceeds max chars: " + value.length() + " > " + maxChars);
        }
        return value;
    }

    /** 读取定长字节数组；长度必须精确匹配 {@code length}。 */
    public static byte[] readBytes(final ByteBuffer buffer, final int length) {
        if (length < 0 || length > buffer.remaining()) {
            throw new ProtocolException("invalid byte array length: " + length);
        }
        final byte[] bytes = new byte[length];
        buffer.get(bytes);
        return bytes;
    }

    /** 读取无符号 short。 */
    public static int readUnsignedShort(final ByteBuffer buffer) {
        if (buffer.remaining() < 2) {
            throw new ProtocolException("missing unsigned short");
        }
        return buffer.getShort() & 0xFFFF;
    }
}
