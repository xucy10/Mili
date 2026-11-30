package fun.bm.mili.nexus.chunk;

import fun.bm.mili.lmili.thread.regiontick.RegionTickContext;
import fun.bm.mili.nexus.server.NexusManager;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import net.minecraft.server.level.ServerLevel;

/**
 * 区域 tick 线程侧的静态钩子门面。
 *
 * <p>存在意义：{@code EntityTickDispatcher}（区域 tick 热路径）只依赖本包内的
 * 静态方法，避免在热路径上解引用可能为 {@code null} 的会话管理器；
 * 真正逻辑仍在 {@link NexusChunkIntelligence}。
 */
public final class NexusChunkIntelligenceHooks {

    private NexusChunkIntelligenceHooks() {
    }

    /** 预测是否可用（管理器已启动且配置开启）。 */
    public static boolean isPredictionRunning() {
        final NexusManager manager = NexusManager.get();
        return manager != null && manager.isEnabled()
                && manager.chunkIntelligence() != null
                && manager.chunkIntelligence().isRunning();
    }

    /** 触发一次区域预测扫描；内部自做异常隔离。 */
    public static void onRegionTick(final ServerLevel level, final RegionizedWorldData data,
                                    final RegionTickContext context) {
        final NexusManager manager = NexusManager.get();
        if (manager == null || manager.chunkIntelligence() == null) {
            return;
        }
        manager.chunkIntelligence().onRegionTick(level, data, context);
    }
}
