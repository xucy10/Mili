package fun.bm.mili.lmili.thread.resourcepack;

import com.mojang.logging.LogUtils;
import fun.bm.mili.lmili.api.identity.PluginId;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;

/**
 * 服务端资源包事件 → 各声明插件专用通道的派发器。
 *
 * <p>目前 hook 的语义点是<b>客户端对资源包请求的回包状态</b>
 * （{@link PlayerResourcePackStatusEvent}，由 game 阶段的
 * {@code ServerGamePacketListenerImpl#handleResourcePackResponse} 触发；配置阶段的推送
 * 路径未发 Bukkit 事件）。事件本身在网络线程触发，因此处理动作一律<b>不内联执行</b>，
 * 而是投递到各插件的 {@link ResourcePackThreads} 专属池。</p>
 *
 * <p>任务体刻意保持轻量且线程安全：只做计数与 debug 日志（打印真实线程名，便于验证
 * "确实跑在专用通道上"）。真正需要读写世界/发送包的重活应由插件经统一调度 API 自行提交，
 * 本通道只保证"资源包事件触发的第一落点"是插件独占线程。</p>
 */
public final class ResourcePackEvents implements Listener {

    private static final Logger LOGGER = LogUtils.getLogger();

    @EventHandler(priority = EventPriority.MONITOR)
    public void onResourcePackStatus(final @NotNull PlayerResourcePackStatusEvent event) {
        final String player = event.getPlayer().getName();
        final String status = event.getStatus().name();
        final java.util.UUID packId = event.getID();

        for (final String id : ResourcePackThreads.declaredIds()) {
            final PluginId pluginId = PluginId.tryNormalize(id);
            if (pluginId == null) {
                continue;
            }
            ResourcePackThreads.dispatch(pluginId, () -> {
                ResourcePackThreads.recordDispatched(pluginId);
                LOGGER.debug("[ResourcePack] {} player={} status={} pack={} handled on {}",
                        pluginId.value(), player, status, packId, Thread.currentThread().getName());
            });
        }
    }
}
