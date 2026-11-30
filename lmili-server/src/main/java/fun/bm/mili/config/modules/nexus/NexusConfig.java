package fun.bm.mili.config.modules.nexus;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

/**
 * Nexus 服务端—客户端协同基础设施配置。
 *
 * <p>默认 {@code enabled = false}：需要显式开启后才会装载会话、拦截频道与启动
 * 计算/区块/媒体服务，避免在未部署客户端 Mod 时产生任何额外开销。
 */
@ConfigClassInfo(category = EnumConfigCategory.FUNCTION, name = "nexus")
public class NexusConfig implements IConfigModule {

    @ConfigInfo(name = "enabled",
            comments = "Enable the LMili Nexus server-side infrastructure (custom payload channel lmili:nexus).",
            range = {})
    public static boolean enabled = false;

    // ── 会话与限流 ──────────────────────────────────────────

    @ConfigInfo(name = "max_sessions",
            comments = "Maximum concurrent Nexus sessions (one per online player).",
            range = {1, 512})
    public static int maxSessions = 128;

    @ConfigInfo(name = "inbound_bytes_per_second",
            comments = "Inbound token bucket refill rate per session (bytes/second).",
            range = {1024, 4 * 1024 * 1024})
    public static int inboundBytesPerSecond = 262144;

    @ConfigInfo(name = "inbound_bytes_burst",
            comments = "Inbound token bucket burst capacity per session (bytes).",
            range = {1024, 1024 * 1024})
    public static int inboundBytesBurst = 65536;

    @ConfigInfo(name = "inbound_frames_per_tick",
            comments = "Inbound frame allowance per session per tick (frame rate limiting).",
            range = {1, 4096})
    public static int inboundFramesPerTick = 64;

    @ConfigInfo(name = "outbound_queue_capacity",
            comments = "Outbound frame queue depth per session; further sends are dropped (backpressure).",
            range = {16, 4096})
    public static int outboundQueueCapacity = 256;

    // ── 共享计算 ─────────────────────────────────────────────

    @ConfigInfo(name = "compute_max_in_flight",
            comments = "Maximum concurrent shared-compute executions per server.",
            range = {1, 64})
    public static int computeMaxInFlight = 8;

    @ConfigInfo(name = "compute_cache_size",
            comments = "Shared-compute LRU cache capacity (entries).",
            range = {16, 65536})
    public static int computeCacheSize = 1024;

    @ConfigInfo(name = "compute_cache_ttl_seconds",
            comments = "Shared-compute cache TTL (seconds).",
            range = {1, 86400})
    public static int computeCacheTtlSeconds = 300;

    @ConfigInfo(name = "compute_timeout_ms",
            comments = "Shared-compute execution timeout (milliseconds).",
            range = {100, 60000})
    public static int computeTimeoutMs = 5000;

    // ── 区块智能 ─────────────────────────────────────────────

    @ConfigInfo(name = "chunk_prediction_enabled",
            comments = "Enable conservative chunk-demand prediction and Moonrise async prefetch.",
            range = {})
    public static boolean chunkPredictionEnabled = true;

    @ConfigInfo(name = "chunk_prediction_radius_chunks",
            comments = "Prefetch radius around the predicted chunk (clamped to [0, 8]).",
            range = {0, 8})
    public static int chunkPredictionRadiusChunks = 2;

    @ConfigInfo(name = "chunk_prediction_lookahead_chunks",
            comments = "How many chunks ahead of the movement direction to predict (clamped to [0, 8]).",
            range = {0, 8})
    public static int chunkPredictionLookaheadChunks = 2;

    @ConfigInfo(name = "chunk_prediction_interval_ticks",
            comments = "Run prediction at most once every N region ticks per player.",
            range = {1, 200})
    public static int chunkPredictionIntervalTicks = 20;

    @ConfigInfo(name = "chunk_prediction_max_tracked_per_player",
            comments = "LRU capacity of per-player three-state chunk tracking.",
            range = {64, 8192})
    public static int chunkPredictionMaxTrackedPerPlayer = 512;

    @ConfigInfo(name = "chunk_state_push_interval_ticks",
            comments = "Throttle for pushing CHUNK_STATE_UPDATE to a client (ticks).",
            range = {1, 400})
    public static int chunkStatePushIntervalTicks = 20;

    // ── 媒体 ─────────────────────────────────────────────────

    @ConfigInfo(name = "media_enabled",
            comments = "Accept media playback control from Nexus clients.",
            range = {})
    public static boolean mediaEnabled = true;

    @ConfigInfo(name = "media_max_tracks_per_player",
            comments = "Maximum concurrently playing media tracks per player.",
            range = {1, 64})
    public static int mediaMaxTracksPerPlayer = 32;
}
