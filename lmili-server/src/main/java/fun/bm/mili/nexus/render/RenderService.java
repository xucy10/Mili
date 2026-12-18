package fun.bm.mili.nexus.render;

import com.mojang.logging.LogUtils;
import fun.bm.mili.api.Mili;
import fun.bm.mili.api.content.ContentDescriptor;
import fun.bm.mili.api.content.ContentKind;
import fun.bm.mili.config.modules.nexus.NexusConfig;
import fun.bm.mili.nexus.protocol.CapabilitySet;
import fun.bm.mili.nexus.protocol.HandshakeMessages;
import fun.bm.mili.nexus.protocol.WireType;
import fun.bm.mili.nexus.server.NexusManager;
import fun.bm.mili.nexus.server.NexusSession;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * 渲染协作服务 —— 把权威内容登记表下发给客户端 mod，并请求预加载以降低首次渲染开销。
 *
 * <p><b>为什么需要注册表下发</b>：像 CraftEngine 自定义物品这类新增内容，客户端 mod
 * （jera/玉 等）如果拿不到权威命名空间身份，就只能靠启发式把未知方块/物品映射到原版，
 * 从而出现「自定义物品被识别成绊线钩」之类的误判。服务端把 {@code kind + id} 表推给
 * 客户端后，客户端即可按 kind 区分语义，不再依赖启发式。</p>
 *
 * <p><b>默认关闭</b>：{@link NexusConfig#renderEnabled} 默认为 {@code false}；关闭时本服务
 * 不发送任何帧、不影响其它 Nexus 服务，也不产生额外开销。</p>
 *
 * <p><b>发送时机</b>：握手成功且双方都声明了 {@link CapabilitySet#RENDER} 时下发一次全量
 * 注册表（{@code REGISTRY_DELTA}），随后对条目 id 发一次 {@code RENDER_PRELOAD}；客户端
 * 完成后回执 {@code RENDER_ACK}。注册表在会话期间的变更可通过 {@link #pushRegistry} 主动刷新。</p>
 */
public final class RenderService {

    private static final Logger LOGGER = LogUtils.getLogger();

    private final NexusManager manager;
    private final LongAdder registryPushes = new LongAdder();
    private final LongAdder preloadRequests = new LongAdder();
    private final LongAdder ackOk = new LongAdder();
    private final LongAdder ackFailed = new LongAdder();
    private final LongAdder ackUnsupported = new LongAdder();
    /** 注册表版本：每次下发前自增，客户端据此丢弃过期响应。 */
    private final AtomicInteger registryRevision = new AtomicInteger(1);
    /** 每会话最近一次下发版本，仅用于诊断。 */
    private final ConcurrentHashMap<UUID, Integer> lastRevision = new ConcurrentHashMap<>();

    public RenderService(final NexusManager manager) {
        this.manager = manager;
    }

    public boolean isRunning() {
        return this.manager != null && this.manager.isEnabled();
    }

    /** 模块级开关 + 运行态同时满足才工作。 */
    public boolean enabled() {
        return isRunning() && NexusConfig.renderEnabled;
    }

    /**
     * 握手成功后调用：双方都具备渲染能力时下发注册表并请求预加载。
     */
    public void onHandshake(final NexusSession session) {
        if (!enabled() || session == null || !session.isHandshaked()) {
            return;
        }
        if (!session.hasCapability(CapabilitySet.RENDER)) {
            return;
        }
        pushRegistry(session);
    }

    /**
     * 向指定会话下发当前权威内容登记表，并对其中 id 请求预加载。
     *
     * <p>重复调用是安全的：版本号单调递增，客户端按版本覆盖本地表。</p>
     */
    public void pushRegistry(final NexusSession session) {
        if (!enabled() || session == null || !session.isHandshaked()
                || !session.hasCapability(CapabilitySet.RENDER)) {
            return;
        }
        final Collection<ContentDescriptor> descriptors = Mili.contentRegistry().entries();
        final List<RenderMessages.ContentEntry> entries = new ArrayList<>(descriptors.size());
        for (final ContentDescriptor descriptor : descriptors) {
            entries.add(new RenderMessages.ContentEntry(
                    kindOrdinal(descriptor.kind()), descriptor.id(), descriptor.displayName()));
        }
        final int revision = this.registryRevision.getAndIncrement();
        if (!session.send(WireType.REGISTRY_DELTA,
                new RenderMessages.RegistryDelta(revision, entries).encode())) {
            LOGGER.warn("[Nexus][Render] registry delta dropped (outbound backpressure) for {}",
                    session.playerName());
            return;
        }
        this.registryPushes.increment();
        this.lastRevision.put(session.playerId(), revision);

        final int maxIds = Math.max(1, NexusConfig.renderPreloadMaxIds);
        final List<String> ids = new ArrayList<>(Math.min(entries.size(), maxIds));
        for (int i = 0; i < entries.size() && ids.size() < maxIds; i++) {
            ids.add(entries.get(i).id());
        }
        if (ids.isEmpty()) {
            return;
        }
        if (!session.send(WireType.RENDER_PRELOAD,
                new RenderMessages.RenderPreload(revision, ids).encode())) {
            LOGGER.debug("[Nexus][Render] preload request dropped for {}", session.playerName());
            return;
        }
        this.preloadRequests.increment();
        LOGGER.debug("[Nexus][Render] pushed {} content entr(ies) (revision={}, preload={}) to {}",
                entries.size(), revision, ids.size(), session.playerName());
    }

    /** 处理客户端预加载回执。 */
    public void handleAck(final NexusSession sender, final byte[] payload) {
        if (!enabled()) {
            sender.sendError(HandshakeMessages.ErrorCode.FORBIDDEN, "render collaboration disabled");
            return;
        }
        if (!sender.hasCapability(CapabilitySet.RENDER)) {
            sender.sendError(HandshakeMessages.ErrorCode.FORBIDDEN,
                    "render capability not negotiated");
            return;
        }
        final RenderMessages.RenderAck ack;
        try {
            ack = RenderMessages.RenderAck.decode(payload);
        } catch (final Throwable t) {
            sender.sendError(HandshakeMessages.ErrorCode.INVALID_REQUEST, "bad render ack");
            return;
        }
        switch (ack.status()) {
            case RenderMessages.Status.OK -> {
                this.ackOk.increment();
                LOGGER.debug("[Nexus][Render] ack OK revision={} from {}",
                        ack.revision(), sender.playerName());
            }
            case RenderMessages.Status.FAILED -> {
                this.ackFailed.increment();
                LOGGER.info("[Nexus][Render] ack FAILED revision={} message='{}' from {}",
                        ack.revision(), ack.message(), sender.playerName());
            }
            case RenderMessages.Status.UNSUPPORTED -> {
                this.ackUnsupported.increment();
                LOGGER.info("[Nexus][Render] ack UNSUPPORTED revision={} from {} "
                                + "(client cannot render this content path)",
                        ack.revision(), sender.playerName());
            }
            default -> LOGGER.debug("[Nexus][Render] unknown ack status {} from {}",
                    ack.status(), sender.playerName());
        }
    }

    /** 会话结束时清理该玩家的诊断状态。 */
    public void clearSession(final UUID playerId) {
        if (playerId != null) {
            this.lastRevision.remove(playerId);
        }
    }

    public void shutdown() {
        this.lastRevision.clear();
    }

    public String diagnostics() {
        return String.format("pushes=%d preloads=%d ackOk=%d ackFailed=%d ackUnsupported=%d",
                this.registryPushes.sum(), this.preloadRequests.sum(),
                this.ackOk.sum(), this.ackFailed.sum(), this.ackUnsupported.sum());
    }

    private static byte kindOrdinal(final ContentKind kind) {
        if (kind == null) {
            throw new IllegalArgumentException("content kind must not be null");
        }
        return switch (kind) {
            case BLOCK -> 0;
            case ITEM -> 1;
            case BLOCK_ENTITY -> 2;
        };
    }
}
