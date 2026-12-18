package fun.bm.mili.config.modules.optimizations;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.OPTIMIZATIONS, name = "network-optimizer")
public class NetworkOptimizerConfig implements IConfigModule {
    @ConfigInfo(name = "enabled", comments = "启用网络优化器（默认禁用以保留原版网络行为）")
    public static boolean enabled = false;

    @ConfigInfo(name = "packet-compression-level", comments = "包压缩级别 (1-22, 越高压缩率越大但更慢)")
    public static int packetCompressionLevel = 3;

    @ConfigInfo(name = "max-packets-per-tick-per-player", comments = "每个玩家每tick最大发送包数 (0=无限)")
    public static int maxPacketsPerTickPerPlayer = 0;

    @ConfigInfo(name = "chunk-send-batch-size", comments = "区块发送批次大小 (增大可减少网络开销)")
    public static int chunkSendBatchSize = 5;

    @ConfigInfo(name = "entity-track-send-rate-limit", comments = "实体追踪数据包发送频率限制 (ms, 0=禁用)")
    public static long entityTrackSendRateLimitMs = 0;

    @ConfigInfo(name = "compress-batch-threshold", comments = "批量压缩包阈值 (字节, 超过此大小的批次启用压缩)")
    public static int compressBatchThreshold = 256;

    @ConfigInfo(name = "view-distance-optimization", comments = "为生电玩家优化视距发送策略")
    public static boolean viewDistanceOptimization = true;

    @ConfigInfo(name = "silent-chunk-loads", comments = "静默区块加载 (不发送多余的加载动画包)")
    public static boolean silentChunkLoads = true;

    // --- Network stability settings ---

    @ConfigInfo(name = "connection-read-timeout-seconds", comments = "玩家连接的读取超时时间（秒，原版=30）")
    public static int connectionReadTimeoutSeconds = 30;

    @ConfigInfo(name = "write-buffer-low-water-mark", comments = "Netty 写缓冲区低水位（字节，用于背压）")
    public static int writeBufferLowWaterMark = 32768;

    @ConfigInfo(name = "write-buffer-high-water-mark", comments = "Netty 写缓冲区高水位（字节，用于背压，0=禁用）")
    public static int writeBufferHighWaterMark = 65536;

    @ConfigInfo(name = "reuse-address", comments = "服务器 socket 启用 SO_REUSEADDR（便于快速重启）")
    public static boolean reuseAddress = true;

    @ConfigInfo(name = "entity-track-cache-max-size", comments = "实体追踪缓存的最大条目数，超过后强制清理（0=不限）")
    public static int entityTrackCacheMaxSize = 5000;

    // --- Join-phase burst control ---

    @ConfigInfo(name = "max-join-burst-packets", comments = "玩家加入阶段发送包数的上限，超过后限流（0=不限）")
    public static int maxJoinBurstPackets = 0;
}
