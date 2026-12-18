package fun.bm.mili.config.modules.function;

import fun.bm.mili.config.TomlConfigData;
import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.IllegalFormatConversionExceptionWithOrigin;
import fun.bm.mili.lmili.config.flags.*;
import fun.bm.mili.lmili.enums.EnumConfigCategory;
import fun.bm.mili.lmili.enums.EnumRegionFormat;
import fun.bm.mili.lmili.runtime.RuntimeBootstrap;
import fun.bm.mili.lmili.utils.OptimizedLinearRegionFileFlusher;
import net.minecraft.server.MinecraftServer;
import org.jetbrains.annotations.Nullable;

import java.util.Set;

@ConfigClassInfo(category = EnumConfigCategory.FUNCTION, name = "region_format")
public class RegionFormatConfig implements IConfigModule {
    @HotReloadUnsupported
    @TransformedConfig(name = "format", directory = {"misc", "region_format"})
    @ConfigInfo(name = "format", allowAutoReset = false, comments = "可选值：MCA、O_LINEAR")
    public static EnumRegionFormat regionFormat = EnumRegionFormat.MCA;
    @HotReloadUnsupported
    @TransformedConfig(name = "linear_compression_level", directory = {"misc", "region_format"})
    @ConfigInfo(name = "linear_compression_level", comments = "决定 region 文件的压缩级别（仅对 O_LINEAR 生效）")
    public static int linearCompressionLevel = 1;
    @HotReloadUnsupported
    @ConfigInfo(name = "olinear_io_flush_delay_ms", comments = "当连续 n（默认 3000）毫秒没有写操作时，数据将被刷新写入 region 文件（仅对 O_LINEAR 生效）")
    public static int olinearIoFlushDelayMs = 3000;
    @HotReloadUnsupported
    @ConfigInfo(name = "olinear_io_thread_count", comments = "优化版 linear 的工作线程数（仅对 O_LINEAR 生效）")
    public static int olinearIoThreadCount = 6;
    /**
     * flusher checker 轮询周期（毫秒，仅对 O_LINEAR 生效）。默认 20ms。
     *
     * <p>调大降低空闲期的定时唤醒开销，但会推迟「空闲超时」触发的 master 同步（数据仍由
     * {@link #olinearMaxSyncAgeMs} 兜底落盘）；调小则同步更及时、轮询开销更高。
     */
    @HotReloadUnsupported
    @ConfigInfo(name = "olinear_io_check_interval_ms", comments = "flusher checker 轮询周期（毫秒，仅对 O_LINEAR 生效）。默认 20，>=5。")
    public static int olinearIoCheckIntervalMs = 20;

    /**
     * 触发 master 同步所需的最小未落盘字节数（仅对 O_LINEAR 生效）。默认 0 = 关闭。
     *
     * <p>master 同步是<b>整文件重写</b>：不管只改了几个方块还是几百个区块，都会把全量桶重新搬一遍。
     * 小批量高频写入下这是纯粹的写放大。设置该阈值后，「空闲超时」触发的同步会等到累积的未落盘数据
     * 达到该字节数；但两条硬边界不变 —— 达到 {@link #olinearMaxSyncAgeMs} 仍强制落盘（掉电丢失上限），
     * 且 swap 始终保留全部已写 sector，延后同步不会丢数据。
     *
     * <p>推荐值：区块写入频繁的服设 65536~262144（64KiB~256KiB）。
     */
    @HotReloadUnsupported
    @ConfigInfo(name = "olinear_min_dirty_bytes_before_sync", comments = "触发 master 同步的最小未落盘字节数（仅对 O_LINEAR 生效）。默认 0=关闭；建议 65536~262144。")
    public static long olinearMinDirtyBytesBeforeSync = 0L;
    @HotReloadUnsupported
    @ConfigInfo(name = "olinear_max_sync_age_ms", comments = "即使 region 仍在持续写入，超过该毫秒数也强制同步 master 文件，从而限制断电可能丢失的最近数据量（仅对 O_LINEAR 生效）。默认 15000。")
    public static int olinearMaxSyncAgeMs = 15000;

    // =====================================================================
    // Mili start - Auto-enable o_linear optimizations when regionFormat = O_LINEAR
    // ---------------------------------------------------------------------
    // 设计目标：用户只需切换 regionFormat = O_LINEAR，本类下所有优化（A1 gather read +
    //   A2 gather buffer pool + B writeChunk buffer pool + C1 跳过 fsync + D1 compact 内
    //   跳过 fsync）即自动生效，无须单独开启。
    //
    // 总开关 `linear_optimizations_enabled`（默认 true）允许高级用户一键关闭所有优化。
    // 单独开关（如 `linear_gather_read_enabled`）允许高级用户关闭单项优化。
    //
    // 所有单独开关默认值 = "优化已启用"（A1/B/D1 true；C1 false = 跳过 fsync 即优化）。
    // 单独开关仅在 regionFormat = O_LINEAR && linear_optimizations_enabled 时才生效。
    // MCA 用户：单独开关值不影响任何行为（site-level gate 跳过）。
    // =====================================================================

    /**
     * o_linear 优化总开关（仅 regionFormat = O_LINEAR 时生效）。
     * 默认 true —— 只要切换 regionFormat = O_LINEAR 即自动获得所有优化。
     * 设为 false 关闭所有优化（恢复部分原版行为；C1 force 由 olinearMaxSyncAgeMs 仍有效）。
     */
    @HotReloadUnsupported
    @ConfigInfo(name = "linear_optimizations_enabled", comments = "所有 o_linear 优化（A1/A2/B/C1/D1）的总开关。regionFormat = O_LINEAR 时自动生效。默认 true。")
    public static boolean linearOptimizationsEnabled = true;

    /**
     * Stage A1：相邻 sector 批量读（gather read）。
     * 默认 true —— O_LINEAR 用户自动启用。
     */
    @HotReloadUnsupported
    @ConfigInfo(name = "linear_gather_read_enabled", comments = "阶段 A1：把物理上连续的扇区批量读入页面缓存（仅 O_LINEAR）。默认 true。")
    public static boolean linearGatherReadEnabled = true;

    /**
     * Stage A1 调参：批量读扇区数上限。
     */
    @HotReloadUnsupported
    @ConfigInfo(name = "linear_gather_read_batch_size", comments = "阶段 A1：每次 FileChannel.read 的最大连续扇区数。默认 4。")
    public static int linearGatherReadBatchSize = 4;

    /**
     * Stage A1 调参：批量读总字节上限。
     */
    @HotReloadUnsupported
    @ConfigInfo(name = "linear_gather_read_max_batch_bytes", comments = "阶段 A1：每次批量读的最大总字节数。默认 262144（256 KiB）。")
    public static int linearGatherReadMaxBatchBytes = 262144;

    /**
     * Stage B：writeChunk chunkSectionBuilder ThreadLocal 复用池。
     * 默认 true —— O_LINEAR 用户自动启用。
     */
    @HotReloadUnsupported
    @ConfigInfo(name = "linear_write_buffer_pool_enabled", comments = "阶段 B：writeChunk 中 chunkSectionBuilder 的 ThreadLocal 缓冲池（仅 O_LINEAR）。默认 true。")
    public static boolean linearWriteBufferPoolEnabled = true;

    /**
     * Stage C1：master 文件 sync 时是否强制 fsync。
     * 默认 false（= 跳过 fsync）—— 即 C1 优化默认启用。fsync 由 olinearMaxSyncAgeMs 兜底。
     * 设为 true 恢复原版"每次 sync 都 fsync"行为（高 durability，慢）。
     * 注：本开关语义与其他优化反向：true = 原版/未优化，false = 优化版。
     */
    @HotReloadUnsupported
    @ConfigInfo(name = "linear_force_on_every_sync", comments = "阶段 C1：每次 sync 都 fsync master 文件及其父目录。默认 false（仅在 maxSyncAgeMs 触发时强制）。")
    public static boolean linearForceOnEverySync = false;

    /**
     * Stage D2：compact 触发阈值（仅调参旋钮）。
     */
    @HotReloadUnsupported
    @ConfigInfo(name = "linear_auto_compact_size_bytes", comments = "阶段 D2：flush 时触发自动 compact 的最小 swap 空闲空间（仅 O_LINEAR）。默认 1048576（1 MiB）。")
    public static long linearAutoCompactSizeBytes = 1024L * 1024L;

    /**
     * Stage D2：compact 触发相对阈值（仅调参旋钮）。
     */
    @HotReloadUnsupported
    @ConfigInfo(name = "linear_auto_compact_percent", comments = "阶段 D2：当 spareSize > trackedSectorBytes * 该比例时触发 compact（仅 O_LINEAR）。默认 0.6。")
    public static double linearAutoCompactPercent = 0.6;

    // Mili end

    @DoNotLoad
    public static OptimizedLinearRegionFileFlusher olinearFlusher = null;

    // Mili - centralized, null-safe flusher shutdown. Invoked from MinecraftServer.stopPart2()
    // (before region files are closed) and from the JVM shutdown hook (safety net). Idempotent:
    // OptimizedLinearRegionFileFlusher.shutdown() guards against double shutdown.
    public static void shutdownOlinearFlusher() {
        final OptimizedLinearRegionFileFlusher flusher = olinearFlusher;
        if (flusher != null) {
            flusher.shutdown();
        }
    }

    @Override
    public void onLoaded(TomlConfigData configInstance, @Nullable Set<Exception> exs) {
        if (exs != null) {
            for (Exception e : exs) {
                if (e instanceof IllegalFormatConversionExceptionWithOrigin) {
                    throw new RuntimeException("Invalid region format: " + ((IllegalFormatConversionExceptionWithOrigin) e).getOrigin().toString());
                }
            }
        }

        if (regionFormat == EnumRegionFormat.O_LINEAR) {
            // Mili start - AdaptiveRuntime §5.6 (D-08)：flusher 以观察者钩子方式接入反馈环。
            // createFlusherObserver() 返回延迟转发观察者（runtime 未就绪时 no-op/fail-open）；
            // onFlusherCreated() 在 flusher 创建后晚绑定到 runtime（幂等；失败不阻断启动）。
            olinearFlusher = new OptimizedLinearRegionFileFlusher(
                    olinearIoThreadCount, Math.max(5, olinearIoCheckIntervalMs),
                    olinearIoFlushDelayMs, olinearMaxSyncAgeMs,
                    RuntimeBootstrap.createFlusherObserver(), olinearMinDirtyBytesBeforeSync);
            RuntimeBootstrap.onFlusherCreated(olinearFlusher);
            // Mili end

            checkCompressionLevel();

            // we don't need to consider that it will be reloaded more than once as this config is unreloadable
            // Mili - shutdown hook is a safety net for abnormal termination; the authoritative
            // shutdown happens in MinecraftServer.stopPart2() -> shutdownOlinearFlusher().
            Runtime.getRuntime().addShutdownHook(new Thread(RegionFormatConfig::shutdownOlinearFlusher));
        }
    }

    private static void checkCompressionLevel() {
        if (RegionFormatConfig.linearCompressionLevel > 22 || RegionFormatConfig.linearCompressionLevel < 1) {
            MinecraftServer.LOGGER.error("O_LINEAR region compression level should be between 1 and 22 in config: {}", RegionFormatConfig.linearCompressionLevel);
            MinecraftServer.LOGGER.error("Falling back to compression level 1.");
            RegionFormatConfig.linearCompressionLevel = 1;
        }
    }

    // Mili start - Auto-enable helper: 是否启用 o_linear 优化总开关？
    /**
     * @return {@code true} 当且仅当 {@code regionFormat == O_LINEAR} 且 {@link #linearOptimizationsEnabled} = true。
     *   各优化 site 在调用各自的细粒度开关前先调此方法，达成"切换 regionFormat = O_LINEAR 即自动启用所有优化"。
     */
    public static boolean isLinearOptimizationsActive() {
        return linearOptimizationsEnabled && regionFormat == EnumRegionFormat.O_LINEAR;
    }
    // Mili end
}