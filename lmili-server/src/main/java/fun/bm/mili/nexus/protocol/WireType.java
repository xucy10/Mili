package fun.bm.mili.nexus.protocol;

/**
 * Nexus 线类型 —— 每个值对应一种帧语义，id 一旦发布不可复用。
 *
 * <p>未知 id 一律视为协议错误（拒绝该帧并记录），不做前向兼容猜测，
 * 以保证 Exact Protocol Lock：旧客户端遇到新类型只会在握手阶段被拒绝，
 * 而不是在解析期读到错误语义。
 */
public enum WireType {

    // ── 控制面 ──────────────────────────────────────────────
    HELLO(0x01),
    WELCOME(0x02),
    ERROR(0x03),
    PING(0x04),
    PONG(0x05),

    // ── 共享计算服务 ─────────────────────────────────────────
    COMPUTE_SUBMIT(0x10),
    COMPUTE_RESULT(0x11),
    COMPUTE_CANCEL(0x12),

    // ── 区块需求预测 / 状态追踪 ──────────────────────────────
    CHUNK_SUBSCRIBE(0x20),
    CHUNK_PREDICT_QUERY(0x21),
    CHUNK_STATE_UPDATE(0x22),
    CHUNK_ACK(0x23),

    // ── 媒体播放控制 ─────────────────────────────────────────
    MEDIA_PLAY(0x30),
    MEDIA_STOP(0x31),
    MEDIA_PAUSE(0x32),
    MEDIA_RESUME(0x33),
    MEDIA_VOLUME(0x34),
    MEDIA_LOOP(0x35),
    MEDIA_SEEK(0x36),
    MEDIA_FEEDBACK(0x37),
    MEDIA_STATE(0x38);

    private final int id;

    WireType(final int id) {
        this.id = id;
    }

    public int id() {
        return this.id;
    }

    /** 按 id 查找；未发布 id 返回 {@code null}（调用方必须拒绝而非默认放行）。 */
    public static WireType byId(final int id) {
        for (final WireType type : values()) {
            if (type.id == id) {
                return type;
            }
        }
        return null;
    }

    /** 是否属于可广播给其它会话的媒体控制类型。 */
    public boolean isMediaControl() {
        return this == MEDIA_PLAY || this == MEDIA_STOP || this == MEDIA_PAUSE
                || this == MEDIA_RESUME || this == MEDIA_VOLUME
                || this == MEDIA_LOOP || this == MEDIA_SEEK;
    }
}
