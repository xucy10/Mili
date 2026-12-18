package fun.bm.mili.lmili.api.nexus;

import fun.bm.mili.lmili.api.LMili;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Nexus 插件入口 —— 取得服务端—客户端协同服务的统一门面。
 *
 * <pre>{@code
 * NexusApi nexus = Nexus.get();
 * if (nexus == null || !nexus.isAvailable()) {
 *     // Nexus 未启用：降级处理
 *     return;
 * }
 * nexus.notifications().send(player.getUniqueId(),
 *         NexusApi.NexusNotification.actionbar("已就绪", 1000));
 * }</pre>
 *
 * <p>未装配时 {@link #get()} 返回 {@code null}（不抛异常），插件必须做空值检查。
 */
public final class Nexus {

    private Nexus() {
    }

    /**
     * 当前 Nexus 门面。
     *
     * @return 门面实例；Nexus 未启用/未装配时为 {@code null}
     */
    @Nullable
    public static NexusApi get() {
        return LMili.nexus();
    }

    /** 服务是否可用。 */
    public static boolean isAvailable() {
        final NexusApi api = get();
        return api != null && api.isAvailable();
    }

    /**
     * 服务端装配门面（幂等覆盖）。由 LMili 运行时在 Nexus 组件启动时调用。
     */
    public static void install(@Nullable final NexusApi api) {
        LMili.installNexus(api);
    }

    /** 测试辅助：清空装配。 */
    public static void resetForTests() {
        LMili.installNexus(null);
    }

    /** 便捷判断：插件无需持有门面即可快速自检。 */
    public static boolean isDisabled() {
        return !isAvailable();
    }

    /** 便捷构造：动作栏通知。 */
    @NotNull
    public static NexusApi.NexusNotification actionbar(final String body, final int durationMs) {
        return NexusApi.NexusNotification.actionbar(body, durationMs);
    }
}
