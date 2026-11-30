package fun.bm.mili.nexus.media;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 单个玩家的媒体状态存储 —— 纯 Java 状态机，不依赖 Minecraft 类型。
 *
 * <p>所有方法 {@code synchronized}；非法命令抛出 {@link IllegalArgumentException}，
 * 由服务层转换为协议错误返回给客户端。
 */
public final class MediaSessionState {

    /** 单轨道 ID 最大字符数。 */
    public static final int MAX_TRACK_ID_CHARS = 64;
    /** 资源 ID 最大字符数。 */
    public static final int MAX_RESOURCE_CHARS = 128;
    /** REGION 作用域默认半径（chunk）。 */
    public static final int DEFAULT_REGION_RADIUS_CHUNKS = 8;
    /** REGION 作用域半径上限（chunk）。 */
    public static final int MAX_REGION_RADIUS_CHUNKS = 32;

    /** 一条轨道的不可变状态快照。 */
    public record State(String trackId, String resourceId, MediaScope scope, float volume,
                        boolean loop, boolean playing, boolean paused, int positionMs,
                        long updatedAtMillis, boolean failed, String errorMessage,
                        int regionRadiusChunks) {

        public MediaMessages.MediaState toMessage() {
            return new MediaMessages.MediaState(this.trackId, this.resourceId, this.scope,
                    this.volume, this.loop, this.playing, this.paused, this.positionMs,
                    this.failed, this.errorMessage);
        }
    }

    private final Map<String, State> tracks = new LinkedHashMap<>();
    private final int maxTracks;

    public MediaSessionState(final int maxTracks) {
        this.maxTracks = Math.max(1, maxTracks);
    }

    /** 开始播放。 */
    public synchronized State start(final String trackId, final String resourceId, final MediaScope scope,
                                    final float volume, final boolean loop, final int startMs,
                                    final int regionRadiusChunks) {
        validateTrackId(trackId);
        validateResourceId(resourceId);
        validateVolume(volume);
        if (startMs < 0) {
            throw new IllegalArgumentException("startMs must be >= 0");
        }
        final int radius = scope == MediaScope.REGION
                ? validateRegionRadius(regionRadiusChunks) : 0;
        if (this.tracks.containsKey(trackId)) {
            throw new IllegalArgumentException("duplicate trackId: " + trackId);
        }
        if (this.tracks.size() >= this.maxTracks) {
            throw new IllegalArgumentException("too many tracks: " + this.tracks.size());
        }
        final State state = new State(trackId, resourceId, scope, volume, loop, true, false,
                startMs, System.currentTimeMillis(), false, "", radius);
        this.tracks.put(trackId, state);
        return state;
    }

    /** 停止并移除轨道。 */
    public synchronized State stop(final String trackId) {
        // 先取出当前状态（不存在会抛异常），再按 key 删除；
        // 不能把 State 传给 remove，否则永远删不掉、还会返回 null。
        final State current = requireTrack(trackId);
        this.tracks.remove(trackId);
        return current;
    }

    public synchronized State pause(final String trackId) {
        return update(trackId, state -> {
            requirePlaying(state);
            if (state.paused()) {
                throw new IllegalArgumentException("track already paused: " + trackId);
            }
            return with(state, state.playing(), true, state.positionMs());
        });
    }

    public synchronized State resume(final String trackId) {
        return update(trackId, state -> {
            requirePlaying(state);
            if (!state.paused()) {
                throw new IllegalArgumentException("track not paused: " + trackId);
            }
            return with(state, true, false, state.positionMs());
        });
    }

    public synchronized State setVolume(final String trackId, final float volume) {
        validateVolume(volume);
        return update(trackId, state -> with(state, state.playing(), state.paused(), volume, state.loop(), state.positionMs()));
    }

    public synchronized State setLoop(final String trackId, final boolean loop) {
        return update(trackId, state -> with(state, state.playing(), state.paused(), state.volume(), loop, state.positionMs()));
    }

    public synchronized State seek(final String trackId, final int positionMs) {
        if (positionMs < 0) {
            throw new IllegalArgumentException("positionMs must be >= 0");
        }
        return update(trackId, state -> {
            requirePlaying(state);
            return with(state, state.playing(), state.paused(), positionMs);
        });
    }

    /** 记录客户端反馈（如缺失资源），标记该轨道失败。 */
    public synchronized State feedback(final String trackId, final int code) {
        return update(trackId, state -> new State(state.trackId(), state.resourceId(), state.scope(),
                state.volume(), state.loop(), false, false, state.positionMs(),
                System.currentTimeMillis(), true, describeFeedback(code),
                state.regionRadiusChunks()));
    }

    public synchronized State find(final String trackId) {
        return this.tracks.get(trackId);
    }

    public synchronized Collection<State> activeTracks() {
        return Collections.unmodifiableCollection(this.tracks.values());
    }

    public synchronized void clear() {
        this.tracks.clear();
    }

    private State update(final String trackId, final java.util.function.UnaryOperator<State> updater) {
        final State current = requireTrack(trackId);
        final State next = updater.apply(current);
        this.tracks.put(trackId, next);
        return next;
    }

    private State requireTrack(final String trackId) {
        validateTrackId(trackId);
        final State state = this.tracks.get(trackId);
        if (state == null) {
            throw new IllegalArgumentException("unknown trackId: " + trackId);
        }
        if (state.failed()) {
            throw new IllegalArgumentException("track failed: " + trackId);
        }
        return state;
    }

    private static void requirePlaying(final State state) {
        if (!state.playing() || state.failed()) {
            throw new IllegalArgumentException("track is not playing: " + state.trackId());
        }
    }

    private static State with(final State old, final boolean playing, final boolean paused,
                              final int positionMs) {
        return with(old, playing, paused, old.volume(), old.loop(), positionMs);
    }

    private static State with(final State old, final boolean playing, final boolean paused,
                              final float volume, final boolean loop, final int positionMs) {
        return new State(old.trackId(), old.resourceId(), old.scope(), volume, loop, playing,
                paused, positionMs, System.currentTimeMillis(), false, "",
                old.regionRadiusChunks());
    }

    private static void validateTrackId(final String trackId) {
        if (trackId == null || trackId.isEmpty() || trackId.length() > MAX_TRACK_ID_CHARS) {
            throw new IllegalArgumentException("invalid trackId");
        }
    }

    private static void validateResourceId(final String resourceId) {
        if (resourceId == null || resourceId.isEmpty() || resourceId.length() > MAX_RESOURCE_CHARS) {
            throw new IllegalArgumentException("invalid resourceId");
        }
    }

    private static void validateVolume(final float volume) {
        if (Float.isNaN(volume) || Float.isInfinite(volume) || volume < 0.0F || volume > 1.0F) {
            throw new IllegalArgumentException("volume out of range: " + volume);
        }
    }

    private static int validateRegionRadius(final int radius) {
        if (radius < 0 || radius > MAX_REGION_RADIUS_CHUNKS) {
            throw new IllegalArgumentException("region radius out of range: " + radius);
        }
        return radius;
    }

    private static String describeFeedback(final int code) {
        return switch (code) {
            case MediaMessages.FeedbackCode.MISSING_RESOURCE -> "missing resource";
            case MediaMessages.FeedbackCode.DECODE_ERROR -> "decode error";
            case MediaMessages.FeedbackCode.UNSUPPORTED_FORMAT -> "unsupported format";
            case MediaMessages.FeedbackCode.PLAYBACK_ERROR -> "playback error";
            default -> "unknown feedback";
        };
    }
}
