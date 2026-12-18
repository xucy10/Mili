package fun.bm.mili.nexus.media;

import com.mojang.logging.LogUtils;
import fun.bm.mili.config.modules.nexus.NexusConfig;
import fun.bm.mili.nexus.protocol.CapabilitySet;
import fun.bm.mili.nexus.protocol.HandshakeMessages;
import fun.bm.mili.nexus.protocol.WireType;
import fun.bm.mili.nexus.server.NexusManager;
import fun.bm.mili.nexus.server.NexusSession;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * 媒体（音乐）控制服务 —— 服务端只做“命令扇出 + 状态权威记录”，
 * 实际解码与播放由客户端 Mod 完成；缺失资源通过 {@code MEDIA_FEEDBACK} 回报。
 *
 * <p><b>作用域</b>：SELF / WORLD / REGION，全部在服务端解析后只向目标会话
 * 扇出，不再把发起者的原始包转交给 Paper 消息系统。
 */
public final class MediaService {

    private static final Logger LOGGER = LogUtils.getLogger();

    private final NexusManager manager;
    private final ConcurrentHashMap<UUID, MediaSessionState> states = new ConcurrentHashMap<>();
    private final LongAdder commands = new LongAdder();
    private final LongAdder broadcasts = new LongAdder();
    private final LongAdder missingResources = new LongAdder();
    private final LongAdder rejections = new LongAdder();

    private volatile boolean enabled = true;

    public MediaService(final NexusManager manager) {
        this.manager = manager;
    }

    public void setEnabled(final boolean enabled) {
        this.enabled = enabled;
        if (!enabled) {
            for (final MediaSessionState state : this.states.values()) {
                state.clear();
            }
            this.states.clear();
        }
    }

    public boolean isRunning() {
        return this.enabled && NexusConfig.mediaEnabled
                && this.manager != null && this.manager.isEnabled();
    }

    /** 处理一条媒体入站消息。 */
    public void handleInbound(final NexusSession sender, final WireType type, final byte[] payload) {
        if (!isRunning()) {
            sender.sendError(HandshakeMessages.ErrorCode.FORBIDDEN, "media disabled");
            return;
        }
        if (!sender.hasCapability(CapabilitySet.MEDIA)) {
            sender.sendError(HandshakeMessages.ErrorCode.FORBIDDEN,
                    "media capability not negotiated");
            return;
        }
        this.commands.increment();
        switch (type) {
            case MEDIA_PLAY -> handlePlay(sender, payload);
            case MEDIA_STOP -> handleTrackControl(sender, type, payload);
            case MEDIA_PAUSE -> handleTrackControl(sender, type, payload);
            case MEDIA_RESUME -> handleTrackControl(sender, type, payload);
            case MEDIA_VOLUME -> handleVolume(sender, type, payload);
            case MEDIA_LOOP -> handleLoop(sender, type, payload);
            case MEDIA_SEEK -> handleSeek(sender, type, payload);
            case MEDIA_FEEDBACK -> handleFeedback(sender, payload);
            default -> sender.sendError(HandshakeMessages.ErrorCode.INVALID_REQUEST,
                    "unexpected media message: " + type);
        }
    }

    private void handlePlay(final NexusSession sender, final byte[] payload) {
        final MediaMessages.MediaPlay play;
        try {
            play = MediaMessages.MediaPlay.decode(payload);
        } catch (final Throwable t) {
            reject(sender, "bad media play");
            return;
        }
        final MediaSessionState state = states.computeIfAbsent(sender.playerId(),
                id -> new MediaSessionState(Math.max(1, NexusConfig.mediaMaxTracksPerPlayer)));
        // Mili start - fix（S-32）：入站处理与 setEnabled(false) 可能并发 ——
        // 期间被停用时不得留下刚创建的状态，否则「关闭后重建」会残留。
        if (!isRunning()) {
            if (this.states.remove(sender.playerId(), state)) {
                state.clear();
            }
            sender.sendError(HandshakeMessages.ErrorCode.FORBIDDEN, "media disabled");
            return;
        }
        try {
            state.start(play.trackId(), play.resourceId(), play.scope(), play.volume(),
                    play.loop(), Math.max(0, play.startMs()), play.regionRadiusChunks());
        } catch (final IllegalArgumentException e) {
            this.rejections.increment();
            sender.sendError(HandshakeMessages.ErrorCode.INVALID_REQUEST, String.valueOf(e.getMessage()));
            return;
        }
        broadcast(sender, WireType.MEDIA_PLAY, play.encode(), play.scope(), play.regionRadiusChunks());
    }

    private void handleTrackControl(final NexusSession sender, final WireType type, final byte[] payload) {
        final MediaMessages.MediaTrackControl control;
        try {
            control = MediaMessages.MediaTrackControl.decode(payload);
        } catch (final Throwable t) {
            reject(sender, "bad media control");
            return;
        }
        final MediaSessionState state = stateFor(sender);
        if (state == null) {
            reject(sender, "no active media session");
            return;
        }
        // 作用域在状态变更前捕获：STOP 会移除轨道，移除后将无法知道原始扇出范围。
        final MediaSessionState.State track = state.find(control.trackId());
        final MediaScope scope = track == null ? MediaScope.SELF : track.scope();
        final int radius = track == null ? MediaSessionState.DEFAULT_REGION_RADIUS_CHUNKS
                : track.regionRadiusChunks();
        try {
            switch (type) {
                case MEDIA_STOP -> state.stop(control.trackId());
                case MEDIA_PAUSE -> state.pause(control.trackId());
                case MEDIA_RESUME -> state.resume(control.trackId());
                default -> {
                    return;
                }
            }
        } catch (final IllegalArgumentException e) {
            this.rejections.increment();
            sender.sendError(HandshakeMessages.ErrorCode.INVALID_REQUEST, String.valueOf(e.getMessage()));
            return;
        }
        broadcast(sender, type, control.encode(), scope, radius);
    }

    private void handleVolume(final NexusSession sender, final WireType type, final byte[] payload) {
        final MediaMessages.MediaVolume volume;
        try {
            volume = MediaMessages.MediaVolume.decode(payload);
        } catch (final Throwable t) {
            reject(sender, "bad media volume");
            return;
        }
        final MediaSessionState state = stateFor(sender);
        if (state == null) {
            reject(sender, "no active media session");
            return;
        }
        final MediaSessionState.State track = state.find(volume.trackId());
        final MediaScope scope = track == null ? MediaScope.SELF : track.scope();
        final int radius = track == null ? MediaSessionState.DEFAULT_REGION_RADIUS_CHUNKS
                : track.regionRadiusChunks();
        try {
            state.setVolume(volume.trackId(), volume.volume());
        } catch (final IllegalArgumentException e) {
            this.rejections.increment();
            sender.sendError(HandshakeMessages.ErrorCode.INVALID_REQUEST, String.valueOf(e.getMessage()));
            return;
        }
        broadcast(sender, type, volume.encode(), scope, radius);
    }

    private void handleLoop(final NexusSession sender, final WireType type, final byte[] payload) {
        final MediaMessages.MediaLoop loop;
        try {
            loop = MediaMessages.MediaLoop.decode(payload);
        } catch (final Throwable t) {
            reject(sender, "bad media loop");
            return;
        }
        final MediaSessionState state = stateFor(sender);
        if (state == null) {
            reject(sender, "no active media session");
            return;
        }
        final MediaSessionState.State track = state.find(loop.trackId());
        final MediaScope scope = track == null ? MediaScope.SELF : track.scope();
        final int radius = track == null ? MediaSessionState.DEFAULT_REGION_RADIUS_CHUNKS
                : track.regionRadiusChunks();
        try {
            state.setLoop(loop.trackId(), loop.loop());
        } catch (final IllegalArgumentException e) {
            this.rejections.increment();
            sender.sendError(HandshakeMessages.ErrorCode.INVALID_REQUEST, String.valueOf(e.getMessage()));
            return;
        }
        broadcast(sender, type, loop.encode(), scope, radius);
    }

    private void handleSeek(final NexusSession sender, final WireType type, final byte[] payload) {
        final MediaMessages.MediaSeek seek;
        try {
            seek = MediaMessages.MediaSeek.decode(payload);
        } catch (final Throwable t) {
            reject(sender, "bad media seek");
            return;
        }
        final MediaSessionState state = stateFor(sender);
        if (state == null) {
            reject(sender, "no active media session");
            return;
        }
        final MediaSessionState.State track = state.find(seek.trackId());
        final MediaScope scope = track == null ? MediaScope.SELF : track.scope();
        final int radius = track == null ? MediaSessionState.DEFAULT_REGION_RADIUS_CHUNKS
                : track.regionRadiusChunks();
        try {
            state.seek(seek.trackId(), seek.positionMs());
        } catch (final IllegalArgumentException e) {
            this.rejections.increment();
            sender.sendError(HandshakeMessages.ErrorCode.INVALID_REQUEST, String.valueOf(e.getMessage()));
            return;
        }
        broadcast(sender, type, seek.encode(), scope, radius);
    }

    private void handleFeedback(final NexusSession sender, final byte[] payload) {
        final MediaMessages.MediaFeedback feedback;
        try {
            feedback = MediaMessages.MediaFeedback.decode(payload);
        } catch (final Throwable t) {
            return; // 反馈丢失不惩罚客户端
        }
        final MediaSessionState state = this.states.get(sender.playerId());
        if (state == null) {
            return;
        }
        try {
            state.feedback(feedback.trackId(), feedback.code());
            if (feedback.code() == MediaMessages.FeedbackCode.MISSING_RESOURCE) {
                this.missingResources.increment();
                LOGGER.info("[Nexus][Media] {} reported missing resource on track {}",
                        sender.playerName(), feedback.trackId());
            }
        } catch (final IllegalArgumentException ignored) {
            // 轨道不存在：忽略
        }
    }

    /**
     * 向指定玩家直接下发一条媒体控制命令（供插件 API 使用）。
     *
     * <p>不更新本地状态、不做作用域扇出：这是“服务端 → 单客户端”的下行路径，
     * 与入站扇出路径相互独立。
     *
     * @return 是否成功入队
     */
    public boolean sendTo(final UUID playerId, final WireType type, final byte[] payload) {
        if (!isRunning()) {
            return false;
        }
        final NexusSession session = this.manager.sessionFor(playerId);
        if (session == null || !session.isHandshaked()
                || !session.hasCapability(CapabilitySet.MEDIA)) {
            return false;
        }
        return session.send(type, payload);
    }

    private MediaSessionState stateFor(final NexusSession sender) {
        return this.states.get(sender.playerId());
    }

    /**
     * 按作用域扇出命令。调用方需保证 {@code sender} 已被包含在目标集合中。
     */
    private void broadcast(final NexusSession sender, final WireType type, final byte[] payload,
                           final MediaScope scope, final int regionRadiusChunks) {
        if (scope == MediaScope.SELF) {
            send(sender, type, payload);
            return;
        }
        final ServerPlayer source = sender.player();
        for (final NexusSession candidate : this.manager.sessions()) {
            if (!candidate.isHandshaked()) {
                continue;
            }
            final ServerPlayer target = candidate.player();
            if (target == null || target == source) {
                continue;
            }
            switch (scope) {
                case WORLD -> {
                    if (target.level() == source.level()) {
                        send(candidate, type, payload);
                    }
                }
                case REGION -> {
                    if (withinRegion(source, target, regionRadiusChunks)) {
                        send(candidate, type, payload);
                    }
                }
                default -> {
                    // 其它作用域不扇出
                }
            }
        }
    }

    private boolean withinRegion(final ServerPlayer source, final ServerPlayer target,
                                 final int radiusChunks) {
        final int radius = Math.max(1, Math.min(MediaSessionState.MAX_REGION_RADIUS_CHUNKS, radiusChunks));
        final int sx = source.blockPosition().getX() >> 4;
        final int sz = source.blockPosition().getZ() >> 4;
        final int tx = target.blockPosition().getX() >> 4;
        final int tz = target.blockPosition().getZ() >> 4;
        final int dx = Math.abs(tx - sx);
        final int dz = Math.abs(tz - sz);
        return dx <= radius && dz <= radius;
    }

    private void send(final NexusSession session, final WireType type, final byte[] payload) {
        if (!session.send(type, payload)) {
            LOGGER.debug("[Nexus][Media] outbound drop for {}", session.playerName());
        } else {
            this.broadcasts.increment();
        }
    }

    private void reject(final NexusSession sender, final String reason) {
        this.rejections.increment();
        sender.sendError(HandshakeMessages.ErrorCode.INVALID_REQUEST, reason);
    }

    public void clearSession(final UUID playerId) {
        final MediaSessionState removed = this.states.remove(playerId);
        if (removed != null) {
            removed.clear();
        }
    }

    public void shutdown() {
        for (final MediaSessionState state : this.states.values()) {
            state.clear();
        }
        this.states.clear();
    }

    public MediaSessionState stateOf(final UUID playerId) {
        return this.states.get(playerId);
    }

    public String diagnostics() {
        long tracks = 0;
        for (final MediaSessionState state : this.states.values()) {
            tracks += state.activeTracks().size();
        }
        return String.format("states=%d tracks=%d commands=%d broadcasts=%d missingResources=%d rejected=%d",
                this.states.size(), tracks, this.commands.sum(), this.broadcasts.sum(),
                this.missingResources.sum(), this.rejections.sum());
    }
}
