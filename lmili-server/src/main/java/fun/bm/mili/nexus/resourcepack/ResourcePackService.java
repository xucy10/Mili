package fun.bm.mili.nexus.resourcepack;

import com.mojang.logging.LogUtils;
import fun.bm.mili.config.modules.nexus.NexusConfig;
import fun.bm.mili.nexus.protocol.CapabilitySet;
import fun.bm.mili.nexus.protocol.HandshakeMessages;
import fun.bm.mili.nexus.protocol.WireType;
import fun.bm.mili.nexus.server.NexusManager;
import fun.bm.mili.nexus.server.NexusSession;
import org.slf4j.Logger;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 资源包协同服务 —— 服务端下发描述符、客户端回报进度与最终结果。
 *
 * <p><b>不重复造轮子</b>：本服务只通过 Nexus 通道携带资源包元数据与回执，
 * 实际下载仍由原版资源包流程（服务端 {@code server-resource-pack} / 客户端
 * 配置阶段）完成；它解决的是「插件自定义资源包的状态可见性与结果回调」，
 * 而不是接管原版下载器。
 */
public final class ResourcePackService {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 投递结果。 */
    public enum Outcome {
        /** 已下发给客户端。 */
        PUSHED,
        /** 目标会话不存在。 */
        NO_SESSION,
        /** 未协商资源包能力。 */
        CAPABILITY_MISSING,
        /** 服务/模块未启用。 */
        DISABLED,
        /** 该玩家的下发槽位已满。 */
        LIMIT_REACHED,
        /** 出站限流丢弃。 */
        DROPPED
    }

    /** 单个资源包的权威状态。 */
    public record PackState(String id, String url, String sha1, long sizeBytes, boolean required,
                            int stage, long bytesDownloaded, int result, String message,
                            long pushedAtMillis, long finishedAtMillis) {

        public boolean finished() {
            return this.result != -1 || this.stage == ResourcePackMessages.Stage.FAILED;
        }
    }

    /** 结果监听注册句柄。 */
    public static final class Listener implements AutoCloseable {
        private final ResourcePackService service;
        private final String packId;
        private final UUID targetPlayerId;
        private volatile boolean closed;

        private Listener(final ResourcePackService service, final String packId,
                         final UUID targetPlayerId) {
            this.service = service;
            this.packId = packId;
            this.targetPlayerId = targetPlayerId;
        }

        @Override
        public void close() {
            this.closed = true;
            this.service.removeListener(this);
        }
    }

    /**
     * Mili start - fix（S-26）：监听器必须携带目标玩家（可为 null = 任意玩家），
     * 否则玩家 A 的回执会触发为玩家 B 注册的回调。
     */
    private record CallbackEntry(UUID targetPlayerId, String packId, Object token,
                                 Consumer<ResourcePackMessages.ResourcePackResult> callback, Listener handle) {
    }

    private final NexusManager manager;
    private final ConcurrentHashMap<UUID, LinkedHashMap<String, PackState>> states = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<CallbackEntry>> listeners = new ConcurrentHashMap<>();
    private final LongAdder pushes = new LongAdder();
    private final LongAdder results = new LongAdder();
    private final LongAdder progressReports = new LongAdder();

    public ResourcePackService(final NexusManager manager) {
        this.manager = manager;
    }

    public boolean isRunning() {
        return this.manager != null && this.manager.isEnabled();
    }

    /**
     * 向玩家下发一个资源包描述符。
     *
     * <p>{@code id} 是调用方自定义的关联标识（用于后续结果回调），必须非空。
     */
    public Outcome push(final UUID playerId, final ResourcePackMessages.ResourcePackPush push) {
        if (!isRunning()) {
            return Outcome.DISABLED;
        }
        // Mili start - fix: 兑现模块级开关（改造前 resourcePackEnabled 无消费方）
        if (!NexusConfig.resourcePackEnabled) {
            return Outcome.DISABLED;
        }
        if (push == null || push.id() == null || push.id().isEmpty()
                || push.url() == null || push.url().isEmpty()) {
            throw new IllegalArgumentException("push id/url must not be empty");
        }
        final NexusSession session = this.manager.sessionFor(playerId);
        if (session == null || !session.isHandshaked()) {
            return Outcome.NO_SESSION;
        }
        if (!session.hasCapability(CapabilitySet.RESOURCE_PACK)) {
            return Outcome.CAPABILITY_MISSING;
        }
        final LinkedHashMap<String, PackState> playerStates =
                this.states.computeIfAbsent(playerId, key -> new LinkedHashMap<>());
        final int limit = Math.max(1, NexusConfig.resourcePackMaxPacksPerPlayer);
        PackState written = null;
        synchronized (playerStates) {
            if (!playerStates.containsKey(push.id()) && playerStates.size() >= limit) {
                return Outcome.LIMIT_REACHED;
            }
            written = new PackState(push.id(), push.url(), push.sha1(),
                    push.sizeBytes(), push.required(), ResourcePackMessages.Stage.PENDING,
                    0L, -1, "", System.currentTimeMillis(), 0L);
            playerStates.put(push.id(), written);
        }
        if (!session.send(WireType.RESOURCE_PACK_PUSH, push.encode())) {
            // Mili start - fix（S-27）：发送失败必须回滚本次写入的 PENDING，
            // 否则状态与实际下发不一致，并且白白占用「每玩家资源包数量上限」。
            // 仅当条目仍是本次写入的那一个时才删除，避免误删并发更新后的状态。
            final PackState writtenState = written;
            synchronized (playerStates) {
                if (playerStates.get(push.id()) == writtenState) {
                    playerStates.remove(push.id());
                }
            }
            return Outcome.DROPPED;
        }
        this.pushes.increment();
        LOGGER.debug("[Nexus][ResourcePack] pushed '{}' ({} bytes, required={}) to {}",
                push.id(), push.sizeBytes(), push.required(), session.playerName());
        return Outcome.PUSHED;
    }

    /** 处理客户端进度帧。 */
    public void handleProgress(final NexusSession sender, final byte[] payload) {
        if (!guard(sender)) {
            return;
        }
        if (!NexusConfig.resourcePackEnabled) {
            return;
        }
        final ResourcePackMessages.ResourcePackProgress progress;
        try {
            progress = ResourcePackMessages.ResourcePackProgress.decode(payload);
        } catch (final Throwable t) {
            sender.sendError(HandshakeMessages.ErrorCode.INVALID_REQUEST, "bad resource pack progress");
            return;
        }
        this.progressReports.increment();
        update(sender, progress.id(), state -> withStage(state, progress.stage(),
                progress.bytesDownloaded(), progress.message()));
    }

    /** 处理客户端结果帧。 */
    public void handleResult(final NexusSession sender, final byte[] payload) {
        if (!guard(sender)) {
            return;
        }
        if (!NexusConfig.resourcePackEnabled) {
            return;
        }
        final ResourcePackMessages.ResourcePackResult result;
        try {
            result = ResourcePackMessages.ResourcePackResult.decode(payload);
        } catch (final Throwable t) {
            sender.sendError(HandshakeMessages.ErrorCode.INVALID_REQUEST, "bad resource pack result");
            return;
        }
        this.results.increment();
        update(sender, result.id(), state -> withResult(state, result.result(), result.message()));
        final List<CallbackEntry> entries = this.listeners.get(result.id());
        if (entries != null) {
            for (final CallbackEntry entry : entries) {
                if (entry.handle().closed) {
                    continue;
                }
                // Mili start - fix（S-26）：只向「目标玩家匹配」的监听器派发。
                // targetPlayerId == null 表示调用方明确要接收任意玩家的结果。
                if (entry.targetPlayerId() != null
                        && !entry.targetPlayerId().equals(sender.playerId())) {
                    continue;
                }
                try {
                    entry.callback().accept(result);
                } catch (final Throwable t) {
                    LOGGER.debug("[Nexus][ResourcePack] result listener failed: {}", t.toString());
                }
            }
        }
        LOGGER.info("[Nexus][ResourcePack] '{}' result={} message='{}' (from {})",
                result.id(), result.result(), result.message(), sender.playerName());
    }

    /**
     * 注册结果监听器；收到结果时回调，返回句柄关闭即注销。
     *
     * @param token 宿主标识，用于诊断关联；可为 {@code null}
     */
    public Listener onResult(final String packId, final Object token,
                             final Consumer<ResourcePackMessages.ResourcePackResult> callback) {
        return onResult(null, packId, token, callback);
    }

    /**
     * 注册「绑定到指定玩家」的结果监听器（Mili start - fix：S-26）。
     *
     * <p>只有该玩家会话上报的结果才会触发回调；其它玩家对同一 {@code packId} 的回执会被隔离。</p>
     */
    public Listener onResult(final UUID playerId, final String packId, final Object token,
                             final Consumer<ResourcePackMessages.ResourcePackResult> callback) {
        if (packId == null || packId.isEmpty() || callback == null) {
            throw new IllegalArgumentException("packId and callback must not be empty/null");
        }
        final Listener handle = new Listener(this, packId, playerId);
        this.listeners.computeIfAbsent(packId, key -> new CopyOnWriteArrayList<>()).add(
                new CallbackEntry(playerId, packId, token, callback, handle));
        return handle;
    }

    private void removeListener(final Listener listener) {
        final List<CallbackEntry> entries = this.listeners.get(listener.packId);
        if (entries != null) {
            entries.removeIf(candidate -> candidate.handle() == listener);
        }
    }

    private boolean guard(final NexusSession sender) {
        if (!isRunning()) {
            sender.sendError(HandshakeMessages.ErrorCode.FORBIDDEN, "resource pack disabled");
            return false;
        }
        if (!sender.hasCapability(CapabilitySet.RESOURCE_PACK)) {
            sender.sendError(HandshakeMessages.ErrorCode.FORBIDDEN,
                    "resource pack capability not negotiated");
            return false;
        }
        return true;
    }

    private void update(final NexusSession sender, final String id, final Function<PackState, PackState> updater) {
        final LinkedHashMap<String, PackState> playerStates = this.states.get(sender.playerId());
        if (playerStates == null) {
            return;
        }
        synchronized (playerStates) {
            final PackState current = playerStates.get(id);
            if (current == null) {
                return;
            }
            playerStates.put(id, updater.apply(current));
        }
    }

    private static PackState withStage(final PackState state, final int stage,
                                       final long bytesDownloaded, final String message) {
        return new PackState(state.id(), state.url(), state.sha1(), state.sizeBytes(), state.required(),
                stage, Math.max(0L, bytesDownloaded), state.result(),
                message == null ? "" : message, state.pushedAtMillis(), state.finishedAtMillis());
    }

    private static PackState withResult(final PackState state, final int result, final String message) {
        return new PackState(state.id(), state.url(), state.sha1(), state.sizeBytes(), state.required(),
                state.stage(), state.bytesDownloaded(), result,
                message == null ? "" : message, state.pushedAtMillis(), System.currentTimeMillis());
    }

    public PackState stateOf(final UUID playerId, final String id) {
        final LinkedHashMap<String, PackState> playerStates = this.states.get(playerId);
        if (playerStates == null) {
            return null;
        }
        synchronized (playerStates) {
            return playerStates.get(id);
        }
    }

    public Map<String, PackState> statesOf(final UUID playerId) {
        final LinkedHashMap<String, PackState> playerStates = this.states.get(playerId);
        if (playerStates == null) {
            return Map.of();
        }
        synchronized (playerStates) {
            return new LinkedHashMap<>(playerStates);
        }
    }

    public void clearSession(final UUID playerId) {
        this.states.remove(playerId);
    }

    public void shutdown() {
        this.states.clear();
        this.listeners.clear();
    }

    public String diagnostics() {
        return String.format("pushes=%d results=%d progress=%d",
                this.pushes.sum(), this.results.sum(), this.progressReports.sum());
    }
}
