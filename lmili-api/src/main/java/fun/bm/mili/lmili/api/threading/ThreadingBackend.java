package fun.bm.mili.lmili.api.threading;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Threading 后端 SPI —— server-side 实现，plugin 端只通过 {@link Threading} 静态访问。
 *
 * <p>实现类在 server-side（{@code lmili-server/.../observability} 或类似位置）。
 */
public interface ThreadingBackend {

    @NotNull PluginExecutor executor(@NotNull PluginThreadSpec spec);

    @NotNull PluginScheduler scheduler(@NotNull PluginThreadSpec spec);

    @NotNull StructuredConcurrency scope();

    /**
     * 当前 server 的 {@code MiliScheduler}（plugin 受限代理），null 表示不可用。
     */
    @Nullable Object miliScheduler();

    /**
     * plugin-facing 区域任务调度器 facade。
     */
    @NotNull PluginRegionScheduler regionScheduler();

    /**
     * 当前 LMili 版本号。
     */
    @NotNull String version();

    /**
     * SchedulerMetrics（plugin-facing；null = 不可用）。
     */
    @Nullable Object snapshotMetrics();

    /**
     * LongTailEvent 流（plugin-facing；null = 不可用）。
     */
    @Nullable Object longTailEvents();

    /**
     * 关闭后端（卸载所有 plugin executor）。仅 shutdown 时调用。
     */
    void shutdown();

    /**
     * 释放指定插件占用的全部线程资源（executor / scheduler 池）。
     *
     * <p>默认空实现以保持 SPI 向后兼容；server-side 后端会重写为真正的逐插件清理。
     * 由身份系统在本插件禁用（{@code PluginDisableEvent}）时调用，
     * 避免插件反复加载/禁用导致池缓存无限增长。</p>
     *
     * @param pluginId 目标插件的身份对象（通常 {@code PluginId}），可为 null（忽略）
     */
    default void evictPluginResources(@Nullable Object pluginId) {
        // no-op by default
    }
}
