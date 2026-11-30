package fun.bm.mili.nexus.server;

import com.mojang.logging.LogUtils;
import fun.bm.mili.config.modules.nexus.NexusConfig;
import fun.bm.mili.lmili.coordinator.HubTaskScheduler;
import fun.bm.mili.nexus.chunk.NexusChunkIntelligence;
import fun.bm.mili.nexus.compute.ComputeEngine;
import fun.bm.mili.nexus.compute.ComputeMessages;
import fun.bm.mili.nexus.compute.ComputeTaskRegistry;
import fun.bm.mili.nexus.compute.HubComputeRunner;
import fun.bm.mili.nexus.compute.TtlLruCache;
import fun.bm.mili.nexus.compute.CacheKey;
import fun.bm.mili.nexus.media.MediaService;
import fun.bm.mili.nexus.protocol.CapabilitySet;
import fun.bm.mili.nexus.protocol.HandshakeMessages;
import fun.bm.mili.nexus.protocol.NexusFramer;
import fun.bm.mili.nexus.protocol.NexusProtocol;
import fun.bm.mili.nexus.protocol.WireType;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.slf4j.Logger;

import java.util.Collection;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Nexus 会话与路由管理器 —— 入站帧的唯一入口，负责握手、限流统计与服务分发。
 *
 * <p><b>入站</b>：只从 {@link NexusTransport}（NMS 钩子）进入；
 * <b>出站</b>：统一走 {@link NexusSession#send}，用原版
 * {@code ClientboundCustomPayloadPacket} 承载，不注册插件消息通道。
 *
 * <p><b>信任边界</b>：未握手会话只能发送 HELLO/PING，其余一律 ERROR；
 * 服务请求另需对应能力位。服务端是全部状态与结果的唯一权威。
 */
public final class NexusManager {

    private static final Logger LOGGER = LogUtils.getLogger();

    private static volatile NexusManager instance;

    private final ConcurrentHashMap<UUID, NexusSession> sessions = new ConcurrentHashMap<>();
    private final NexusMetrics metrics = new NexusMetrics();
    private final QuitListener quitListener = new QuitListener();

    private volatile boolean running;
    private volatile ComputeEngine computeEngine;
    private volatile NexusChunkIntelligence chunkIntelligence;
    private volatile MediaService mediaService;
    private ScheduledFuture<?> reaper;
    private ScheduledFuture<?> metricsLogger;
    private Plugin listenerHost;

    public static NexusManager get() {
        return instance;
    }

    /** 是否已装载且配置开启（未开启时入站直接被忽略）。 */
    public static boolean isRunning() {
        final NexusManager manager = instance;
        return manager != null && manager.running;
    }

    /** 由协调器组件调用一次。 */
    public void start(final HubTaskScheduler tasks) {
        if (this.running) {
            return;
        }
        if (!NexusConfig.enabled) {
            LOGGER.info("[Nexus] disabled by configuration (nexus.enabled=false)");
            return;
        }
        this.running = true;
        instance = this;

        this.computeEngine = new ComputeEngine(
                ComputeTaskRegistry.withBuiltins(),
                new TtlLruCache<>(Math.max(16, NexusConfig.computeCacheSize),
                        Math.max(1L, NexusConfig.computeCacheTtlSeconds) * 1000L),
                Math.max(1, NexusConfig.computeMaxInFlight),
                Math.max(100L, NexusConfig.computeTimeoutMs),
                new HubComputeRunner(tasks));
        this.chunkIntelligence = new NexusChunkIntelligence(this);
        this.mediaService = new MediaService(this);

        registerQuitListener();
        this.reaper = tasks.scheduleAtFixedRate("nexus-reaper", 5L, 5L, TimeUnit.SECONDS, this::reap);
        this.metricsLogger = tasks.scheduleAtFixedRate("nexus-metrics", 60L, 60L, TimeUnit.SECONDS, () -> {
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debug("[Nexus] {}", this.metrics.summary());
            }
        });
        LOGGER.info("[Nexus] started (protocol={}, services=compute/chunk/media)",
                NexusProtocol.PROTOCOL_VERSION);
    }

    /** 由协调器组件停止时调用；幂等。 */
    public void shutdown() {
        if (!this.running) {
            return;
        }
        this.running = false;
        if (this.reaper != null) {
            this.reaper.cancel(false);
        }
        if (this.metricsLogger != null) {
            this.metricsLogger.cancel(false);
        }
        for (final NexusSession session : this.sessions.values()) {
            closeSession(session);
        }
        this.sessions.clear();
        if (this.chunkIntelligence != null) {
            this.chunkIntelligence.shutdown();
        }
        if (this.mediaService != null) {
            this.mediaService.shutdown();
        }
        unregisterQuitListener();
        LOGGER.info("[Nexus] stopped (metrics: {})", this.metrics.summary());
    }

    /**
     * 入站原始负载处理入口（由 NMS 钩子调用）。
     *
     * @return true 表示该频道已被 Nexus 接管，调用方不应再交给 Paper 分发
     */
    public boolean onRawPacket(final ServerPlayer player, final byte[] raw) {
        if (!this.running || player == null || raw == null || raw.length == 0) {
            return this.running;
        }
        NexusSession session = this.sessions.get(player.getUUID());
        if (session == null) {
            session = openSession(player);
            if (session == null) {
                this.metrics.recordFrameDropped();
                return true;
            }
        }
        if (!session.tryConsumeInbound(raw.length)) {
            session.sendError(HandshakeMessages.ErrorCode.RATE_LIMITED, "inbound rate limit exceeded");
            return true;
        }
        this.metrics.recordFrameIn(raw.length);
        final NexusFramer.Decoded decoded = session.decode(raw);
        switch (decoded.kind()) {
            case COMPLETE -> handleDecoded(session, decoded.type(), decoded.sequenceId(), decoded.payload());
            case PENDING -> this.metrics.recordIncompleteHighWater(session.incompleteHighWater());
            case ERROR -> {
                this.metrics.recordProtocolError();
                LOGGER.debug("[Nexus] protocol error from {}: {}", session.playerName(), decoded.error());
                session.sendError(HandshakeMessages.ErrorCode.INVALID_REQUEST,
                        "malformed frame: " + decoded.error());
            }
        }
        return true;
    }

    private NexusSession openSession(final ServerPlayer player) {
        if (this.sessions.size() >= Math.max(1, NexusConfig.maxSessions)) {
            LOGGER.warn("[Nexus] session limit reached ({}), dropping {}",
                    NexusConfig.maxSessions, player.getName().getString());
            return null;
        }
        final NexusSession session = new NexusSession(player,
                Math.max(1024, NexusConfig.inboundBytesPerSecond),
                Math.max(1024, NexusConfig.inboundBytesBurst),
                Math.max(65536, NexusConfig.inboundBytesPerSecond * 2),
                this.metrics);
        final NexusSession raced = this.sessions.putIfAbsent(player.getUUID(), session);
        if (raced != null) {
            return raced;
        }
        this.metrics.recordSessionCreated();
        LOGGER.debug("[Nexus] session opened for {}", session.playerName());
        return session;
    }

    void closeSession(final NexusSession session) {
        if (session == null) {
            return;
        }
        if (this.sessions.remove(session.playerId(), session)) {
            session.close();
            this.metrics.recordSessionClosed();
            if (this.chunkIntelligence != null) {
                this.chunkIntelligence.onPlayerQuit(session.playerId());
            }
            if (this.mediaService != null) {
                this.mediaService.clearSession(session.playerId());
            }
        }
    }

    private void handleDecoded(final NexusSession session, final WireType type,
                               final int sequenceId, final byte[] payload) {
        session.touch();
        if (type == WireType.HELLO) {
            handleHello(session, payload);
            return;
        }
        if (!session.isHandshaked() && !NexusProtocol.isAllowedBeforeHandshake(type)) {
            session.sendError(HandshakeMessages.ErrorCode.NOT_HANDSHAKED, "send HELLO first");
            return;
        }
        if (type == WireType.PING) {
            session.send(WireType.PONG, payload);
            return;
        }
        switch (type) {
            case COMPUTE_SUBMIT -> handleComputeSubmit(session, payload);
            case COMPUTE_CANCEL -> handleComputeCancel(session, payload);
            case CHUNK_SUBSCRIBE, CHUNK_PREDICT_QUERY, CHUNK_ACK ->
                    this.chunkIntelligence.handleInbound(session, type, payload);
            case MEDIA_PLAY, MEDIA_STOP, MEDIA_PAUSE, MEDIA_RESUME,
                 MEDIA_VOLUME, MEDIA_LOOP, MEDIA_SEEK, MEDIA_FEEDBACK ->
                    this.mediaService.handleInbound(session, type, payload);
            default -> session.sendError(HandshakeMessages.ErrorCode.FORBIDDEN,
                    "unsupported wire type: " + type);
        }
    }

    private void handleHello(final NexusSession session, final byte[] payload) {
        if (session.isHandshaked()) {
            session.sendError(HandshakeMessages.ErrorCode.BAD_HANDSHAKE, "already handshaked");
            return;
        }
        final HandshakeMessages.Hello hello;
        try {
            hello = HandshakeMessages.Hello.decode(payload);
        } catch (final Throwable t) {
            this.metrics.recordHandshakeRejected();
            session.send(WireType.WELCOME, HandshakeMessages.Welcome.reject(
                            HandshakeMessages.Status.REJECT_VERSION, "malformed hello").encode());
            return;
        }
        if (!NexusProtocol.isCompatibleVersion(hello.major(), hello.minor())) {
            this.metrics.recordHandshakeRejected();
            LOGGER.info("[Nexus] client {} rejected: protocol {}.{} != {}.{}",
                    session.playerName(), hello.major(), hello.minor(),
                    NexusProtocol.PROTOCOL_MAJOR, NexusProtocol.PROTOCOL_MINOR);
            session.send(WireType.WELCOME, HandshakeMessages.Welcome.reject(
                            HandshakeMessages.Status.REJECT_VERSION,
                            "protocol mismatch: client=" + hello.major() + "." + hello.minor()
                                    + " server=" + NexusProtocol.PROTOCOL_MAJOR + "."
                                    + NexusProtocol.PROTOCOL_MINOR).encode());
            session.sendUnsupportedVersion();
            return;
        }
        final CapabilitySet clientCaps = CapabilitySet.of(hello.capabilities());
        final CapabilitySet negotiated = clientCaps.intersect(CapabilitySet.of(NexusProtocol.SERVER_CAPABILITIES));
        session.markHandshaken(negotiated, NexusProtocol.PROTOCOL_VERSION);
        this.metrics.recordHandshake();
        // 重组消息上限取“服务端常量”与“客户端声明”的较小值；客户端未声明（<=0）时用服务端常量。
        final int serverMaxMessageBytes = hello.maxMessageBytes() > 0
                ? Math.min(NexusProtocol.MAX_REASSEMBLED_BYTES, hello.maxMessageBytes())
                : NexusProtocol.MAX_REASSEMBLED_BYTES;
        session.send(WireType.WELCOME, HandshakeMessages.Welcome.ok(
                NexusProtocol.PROTOCOL_MAJOR, NexusProtocol.PROTOCOL_MINOR, negotiated.bits(),
                NexusProtocol.SERVER_IMPLEMENTATION, negotiated.toServiceMask(),
                serverMaxMessageBytes, java.util.concurrent.ThreadLocalRandom.current().nextLong()).encode());
        LOGGER.debug("[Nexus] handshake ok for {} caps={}", session.playerName(), negotiated);
    }

    private void handleComputeSubmit(final NexusSession session, final byte[] payload) {
        if (!requireCapability(session, CapabilitySet.COMPUTE, "compute")) {
            return;
        }
        final ComputeMessages.ComputeSubmit submit;
        try {
            submit = ComputeMessages.ComputeSubmit.decode(payload, 256 * 1024);
        } catch (final Throwable t) {
            session.send(WireType.COMPUTE_RESULT, ComputeMessages.ComputeResult.failure(
                    ComputeMessages.Status.INVALID_REQUEST, "bad compute request").encode());
            return;
        }
        this.metrics.recordComputeSubmit();
        final long worldVersion = worldVersion(session);
        final ComputeEngine engine = this.computeEngine;
        if (engine == null) {
            session.send(WireType.COMPUTE_RESULT, ComputeMessages.ComputeResult.failure(
                    ComputeMessages.Status.ERROR, "compute unavailable").encode());
            return;
        }
        engine.submit(session.playerId(), worldVersion, submit,
                result -> {
                    if (result.status() == ComputeMessages.Status.OK && result.cached()) {
                        this.metrics.recordComputeCacheHit();
                    } else if (result.status() == ComputeMessages.Status.BUSY) {
                        this.metrics.recordComputeBusy();
                    } else if (result.status() == ComputeMessages.Status.TIMEOUT) {
                        this.metrics.recordComputeTimeout();
                    }
                    session.send(WireType.COMPUTE_RESULT, result.encode());
                });
    }

    private void handleComputeCancel(final NexusSession session, final byte[] payload) {
        try {
            final ComputeMessages.ComputeCancel cancel = ComputeMessages.ComputeCancel.decode(payload);
            final ComputeEngine engine = this.computeEngine;
            if (engine != null) {
                engine.cancel(cancel.requestId());
            }
        } catch (final Throwable ignored) {
            // 取消是尽力而为，格式错误不回报
        }
    }

    private boolean requireCapability(final NexusSession session, final long capabilityBit,
                                      final String serviceName) {
        if (session.hasCapability(capabilityBit)) {
            return true;
        }
        session.sendError(HandshakeMessages.ErrorCode.FORBIDDEN,
                "capability not negotiated: " + serviceName);
        return false;
    }

    private long worldVersion(final NexusSession session) {
        try {
            return session.player().level().getServer().getWorldData().getVersion();
        } catch (final Throwable t) {
            return 0L;
        }
    }

    private void reap() {
        for (final NexusSession session : this.sessions.values()) {
            final ServerPlayer player = session.player();
            try {
                if (player == null || !player.isAlive()
                        || player.connection == null
                        || player.connection.connection == null
                        || !player.connection.connection.isConnected()) {
                    closeSession(session);
                }
            } catch (final Throwable ignored) {
                closeSession(session);
            }
        }
        if (this.chunkIntelligence != null) {
            this.chunkIntelligence.reap();
        }
    }

    private void registerQuitListener() {
        try {
            final Plugin host = resolveHostPlugin();
            Bukkit.getPluginManager().registerEvents(this.quitListener, host);
            this.listenerHost = host;
        } catch (final Throwable t) {
            LOGGER.warn("[Nexus] failed to register quit listener (fail-safe): {}", t.toString());
        }
    }

    private void unregisterQuitListener() {
        try {
            if (this.listenerHost != null) {
                org.bukkit.event.HandlerList.unregisterAll(this.quitListener);
            }
        } catch (final Throwable ignored) {
            // fail-safe
        }
    }

    /** 解析宿主插件（与项目内既有模式一致：LMili/Mili/mili，最后 NullPlugin 兜底）。 */
    private Plugin resolveHostPlugin() {
        try {
            for (final String candidate : new String[]{"LMili", "Mili", "mili"}) {
                final Plugin plugin = Bukkit.getPluginManager().getPlugin(candidate);
                if (plugin != null && plugin.isEnabled()) {
                    return plugin;
                }
            }
        } catch (final Throwable ignored) {
            // fall through
        }
        return fun.bm.mili.lmili.utils.NullPlugin.INSTANCE;
    }

    public NexusMetrics metrics() {
        return this.metrics;
    }

    public Collection<NexusSession> sessions() {
        return this.sessions.values();
    }

    public NexusSession sessionFor(final UUID playerId) {
        return this.sessions.get(playerId);
    }

    public ComputeEngine computeEngine() {
        return this.computeEngine;
    }

    public NexusChunkIntelligence chunkIntelligence() {
        return this.chunkIntelligence;
    }

    public MediaService mediaService() {
        return this.mediaService;
    }

    public boolean isEnabled() {
        return this.running;
    }

    public String diagnostics() {
        final StringBuilder builder = new StringBuilder();
        builder.append("state=").append(this.running ? "running" : "stopped");
        builder.append(" sessions=").append(this.sessions.size());
        builder.append(" metrics=[").append(this.metrics.summary()).append(']');
        if (this.computeEngine != null) {
            final ComputeEngine.Stats stats = this.computeEngine.stats();
            builder.append(" compute=").append(stats);
            builder.append(" cache=").append(this.computeEngine.purgeExpiredCache()).append(" purged");
        }
        if (this.chunkIntelligence != null) {
            builder.append(" chunk=").append(this.chunkIntelligence.diagnostics());
        }
        if (this.mediaService != null) {
            builder.append(" media=").append(this.mediaService.diagnostics());
        }
        return builder.toString();
    }

    /** 玩家下线监听（MONITOR：只清理自己的状态，不影响其它插件）。 */
    private final class QuitListener implements Listener {
        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        public void onPlayerQuit(final PlayerQuitEvent event) {
            final UUID id = event.getPlayer().getUniqueId();
            final NexusSession session = NexusManager.this.sessions.get(id);
            closeSession(session);
        }
    }
}
