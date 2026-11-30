package fun.bm.mili.lmili.thread.resourcepack;

import com.mojang.logging.LogUtils;
import fun.bm.mili.lmili.utils.NullPlugin;
import org.bukkit.Bukkit;
import org.slf4j.Logger;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 资源包通道引导器 —— 在启动路径上注册 {@link ResourcePackEvents}。
 *
 * <p>调用时机早于插件加载（{@code MiliCoordinatorBootstrap.install()}），因此网络线程
 * 第一次触发资源包状态事件时监听器已就位。重复调用幂等。</p>
 *
 * <p>listener 宿主使用 {@link NullPlugin#INSTANCE}（与身份系统同一模式）——服务端核心
 * 自身没有 plugin.yml，必须借一个宿主插件完成 Bukkit 事件注册；{@code NullPlugin}
 * 永远 enabled，不会被卸载，listener 与服务端同生命周期。</p>
 */
public final class ResourcePackBootstrap {

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final AtomicBoolean installed = new AtomicBoolean(false);

    private ResourcePackBootstrap() {}

    /** 注册资源包事件监听器（幂等）。 */
    public static void install() {
        if (!installed.compareAndSet(false, true)) {
            return;
        }
        try {
            Bukkit.getPluginManager().registerEvents(new ResourcePackEvents(), NullPlugin.INSTANCE);
            LOGGER.info("[ResourcePack] event dispatcher installed (channels created per declared plugin)");
        } catch (final Throwable t) {
            LOGGER.warn("[ResourcePack] failed to install event dispatcher (channel degraded)", t);
        }
    }
}
