package fun.bm.mili.lmili.thread.command;

import com.mojang.logging.LogUtils;
import io.papermc.paper.threadedregions.RegionizedServer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandMap;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/**
 * 指令注册通道 —— 把<b>所有插件</b>的命令注册（{@code plugin.yml} 解析出的
 * {@link Command} 列表）从"插件 enable 当场执行"改为<b>统一调度派发</b>。
 *
 * <h3>背景（用户痛点）</h3>
 * <p>插件加载可能早于统一调度就绪：{@code STARTUP} 阶段 enable 插件时
 * {@code PluginSchedulerBridge} 尚未 init，而 Paper 会在 {@code enablePlugin} 里
 * <b>同步</b>执行 {@code commandMap.registerAll(...)}。此刻命令树的其它写入者
 * （LMili 自有命令注册、其它插件、brigadier 广播）可能正在并发操作同一棵 dispatcher，
 * 表现为"指令异常"。</p>
 *
 * <h3>做法</h3>
 * <ul>
 *   <li>注册动作先进入本队列（任意线程可调用，无锁）。</li>
 *   <li><b>未就绪</b>（{@code PluginSchedulerBridge.isReady() == false}）时只排队，
 *       等调度器就绪信号 {@link #onSchedulerReady()} 统一 flush；</li>
 *   <li><b>已就绪</b>时立即 flush。每次 flush 把队列排空并逐条投到
 *       {@link RegionizedServer#addTask}（全局 tick 线程）执行 —— 这是 LMili/Folia 下
 *       唯一的全局串行点，与 Paper"主线程注册命令"的语义一一对应，也保证与 LMili 自有
 *       命令注册（{@code RootNode}）之间串行、无并发写。</li>
 * </ul>
 *
 * <h3>生命周期</h3>
 * <p>插件卸载时其未执行的注册项被丢弃（{@link #drop(String)}），避免插件禁用后命令仍被
 * 注册。插件侧调用方式不变（仍为 {@code commandMap.registerAll}），仅调用时机被派发，
 * 属于 server-side 内部行为，<b>不新增公开 API</b>。</p>
 */
public final class CommandRegistrationDispatcher {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 待注册的指令批次（跨线程无锁队列）。 */
    private static final ConcurrentLinkedQueue<Pending> PENDING = new ConcurrentLinkedQueue<>();

    /** flush 重入保护（避免同一批次被重复投递）。 */
    private static final AtomicBoolean FLUSHING = new AtomicBoolean(false);

    /** 已成功派发的注册批次数（诊断）。 */
    private static final LongAdder DISPATCHED = new LongAdder();

    private CommandRegistrationDispatcher() {}

    /**
     * 排队一次命令注册。
     *
     * @param plugin         归属插件（用于卸载时丢弃；取其 {@code getName()}）
     * @param commandMap     目标命令映射（Paper 的 {@code CraftCommandMap}）
     * @param fallbackPrefix 命令回退前缀（通常为插件名）
     * @param commands       待注册命令（非空才入队）
     */
    public static void enqueue(final @NotNull Plugin plugin,
                               final @NotNull CommandMap commandMap,
                               final @NotNull String fallbackPrefix,
                               final @NotNull List<Command> commands) {
        if (commands == null || commands.isEmpty()) return;
        final String owner = plugin == null ? fallbackPrefix : plugin.getName();
        PENDING.add(new Pending(owner, commandMap, fallbackPrefix, List.copyOf(commands)));
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("[CommandRegistration] queued {} command(s) for {}", commands.size(), owner);
        }
        // 调度器已就绪 → 立即派发；未就绪则等 onSchedulerReady()（幂等 flush）
        if (fun.bm.mili.lmili.thread.scheduler.PluginSchedulerBridge.isReady()) {
            flush();
        }
    }

    /**
     * 调度器就绪回调（由 {@code PluginSchedulerBridge.init} 调用）：把启动期积压的
     * 注册项一次性派发掉。幂等；队列空时无副作用。
     */
    public static void onSchedulerReady() {
        if (PENDING.isEmpty()) return;
        LOGGER.info("[CommandRegistration] scheduler ready, dispatching {} pending registration(s)",
                PENDING.size());
        flush();
    }

    /**
     * 把当前队列排空并逐条投到全局 tick 线程执行。
     * 并发安全：多线程同时调用只会有一方真正 flush。
     */
    public static void flush() {
        if (!FLUSHING.compareAndSet(false, true)) {
            return;
        }
        try {
            final List<Pending> batch = new ArrayList<>();
            Pending pending;
            while ((pending = PENDING.poll()) != null) {
                batch.add(pending);
            }
            if (batch.isEmpty()) {
                return;
            }
            final RegionizedServer server = RegionizedServer.getInstance();
            for (final Pending item : batch) {
                server.addTask(() -> execute(item));
            }
            LOGGER.info("[CommandRegistration] dispatched {} registration batch(es) to the global tick thread",
                    batch.size());
        } finally {
            FLUSHING.set(false);
            // 释放窗口期内新入队的条目：继续排空（通常为空，代价极低）
            if (!PENDING.isEmpty()) {
                flush();
            }
        }
    }

    private static void execute(final @NotNull Pending item) {
        try {
            item.commandMap().registerAll(item.fallbackPrefix(), item.commands());
            DISPATCHED.increment();
            LOGGER.debug("[CommandRegistration] registered {} command(s) for {} on {}",
                    item.commands().size(), item.owner(), Thread.currentThread().getName());
        } catch (final Throwable t) {
            LOGGER.warn("[CommandRegistration] registration failed for {}",
                    item.owner(), t);
        }
    }

    /**
     * 丢弃某插件尚未执行的注册项（插件卸载时调用）。
     *
     * @return 丢弃的批次数
     */
    public static int drop(final @NotNull String bukkitPluginName) {
        if (bukkitPluginName == null) return 0;
        int dropped = 0;
        for (final Iterator<Pending> it = PENDING.iterator(); it.hasNext(); ) {
            final Pending p = it.next();
            if (bukkitPluginName.equals(p.owner())) {
                it.remove();
                dropped++;
            }
        }
        if (dropped > 0) {
            LOGGER.info("[CommandRegistration] dropped {} pending registration(s) for unloaded plugin {}",
                    dropped, bukkitPluginName);
        }
        return dropped;
    }

    /** @return 仍在队列中（未派发）的注册批次数。 */
    public static int pendingCount() {
        return PENDING.size();
    }

    /** @return 已派发执行的注册批次数（诊断用）。 */
    public static long dispatchedCount() {
        return DISPATCHED.sum();
    }

    private record Pending(@NotNull String owner,
                           @NotNull CommandMap commandMap,
                           @NotNull String fallbackPrefix,
                           @NotNull List<Command> commands) {}
}
