package fun.bm.mili;

import org.bukkit.plugin.Plugin;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Mili 优化栈的自引导入口。
 * <p>
 * Mili 是服务端核心而非 Bukkit 插件，没有插件 onEnable 可以挂载优化栈初始化。
 * 这里采用与 Folia 区域模型兼容的最小方案：由补丁在 {@code ServerLevel.tick}
 * （区域 tick 线程）调用 {@link #ensureScheduled()}；第一次调用时把
 * {@link MiliOptimizations#init(Plugin)} 提交到<b>全局 region 线程</b>执行一次。
 * <p>
 * 为什么必须等到区域 tick：世界加载完成后才会有区域 tick，此时
 * {@code VillagerOptimizer} 等需要遍历世界的子系统才能看到真实世界列表；
 * 而首次调用发生在某个区域线程上，初始化动作本身不能在该线程执行
 * （它只拥有一个 region 的所有权），因此转发到全局 region 线程。
 * <p>
 * 提交失败（调度器尚未就绪）会清除守卫以便下一个 tick 重试；提交成功后的
 * 初始化异常不重试——{@code init} 自身幂等，重复调用只会静默 no-op 并刷日志，
 * 因此以 SEVERE 日志作为排查信号。
 */
public final class MiliBootstrap {

    private static final Logger LOGGER = Logger.getLogger("Mili");

    /** 保证只有一个区域线程提交引导任务。 */
    private static final AtomicBoolean SCHEDULED = new AtomicBoolean();

    private MiliBootstrap() {}

    /**
     * 由 ServerLevel.tick 每个区域 tick 调用；未引导时提交一次全局引导任务。
     * 任何时候都必须可在区域线程上安全调用（无世界访问、无阻塞）。
     */
    public static void ensureScheduled() {
        if (!SCHEDULED.compareAndSet(false, true)) {
            return;
        }
        try {
            // Mili 是服务端核心：内部桩插件是唯一可用且 isEnabled() == true 的 Plugin 实例，
            // Leaves 的内部调度任务也使用同一实例。
            Plugin plugin = org.leavesmc.leaves.plugin.MinecraftInternalPlugin.INSTANCE;
            org.bukkit.Bukkit.getGlobalRegionScheduler().run(plugin, task -> {
                try {
                    MiliOptimizations.init(plugin);
                } catch (Throwable t) {
                    LOGGER.log(Level.SEVERE, "[Mili] Self-bootstrap failed", t);
                }
            });
        } catch (Throwable t) {
            // 提交失败才允许重试；初始化失败不重试（见类注释）
            SCHEDULED.set(false);
            LOGGER.log(Level.WARNING, "[Mili] Could not schedule self-bootstrap; will retry", t);
        }
    }
}
