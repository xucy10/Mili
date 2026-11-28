package fun.bm.mili.lmili.thread.scheduler;

import fun.bm.mili.lmili.thread.runtime.UnifiedRuntime;
import fun.bm.mili.lmili.thread.runtime.UnifiedRuntimeHolder;
import fun.bm.mili.lmili.thread.scheduler.api.MiliScheduler;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * 调度架构总览 —— 全 Mili 调度机制的<b>单一权威说明与运行时诊断入口</b>。
 *
 * <p>本类存在的唯一目的：<b>让任何读者（人类或 AI 分析）在一个文件里看到全部真相</b>，
 * 彻底消除历史上「调度器有两套」的误判。历史误判的来源包括：两个同名
 * {@code SchedulerWorker} 类（已重命名消歧）、两套并列的 work-stealing 实现、
 * 两个同名 {@code PluginScheduler} API 接口、以及未接线的 DAG executor 注册表。</p>
 *
 * <h2>权威模型（读这一段就够了）</h2>
 *
 * <h3>1. 唯一权威任务调度器：{@link MiliScheduler}</h3>
 * <ul>
 *   <li><b>接口</b>：{@code fun.bm.mili.lmili.thread.scheduler.api.MiliScheduler}</li>
 *   <li><b>唯一实现</b>：{@code MiliSchedulerImpl}（全仓唯一 {@code implements MiliScheduler}）</li>
 *   <li><b>唯一持有者</b>：{@link MiliSchedulerHolder}（单例，owner 追踪）</li>
 *   <li><b>唯一 worker 池</b>：{@code thread/scheduler/execute/SchedulerWorker}
 *       （线程名 {@code MiliScheduler-Worker-N} / tick 模式下为 {@code MiliTickThread}）</li>
 *   <li><b>唯一 work-stealing 协调器</b>：
 *       {@code thread/scheduler/execute/WorkStealingCoordinator}（region 队列 +
 *       ExecutionToken 三因素所有权校验）</li>
 *   <li><b>职责</b>：所有跨 region 任务调度 —— Folia region tick 入口、DAG 节点路由、
 *       插件任务（{@code Mili.scheduler()} / Bukkit schedulers）、跨 region 延迟转发。</li>
 * </ul>
 *
 * <h3>2. 受隔离的 region 内 slice 执行器（不是调度器）</h3>
 * <ul>
 *   <li>{@link UnifiedRuntime} + {@code UnifiedRuntimeWorker}（线程名
 *       {@code MiliRuntime-Worker-N}）+ {@code SliceWorkQueue}</li>
 *   <li><b>为什么必须独立</b>：region 内并行 chunk slice 若走共享 MiliScheduler 的
 *       region 队列，会排队到当前正在执行 region tick 的同一个 ExecutionToken 持有者
 *       后面 —— 「region tick 等 slice、slice 等 token」死锁。独立池是执行面隔离，
 *       不是第二套调度。调度决策仍全部由权威 MiliScheduler 完成。</li>
 *   <li>默认配置（{@code useVirtualThreads=true}）下走虚拟线程路径，本池待命；
 *       仅在 {@code useVirtualThreads=false && useUnifiedRuntime=true} 时承载任务。</li>
 * </ul>
 *
 * <h3>3. 控制面（不是调度器）</h3>
 * <ul>
 *   <li>{@code MiliRuntime}（{@code MiliRuntimeHolder}）—— 策略/预算/IO/压力状态机等
 *       控制面。名字带 Runtime 但不含任何任务执行线程，经
 *       {@code scheduler.bind(MiliSchedulerHolder.get())} 晚绑定权威调度器。</li>
 * </ul>
 *
 * <h3>4. 上游 Folia 壳（委托，不是并存）</h3>
 * <ul>
 *   <li>{@code io.papermc.paper.threadedregions.TickRegionScheduler} —— Folia 原生调度器
 *       已被掏空为纯委托壳（所有方法转调 {@code MiliTickRegionScheduler} → 权威
 *       MiliScheduler），无自有 worker。类名保留仅为上游兼容。</li>
 *   <li>{@code LMiliRegionScheduler} / {@code LMiliGlobalRegionScheduler} /
 *       {@code LMiliAsyncScheduler}（src/minecraft 侧）—— <b>未接线</b>的实验实现
 *       （见提交 b2cabc21 回退记录）。当前 Bukkit API 仍由上游 Folia 实现承载，
 *       这三个类不参与运行。</li>
 * </ul>
 *
 * <h3>5. chunk slice 执行体（executor，不是调度器）</h3>
 * <ul>
 *   <li>{@code RegionTickExecutor} 注册表（单例）持有一个执行体；
 *       默认为 {@code ModernDagTickExecutor}（无注册 system 时回退
 *       {@code LMiliTickExecutor}）。它只回答「一个 slice 怎么执行」，
 *       「何时/在哪执行」仍由权威调度链决定。</li>
 * </ul>
 *
 * <h2>运行时诊断</h2>
 * <p>{@link #describe()} 返回当前进程的真实装配状态（谁已创建、谁在运行、线程名前缀），
 * 供 {@code /lmili} 诊断命令、JMX 与 AI 分析直接消费。</p>
 */
public final class SchedulingArchitecture {

    /** 唯一权威调度器的接口全名（供诊断与文档交叉引用）。 */
    public static final String AUTHORITATIVE_SCHEDULER_FQN =
            "fun.bm.mili.lmili.thread.scheduler.api.MiliScheduler";

    /** 权威 worker 线程名前缀（{@code MiliSchedulerImpl} 创建）。 */
    public static final String AUTHORITATIVE_WORKER_PREFIX = "MiliTick-";

    /** 切片执行 worker 线程名前缀（UnifiedRuntime 创建，非调度器）。 */
    public static final String SLICE_WORKER_PREFIX = "MiliRuntime-Worker-";

    private SchedulingArchitecture() {}

    /**
     * 判断当前线程是否为权威调度器的 worker 线程。
     *
     * @return true 表示当前线程名以 {@link #AUTHORITATIVE_WORKER_PREFIX} 开头
     */
    public static boolean isAuthoritativeWorkerThread() {
        return Thread.currentThread().getName().startsWith(AUTHORITATIVE_WORKER_PREFIX);
    }

    /**
     * 返回当前进程的调度架构装配快照（人类/AI 可读）。
     *
     * <p>每行一个组件，格式：{@code [状态] 组件 — 角色说明}。状态取值：
     * {@code RUNNING}（已创建且在运行）、{@code CREATED}（已创建）、
     * {@code NOT-CREATED}（尚未创建）、{@code STANDBY}（已创建但当前配置下待命）。</p>
     *
     * @return 不可变的描述行列表，永不为 null
     */
    public static @NotNull List<String> describe() {
        final List<String> lines = new ArrayList<>();
        lines.add("[AUTHORITY] MiliScheduler (impl=MiliSchedulerImpl, holder=MiliSchedulerHolder) "
                + "— 唯一权威任务调度器（region tick / DAG / 插件任务 / 跨 region 转发）");
        lines.add("  worker=" + describeAuthoritative());
        lines.add("  worker-pool=WorkStealingCoordinator+RegionQueue+ExecutionToken "
                + "— 唯一 work-stealing 调度机制");
        lines.add("[EXECUTOR ] UnifiedRuntime (UnifiedRuntimeWorker/MiliRuntime-Worker-N) "
                + "— region 内并行 chunk slice 执行器（非调度器，执行面隔离）");
        lines.add("  state=" + describeSliceRuntime());
        lines.add("[CONTROL   ] MiliRuntime (MiliRuntimeHolder) — 控制面（策略/预算/IO），无执行线程");
        lines.add("[UPSTREAM  ] TickRegionScheduler(Folia) — 纯委托壳，转调 MiliTickRegionScheduler");
        lines.add("[UPSTREAM  ] LMiliRegionScheduler/LMiliGlobalRegionScheduler/LMiliAsyncScheduler "
                + "— 未接线（b2cabc21 回退），Bukkit API 由上游 Folia 实现承载");
        lines.add("[EXECUTOR  ] RegionTickExecutor registry — slice 执行体（ModernDagTickExecutor "
                + "→ LMiliTickExecutor fallback），只决定「怎么执行」不决定「何时执行」");
        return List.copyOf(lines);
    }

    private static @NotNull String describeAuthoritative() {
        final MiliScheduler s = MiliSchedulerHolder.get();
        if (s == null) {
            return "NOT-CREATED";
        }
        final String owner = MiliSchedulerHolder.getOwner();
        String pool = s.getClass().getSimpleName();
        if (s instanceof MiliSchedulerImpl impl) {
            pool = impl.getPoolName() + " (tickThreads=" + impl.isTickThreadMode() + ")";
        }
        return "RUNNING pool=" + pool + " owner=" + (owner == null ? "?" : owner);
    }

    private static @NotNull String describeSliceRuntime() {
        final UnifiedRuntime u = UnifiedRuntimeHolder.get();
        if (u == null) {
            return "NOT-CREATED";
        }
        if (!u.isRunning()) {
            return "SHUTDOWN";
        }
        return "RUNNING workers=" + u.getWorkerCount()
                + " (standby when useVirtualThreads=true)";
    }

    /**
     * 便捷方法：返回多行拼接的诊断字符串。
     *
     * @return {@link #describe()} 以换行拼接的结果
     */
    public static @NotNull String describeAsString() {
        return String.join(System.lineSeparator(), describe());
    }

    /**
     * 获取权威调度器（语法糖，等价 {@link MiliSchedulerHolder#get()}）。
     *
     * @return 共享权威调度器，可能为 null（尚未初始化）
     */
    public static @Nullable MiliScheduler authoritative() {
        return MiliSchedulerHolder.get();
    }
}
