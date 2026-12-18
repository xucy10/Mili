package fun.bm.mili.nexus.protocol;

import java.util.Collection;
import java.util.Collections;
import java.util.Objects;
import java.util.Set;

/**
 * 能力集合 —— 握手阶段双方声明各自支持的服务与传输特性。
 *
 * <p>协商规则：交集即生效。客户端声明了服务端不支持的能力不会导致握手失败
 * （只是该能力不可用）；客户端没有声明但服务端需要的能力，由服务端在
 * Welcome 中告知实际生效集合，客户端据此决定是否继续。
 *
 * <p>{@link #FRAGMENTATION} 只有在双方都声明时才允许发送多分片帧，
 * 否则逻辑消息会被发送端强制裁剪到单帧大小。
 */
public final class CapabilitySet {

    /** 共享计算服务。 */
    public static final long COMPUTE = 1L << 0;
    /** 区块需求预测与预取。 */
    public static final long CHUNK_INTELLIGENCE = 1L << 1;
    /** 媒体（音乐）播放控制。 */
    public static final long MEDIA = 1L << 2;
    /** 多分片帧。 */
    public static final long FRAGMENTATION = 1L << 3;
    /** 客户端事件通道（客户端 → 服务端结构化事件）。 */
    public static final long EVENT = 1L << 4;
    /** 服务端通知（服务端 → 客户端标题/动作栏等结构化呈现）。 */
    public static final long NOTIFY = 1L << 5;
    /** 资源包协同（下发描述符、进度与结果回执）。 */
    public static final long RESOURCE_PACK = 1L << 6;
    /** 通用透传（插件自定义 channel 的双向字节通道）。 */
    public static final long PASSTHROUGH = 1L << 7;
    /** 内容注册表下发与渲染协作（REGISTRY_DELTA / RENDER_PRELOAD / RENDER_ACK）。 */
    public static final long RENDER = 1L << 8;

    /** 全部已定义能力位。 */
    public static final long ALL_BITS = COMPUTE | CHUNK_INTELLIGENCE | MEDIA | FRAGMENTATION
            | EVENT | NOTIFY | RESOURCE_PACK | PASSTHROUGH | RENDER;

    private static final long KNOWN_MASK = ALL_BITS;

    private final long bits;

    private CapabilitySet(final long bits) {
        // 保留原始位：hasUnknownBits() 依赖未掩码的原始值；
        // 只有 ALL_BITS/KNOWN_MASK 覆盖的能力才参与服务语义。
        this.bits = bits;
    }

    public static CapabilitySet of(final long bits) {
        return new CapabilitySet(bits);
    }

    public static CapabilitySet none() {
        return new CapabilitySet(0L);
    }

    public static CapabilitySet all() {
        return new CapabilitySet(ALL_BITS);
    }

    public long bits() {
        return this.bits;
    }

    public boolean has(final long capabilityBit) {
        return (this.bits & capabilityBit) != 0L;
    }

    public boolean hasCompute() {
        return this.has(COMPUTE);
    }

    public boolean hasChunkIntelligence() {
        return this.has(CHUNK_INTELLIGENCE);
    }

    public boolean hasMedia() {
        return this.has(MEDIA);
    }

    public boolean hasFragmentation() {
        return this.has(FRAGMENTATION);
    }

    public boolean hasEvent() {
        return this.has(EVENT);
    }

    public boolean hasNotify() {
        return this.has(NOTIFY);
    }

    public boolean hasResourcePack() {
        return this.has(RESOURCE_PACK);
    }

    public boolean hasPassthrough() {
        return this.has(PASSTHROUGH);
    }

    public boolean hasRender() {
        return this.has(RENDER);
    }

    /** 是否包含 {@code required} 中的全部位。 */
    public boolean containsAll(final CapabilitySet required) {
        return (this.bits & required.bits) == required.bits;
    }

    /** 与另一集合求交集（协商结果）。 */
    public CapabilitySet intersect(final CapabilitySet other) {
        return new CapabilitySet(this.bits & other.bits);
    }

    /** 是否含有未知（未来版本定义的）位。 */
    public boolean hasUnknownBits() {
        return (this.bits & ~KNOWN_MASK) != 0L;
    }

    /**
     * 映射为握手 serviceMask：bit0=compute，bit1=chunk_intelligence，bit2=media，
     * bit3=event，bit4=notify，bit5=resource_pack，bit6=passthrough，bit7=render。
     * 该掩码与能力位分离，仅为旧客户端提供粗粒度服务可见性提示。
     */
    public int toServiceMask() {
        int mask = 0;
        if (this.hasCompute()) {
            mask |= 1;
        }
        if (this.hasChunkIntelligence()) {
            mask |= 2;
        }
        if (this.hasMedia()) {
            mask |= 4;
        }
        if (this.hasEvent()) {
            mask |= 8;
        }
        if (this.hasNotify()) {
            mask |= 16;
        }
        if (this.hasResourcePack()) {
            mask |= 32;
        }
        if (this.hasPassthrough()) {
            mask |= 64;
        }
        if (this.hasRender()) {
            mask |= 128;
        }
        return mask;
    }

    public Set<String> toTokenSet() {
        final Set<String> tokens = new java.util.HashSet<>();
        for (final Token token : Token.values()) {
            if ((this.bits & token.bit) != 0L) {
                tokens.add(token.name().toLowerCase(java.util.Locale.ROOT));
            }
        }
        return Collections.unmodifiableSet(tokens);
    }

    @Override
    public boolean equals(final Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof CapabilitySet other)) {
            return false;
        }
        return this.bits == other.bits;
    }

    @Override
    public int hashCode() {
        return Objects.hash(this.bits);
    }

    @Override
    public String toString() {
        return "CapabilitySet" + toTokenSet();
    }

    /** 能力名枚举，用于日志与诊断（顺序即协议文档顺序）。 */
    public enum Token {
        COMPUTE(CapabilitySet.COMPUTE),
        CHUNK_INTELLIGENCE(CapabilitySet.CHUNK_INTELLIGENCE),
        MEDIA(CapabilitySet.MEDIA),
        FRAGMENTATION(CapabilitySet.FRAGMENTATION),
        EVENT(CapabilitySet.EVENT),
        NOTIFY(CapabilitySet.NOTIFY),
        RESOURCE_PACK(CapabilitySet.RESOURCE_PACK),
        PASSTHROUGH(CapabilitySet.PASSTHROUGH),
        RENDER(CapabilitySet.RENDER);

        private final long bit;

        Token(final long bit) {
            this.bit = bit;
        }

        public long bit() {
            return this.bit;
        }

        public static Collection<Token> valuesCollection() {
            return Collections.unmodifiableList(java.util.List.of(values()));
        }
    }
}
