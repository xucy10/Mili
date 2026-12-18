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
            comments = "启用 LMili Nexus 服务端基础设施（自定义负载通道 lmili:nexus）。",
            range = {})
    public static boolean enabled = false;

    // ── 会话与限流 ──────────────────────────────────────────

    @ConfigInfo(name = "max_sessions",
            comments = "最大并发 Nexus 会话数（每名在线玩家一个）。",
            range = {1, 512})
    public static int maxSessions = 128;

    @ConfigInfo(name = "inbound_bytes_per_second",
            comments = "每个会话的入站令牌桶补充速率（字节/秒）。",
            range = {1024, 4 * 1024 * 1024})
    public static int inboundBytesPerSecond = 262144;

    @ConfigInfo(name = "inbound_bytes_burst",
            comments = "每个会话的入站令牌桶突发容量（字节）。",
            range = {1024, 1024 * 1024})
    public static int inboundBytesBurst = 65536;

    @ConfigInfo(name = "inbound_frames_per_tick",
            comments = "每个会话每 tick 的入站帧配额（帧率限制）。",
            range = {1, 4096})
    public static int inboundFramesPerTick = 64;

    @ConfigInfo(name = "outbound_queue_capacity",
            comments = "每个会话的出站帧队列深度；继续发送将被丢弃（背压）。",
            range = {16, 4096})
    public static int outboundQueueCapacity = 256;

    // ── 共享计算 ─────────────────────────────────────────────

    @ConfigInfo(name = "compute_max_in_flight",
            comments = "全服最大并发共享计算执行数。",
            range = {1, 64})
    public static int computeMaxInFlight = 8;

    @ConfigInfo(name = "compute_cache_size",
            comments = "共享计算 LRU 缓存容量（条目数）。",
            range = {16, 65536})
    public static int computeCacheSize = 1024;

    @ConfigInfo(name = "compute_cache_ttl_seconds",
            comments = "共享计算缓存 TTL（秒）。",
            range = {1, 86400})
    public static int computeCacheTtlSeconds = 300;

    @ConfigInfo(name = "compute_timeout_ms",
            comments = "共享计算执行超时（毫秒）。",
            range = {100, 60000})
    public static int computeTimeoutMs = 5000;

    // ── 区块智能 ─────────────────────────────────────────────

    @ConfigInfo(name = "chunk_prediction_enabled",
            comments = "启用保守的区块需求预测与 Moonrise 异步预取。",
            range = {})
    public static boolean chunkPredictionEnabled = true;

    @ConfigInfo(name = "chunk_prediction_aggressive",
            comments = "激进预取模式：更高频率、更大半径并常开邻近预热。惰性（false）只沿预测移动方向预取。",
            range = {})
    public static boolean chunkPredictionAggressive = false;

    @ConfigInfo(name = "chunk_prediction_radius_chunks",
            comments = "围绕预测区块的预取半径（钳制到 [0, 8]）。",
            range = {0, 8})
    public static int chunkPredictionRadiusChunks = 2;

    @ConfigInfo(name = "chunk_prediction_lookahead_chunks",
            comments = "沿移动方向提前预测多少个区块（钳制到 [0, 8]）。",
            range = {0, 8})
    public static int chunkPredictionLookaheadChunks = 2;

    @ConfigInfo(name = "chunk_prediction_interval_ticks",
            comments = "每名玩家至多每 N 个 region tick 运行一次预测。",
            range = {1, 200})
    public static int chunkPredictionIntervalTicks = 20;

    @ConfigInfo(name = "chunk_prediction_max_tracked_per_player",
            comments = "每玩家三态区块追踪的 LRU 容量。",
            range = {64, 8192})
    public static int chunkPredictionMaxTrackedPerPlayer = 512;

    @ConfigInfo(name = "chunk_state_push_interval_ticks",
            comments = "向客户端推送 CHUNK_STATE_UPDATE 的节流间隔（tick）。",
            range = {1, 400})
    public static int chunkStatePushIntervalTicks = 20;

    // ── 媒体 ─────────────────────────────────────────────────

    @ConfigInfo(name = "media_enabled",
            comments = "接受来自 Nexus 客户端的媒体播放控制。",
            range = {})
    public static boolean mediaEnabled = true;

    @ConfigInfo(name = "media_max_tracks_per_player",
            comments = "每名玩家同时播放的媒体音轨上限。",
            range = {1, 64})
    public static int mediaMaxTracksPerPlayer = 32;

    // ── 事件 / 通知 / 资源包 / 透传 ─────────────────────────

    @ConfigInfo(name = "event_enabled",
            comments = "接受客户端事件帧并分发给已注册的处理器。",
            range = {})
    public static boolean eventEnabled = true;

    @ConfigInfo(name = "notify_enabled",
            comments = "允许向 Nexus 客户端发送服务器端结构化通知。",
            range = {})
    public static boolean notifyEnabled = true;

    @ConfigInfo(name = "resource_pack_enabled",
            comments = "启用 Nexus 资源包元数据推送以及进度/结果回执。",
            range = {})
    public static boolean resourcePackEnabled = true;

    @ConfigInfo(name = "resource_pack_max_packs_per_player",
            comments = "每名玩家同时跟踪的已推送资源包上限。",
            range = {1, 64})
    public static int resourcePackMaxPacksPerPlayer = 8;

    @ConfigInfo(name = "passthrough_enabled",
            comments = "启用插件自定义的基于 Nexus 的双向字节通道。",
            range = {})
    public static boolean passthroughEnabled = true;

    // ── 内容注册表 / 渲染协作 ───────────────────────────────

    @ConfigInfo(name = "render_enabled",
            comments = "启用内容注册表下发与渲染预加载（REGISTRY_DELTA / RENDER_PRELOAD / RENDER_ACK）。"
                    + "默认关闭：仅在需要客户端 mod 识别自定义内容（如 CraftEngine 物品）时开启。",
            range = {})
    public static boolean renderEnabled = false;

    @ConfigInfo(name = "render_preload_max_ids",
            comments = "握手后单次预加载请求包含的最大内容 id 数（钳制到 [1, 4096]）。",
            range = {1, 4096})
    public static int renderPreloadMaxIds = 256;
}
