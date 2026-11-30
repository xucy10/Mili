package fun.bm.mili.lmili.thread.resourcepack;

import com.mojang.logging.LogUtils;
import fun.bm.mili.lmili.api.identity.PluginId;
import fun.bm.mili.lmili.thread.scheduler.execute.VirtualThreadPool;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.LongAdder;

/**
 * 资源包专用线程通道 —— 为声明了 {@code "resourcePack": true} 的插件提供<b>独占</b>的
 * per-plugin 虚拟线程池，并把服务端资源包事件派发到该通道执行。
 *
 * <h3>背景（用户痛点）</h3>
 * <p>有些插件需要在资源包事件（推送 / 客户端回包状态）里做自定义工作（压缩、校验、
 * 动态下发、打包缓存…）。这些工作若跑在触发事件的线程上，会阻塞网络线程或全局 tick
 * 线程；若插件自行 {@code new Thread()} 又绕过 LMili 的调度与生命周期管理。</p>
 *
 * <h3>行为</h3>
 * <ul>
 *   <li><b>自动识别</b>：插件在 {@code lmili.json} 中声明 {@code "resourcePack": true}
 *       即被识别；未声明的插件不会获得通道（也不产生任何线程）。</li>
 *   <li><b>专用线程</b>：每个声明插件在 enable 时创建 {@code ResourcePack-<pluginId>}
 *       虚拟线程池（{@link VirtualThreadPool}），不晚于第一次资源包事件。</li>
 *   <li><b>生命周期一致</b>：插件 disable 时池被移除并关闭（与
 *       {@code Threading.backend().evictPluginResources} 同一条卸载路径）。</li>
 *   <li><b>事件派发</b>：{@link ResourcePackEvents} 监听
 *       {@code PlayerResourcePackStatusEvent}，对每个声明插件投递一个处理任务到其专属池，
 *       任务体只做观测计数 + 调试日志，不在池里触碰世界状态（线程安全）。</li>
 * </ul>
 *
 * <h3>不新增公开 API</h3>
 * <p>本类是 server-side 内部设施：插件侧不需要调用它。插件的自定义资源包工作仍然通过
 * 既有的统一调度设施（{@code Mili.scheduler()} / {@code Threading}）提交，由 LMili
 * 分发到统一调度；本通道只负责"资源包事件"这一类触发的专用落点。</p>
 */
public final class ResourcePackThreads {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 线程名前缀：线程形如 {@code ResourcePack-<pluginId>-<n>}。 */
    public static final String NAME_PREFIX = "ResourcePack-";

    /** plugin id -> 独占虚拟线程池。 */
    private static final ConcurrentMap<String, VirtualThreadPool> POOLS = new ConcurrentHashMap<>();

    /** plugin id -> 已派发的资源包事件数（诊断用）。 */
    private static final ConcurrentMap<String, LongAdder> EVENTS = new ConcurrentHashMap<>();

    private ResourcePackThreads() {}

    /** @return 该插件是否申请了资源包专用通道（即池已创建）。 */
    public static boolean isDeclared(final @NotNull PluginId id) {
        return id != null && POOLS.containsKey(id.value());
    }

    /**
     * 插件 enable 时调用：为声明 {@code "resourcePack": true} 的插件创建专用池。
     * 幂等；重复 enable 不会重建池。
     */
    public static void onPluginEnabled(final @NotNull PluginId id) {
        if (id == null) return;
        final String key = id.value();
        POOLS.computeIfAbsent(key, k -> {
            final VirtualThreadPool pool = new VirtualThreadPool(NAME_PREFIX + key);
            LOGGER.info("[ResourcePack] dedicated thread channel ready for {}", key);
            return pool;
        });
    }

    /**
     * 插件 disable 时调用：移除并关闭该插件的专用池（含等待未执行完的任务收尾）。
     * 幂等；未声明通道的插件无副作用。
     */
    public static void onPluginDisabled(final @NotNull PluginId id) {
        if (id == null) return;
        final String key = id.value();
        final VirtualThreadPool pool = POOLS.remove(key);
        if (pool != null) {
            try {
                pool.shutdown();
                LOGGER.info("[ResourcePack] dedicated thread channel closed for {}", key);
            } catch (final Throwable t) {
                LOGGER.warn("[ResourcePack] failed to close channel for {}", key, t);
            }
        }
        EVENTS.remove(key);
    }

    /**
     * 把一个资源包相关工作投递到该插件的专用通道。
     *
     * <p>若插件未声明通道（池不存在），任务不会被静默丢弃——记录 warn 并<b>不执行</b>，
     * 避免"没声明却悄悄在错误线程跑起来"的隐性时序问题。返回 {@code null} 表示未派发。</p>
     *
     * @return 派发句柄；未声明通道时为 {@code null}
     */
    public static Future<?> dispatch(final @NotNull PluginId id, final @NotNull Runnable work) {
        if (id == null || work == null) return null;
        final VirtualThreadPool pool = POOLS.get(id.value());
        if (pool == null) {
            LOGGER.warn("[ResourcePack] no dedicated channel for {} (plugin did not declare "
                    + "\"resourcePack\": true in lmili.json); task dropped", id.value());
            return null;
        }
        return pool.submit(() -> {
            try {
                work.run();
            } catch (final Throwable t) {
                LOGGER.warn("[ResourcePack] task failure on channel {}", id.value(), t);
            }
        });
    }

    /**
     * 记录一次"已派发事件"计数（诊断：证明事件确实落在了专用通道上）。
     * 仅用于日志/诊断输出，计数精度无要求。
     */
    public static void recordDispatched(final @NotNull PluginId id) {
        if (id == null) return;
        EVENTS.computeIfAbsent(id.value(), k -> new LongAdder()).increment();
    }

    /** @return 该插件累计派发的资源包事件数。 */
    public static long dispatchedEvents(final @NotNull PluginId id) {
        if (id == null) return 0L;
        final LongAdder c = EVENTS.get(id.value());
        return c == null ? 0L : c.sum();
    }

    /** @return 当前已声明通道的插件 id 快照（遍历用）。 */
    public static @NotNull List<String> declaredIds() {
        return new ArrayList<>(POOLS.keySet());
    }

    /** @return 活跃通道数量（诊断用）。 */
    public static int activeChannelCount() {
        return POOLS.size();
    }
}
