package fun.bm.mili.nexus.protocol;

/**
 * Nexus 协议解码/校验失败异常。
 *
 * <p>该类只表达“这一帧无法被安全解析”，从不表示连接级错误；
 * 调用方应丢弃当前帧并计数，而不是断开连接（除非达到阈值）。
 */
public final class ProtocolException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ProtocolException(final String message) {
        super(message);
    }

    public ProtocolException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
