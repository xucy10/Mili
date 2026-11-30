package fun.bm.mili.nexus.protocol;

import net.minecraft.resources.Identifier;

/**
 * Nexus 协议常量 —— 服务端与客户端 Mod 之间的唯一权威版本来源。
 *
 * <p>频道标识固定为 {@code lmili:nexus}，通过原版 {@code custom_payload}
 * （{@link net.minecraft.network.protocol.common.custom.DiscardedPayload}）承载，
 * 不注册任何 Paper 插件消息通道、不修改原版协议注册表。
 *
 * <p><b>兼容性策略</b>：Exact Protocol Lock。客户端与服务端的
 * {@link #PROTOCOL_MAJOR} 必须完全相等；{@link #PROTOCOL_MINOR} 仅用于诊断与特性提示。
 * 主版本不匹配返回 Welcome status=REJECT，不降级、不猜测字段布局。
 * 线格式的 version 字节承载主版本（历史原因保留 {@link #PROTOCOL_VERSION} 别名）。
 */
public final class NexusProtocol {

    /** 自定义负载频道标识。 */
    public static final String CHANNEL_ID = "lmili:nexus";

    /** 协议主版本（帧布局或消息语义不兼容变更时 +1）。 */
    public static final int PROTOCOL_MAJOR = 2;

    /** 协议次版本（兼容的增量字段/任务扩展时 +1，主版本不变）。 */
    public static final int PROTOCOL_MINOR = 0;

    /** 线格式 version 字节所用的主版本（别名，等价于 {@link #PROTOCOL_MAJOR}）。 */
    public static final int PROTOCOL_VERSION = PROTOCOL_MAJOR;

    /** 帧魔数：{@code 'N','X','S',0x01}。 */
    public static final int MAGIC = 0x4E585301;

    /** 单帧最大载荷（服务端入站上限 32767 之内留出余量）。 */
    public static final int MAX_FRAME_PAYLOAD = 16 * 1024;

    /** 单个逻辑消息允许的最大分片数。 */
    public static final int MAX_FRAGMENTS = 64;

    /** 重组后逻辑消息的最大字节数（256 KiB，远低于原版出站上限 1 MiB）。 */
    public static final int MAX_REASSEMBLED_BYTES = 256 * 1024;

    /** 未完成分片重组的最长存活时间（毫秒）。 */
    public static final long FRAGMENT_TIMEOUT_MS = 30_000L;

    /** 同时保留的未完成重组会话上限。 */
    public static final int MAX_INCOMPLETE_PARTIALS = 128;

    /** 服务端支持的全部能力位（见 {@link CapabilitySet}）。 */
    public static final long SERVER_CAPABILITIES = CapabilitySet.ALL_BITS;

    /** 服务端实现版本串（用于诊断与 Welcome 回显）。 */
    public static final String SERVER_IMPLEMENTATION = "lmili-nexus/26.2-R0.1";

    /** 频道 {@link Identifier} 单例（{@link Identifier} 不可变，可安全共享）。 */
    public static final Identifier CHANNEL_IDENTIFIER = Identifier.parse(CHANNEL_ID);

    /**
     * 判断对端声明的主/次版本是否可与本会话兼容。
     *
     * <p>主版本不等即拒绝（Exact Lock）；次版本不参与拒绝，只用于日志与诊断。
     * 该方法不触碰 MC 类型，便于单元测试锁定版本策略。
     */
    public static boolean isCompatibleVersion(final int major, final int minor) {
        return major == PROTOCOL_MAJOR;
    }

    /**
     * 未握手状态下仍允许处理的线类型：HELLO（握手本身）与 PING（探活）。
     * 其余类型在未握手时必须被拒绝，测试可直接锁定该白名单。
     */
    public static boolean isAllowedBeforeHandshake(final WireType type) {
        return type == WireType.HELLO || type == WireType.PING;
    }

    private NexusProtocol() {
    }

    /** 解析频道 {@link Identifier}（每次调用产生新对象，仅用于比较）。 */
    public static Identifier channelIdentifier() {
        return Identifier.parse(CHANNEL_ID);
    }

    /** 判断给定 {@link Identifier} 是否为 Nexus 频道。 */
    public static boolean isNexusChannel(final Identifier id) {
        return id != null && CHANNEL_ID.equals(id.toString());
    }
}
