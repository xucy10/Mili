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
    /** 客户端周期上报的玩家位置（方块坐标 float x3），用于服务端行为预测驱动预取。 */
    CHUNK_POSITION(0x24),

    // ── 媒体播放控制 ─────────────────────────────────────────
    MEDIA_PLAY(0x30),
    MEDIA_STOP(0x31),
    MEDIA_PAUSE(0x32),
    MEDIA_RESUME(0x33),
    MEDIA_VOLUME(0x34),
    MEDIA_LOOP(0x35),
    MEDIA_SEEK(0x36),
    MEDIA_FEEDBACK(0x37),
    MEDIA_STATE(0x38),

    // ── 客户端事件通道（客户端 → 服务端） ─────────────────────
    CLIENT_EVENT(0x40),

    // ── 事件回执（服务端 → 客户端） ───────────────────────────
    EVENT_RECEIPT(0x42),

    // ── 服务端通知（服务端 → 客户端） ─────────────────────────
    SERVER_NOTIFY(0x41),

    // ── 资源包协同 ───────────────────────────────────────────
    /** 服务端下发资源包描述符（url/sha1/是否必需）。 */
    RESOURCE_PACK_PUSH(0x50),
    /** 客户端下载进度（stage + 已下载字节）。 */
    RESOURCE_PACK_PROGRESS(0x51),
    /** 客户端最终结果（成功/失败/拒绝）。 */
    RESOURCE_PACK_RESULT(0x52),

    // ── 通用透传（双向，方向由发送方决定） ───────────────────
    PASSTHROUGH(0x60),

    // ── 内容注册表 / 渲染协作 ───────────────────────────────
    /** 服务端下发权威内容登记增量（kind/id/displayName），用于客户端建立自定义内容身份表。 */
    REGISTRY_DELTA(0x70),
    /** 服务端请求客户端预加载指定内容（模型/纹理等静态资源），降低首次渲染开销。 */
    RENDER_PRELOAD(0x71),
    /** 客户端回执：预加载结果（成功/失败）。 */
    RENDER_ACK(0x72);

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
