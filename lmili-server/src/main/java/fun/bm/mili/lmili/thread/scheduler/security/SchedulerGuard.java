package fun.bm.mili.lmili.thread.scheduler.security;

import com.mojang.logging.LogUtils;
import fun.bm.mili.lmili.api.LMili;
import fun.bm.mili.lmili.api.identity.PluginId;
import fun.bm.mili.lmili.api.identity.PluginIdentity;
import fun.bm.mili.lmili.api.identity.PluginIdentityManager;
import fun.bm.mili.lmili.api.identity.PluginRuntimeContext;
import fun.bm.mili.lmili.api.identity.PluginStatus;
import fun.bm.mili.lmili.api.identity.PluginType;
import fun.bm.mili.lmili.api.identity.ResourceQuota;
import fun.bm.mili.lmili.api.identity.SchedulerDomain;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 统一调度守卫 —— 所有进入权威调度器的任务的<b>唯一准入决策点</b>。
 *
 * <p>Mili start - fix: 本类的存在是为了堵住「其他组件污染统一任务管理器」的路径。
 * 改造前，准入规则散落在 {@code PluginSchedulerBridge}（插件 API）、
 * {@code BukkitSchedulerBridge}（兼容桥）与各个内部提交点，且存在以下绕过口：</p>
 * <ul>
 *   <li>身份未注册（onEnable 窗口）的提交<b>完全不记账、无上限</b>，可被刷量；</li>
 *   <li>{@code lmili.system} 属主任何提交都放行、不追踪、不配额，栈扫描一旦误判
 *       就把插件任务洗成系统任务；</li>
 *   <li>Bukkit 兼容桥把「查不到属主的插件」归到 system，同上；</li>
 *   <li>{@link SchedulerDomain#maxConcurrentTasks()} 只是展示值，从不参与判定。</li>
 * </ul>
 *
 * <p>守卫把三类「无法归属到正常 runtime context」的属主也纳入<b>受限名额</b>：
 * provisional（未注册）、system（内部共享属主）、anonymous（兼容桥来源的未知属主）。
 * 每类都有硬上限与结构化审计计数，超限即拒绝并留痕，而不是静默放行。</p>
 *
 * <p><b>不做排队等待</b>：与既有准入不变量一致 —— 拒绝就立即抛
 * {@link SecurityException}，绝不阻塞调用线程（适配层常 {@code future.join()}，
 * 阻塞即死锁）。</p>
 */
public final class SchedulerGuard {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 提交来源，决定未知属主归入哪一类受限名额。 */
    public enum Source {
        /** 公共 {@code Mili.scheduler()} / UnifiedSchedulerAPI 路径。 */
        PUBLIC_API,
        /** {@code Bukkit.getScheduler()} 兼容桥路径。 */
        BUKKIT_BRIDGE,
        /** {@code forEntity} 实体任务路径。 */
        ENTITY_API,
        /** LMili 内部组件（Nexus compute、IO 等）直接提交。 */
        INTERNAL
    }

    /** 本次准入实际占用的受限名额类型。 */
    public enum Reservation {
        /** 正常注册的属主：走 runtime context 配额，不占守卫名额。 */
        NONE,
        /** 身份未注册（onEnable 窗口），per-owner 限额。 */
        PROVISIONAL,
        /** lmili.system 内部共享属主，全局限额。 */
        SYSTEM,
        /** 兼容桥来源、查不到属主的提交，独立限额（不计入 system 配额）。 */
        ANONYMOUS
    }

    /**
     * 一次准入结果。{@code allowed=false} 时 {@code reason} 给出可读原因，
     * 供桥接层拼进 {@link SecurityException} 与审计日志。
     */
    public record Admission(boolean allowed,
                            @NotNull Reservation reservation,
                            @NotNull String reason,
                            boolean quotaReserved) {

        static final Admission ALLOW = new Admission(true, Reservation.NONE, "ok", false);

        /** 未预留 runtime quota 的准入（调用方需自行记账）。 */
        static Admission allow(@NotNull final Reservation reservation, @NotNull final String reason) {
            return new Admission(true, reservation, reason, false);
        }

        /** 已原子预留 runtime quota 的准入（调用方不得再调 onTaskSubmit）。 */
        static Admission allowWithQuota(@NotNull final String reason) {
            return new Admission(true, Reservation.NONE, reason, true);
        }
    }

    // ---- 限额（可用系统属性或 {@link #configure} 覆盖；默认保守宽松，避免误伤正常插件）----

    static final int DEFAULT_PROVISIONAL_LIMIT_PER_OWNER = 256;
    static final int DEFAULT_SYSTEM_INFLIGHT_LIMIT = 8192;
    static final int DEFAULT_ANONYMOUS_INFLIGHT_LIMIT = 256;

    /**
     * 读取整数系统属性（Mili start - fix）：未设置/非法时回退默认值。
     *
     * <p>提供 {@code -Dlmili.guard.provisionalPerOwner=} / {@code -Dlmili.guard.systemInflight=}
     * / {@code -Dlmili.guard.anonymousInflight=} 三个开关，便于现场按需放宽/收紧防污染阈值；
     * 传 {@code <=0} 表示该维度不限制。</p>
     */
    static int intProperty(@NotNull final String name, final int def) {
        try {
            final String raw = System.getProperty(name);
            if (raw == null || raw.isBlank()) {
                return def;
            }
            return Integer.parseInt(raw.trim());
        } catch (final Throwable t) {
            return def;
        }
    }

    private static volatile int provisionalLimitPerOwner =
            intProperty("lmili.guard.provisionalPerOwner", DEFAULT_PROVISIONAL_LIMIT_PER_OWNER);
    private static volatile int systemInflightLimit =
            intProperty("lmili.guard.systemInflight", DEFAULT_SYSTEM_INFLIGHT_LIMIT);
    private static volatile int anonymousInflightLimit =
            intProperty("lmili.guard.anonymousInflight", DEFAULT_ANONYMOUS_INFLIGHT_LIMIT);

    // ---- 运行态 ----

    /** per-owner provisional 在途数（只有 onEnable 窗口会用到，键少）。 */
    private final ConcurrentMap<PluginId, AtomicInteger> provisionalReserved = new ConcurrentHashMap<>();

    private final AtomicInteger systemReserved = new AtomicInteger();
    private final AtomicInteger anonymousReserved = new AtomicInteger();

    /** 匿名提交自上次报告以来的累计条数，用于节流告警。 */
    private final AtomicLong anonymousSinceReport = new AtomicLong();

    // ---- 审计计数 ----
    private final AtomicLong admittedRegular = new AtomicLong();
    private final AtomicLong admittedProvisional = new AtomicLong();
    private final AtomicLong admittedSystem = new AtomicLong();
    private final AtomicLong admittedAnonymous = new AtomicLong();
    private final AtomicLong deniedStatus = new AtomicLong();
    private final AtomicLong deniedQuota = new AtomicLong();
    private final AtomicLong deniedDomain = new AtomicLong();
    private final AtomicLong deniedProvisionalLimit = new AtomicLong();
    private final AtomicLong deniedSystemLimit = new AtomicLong();
    private final AtomicLong deniedAnonymousLimit = new AtomicLong();

    private SchedulerGuard() {}

    private static final SchedulerGuard INSTANCE = new SchedulerGuard();

    @NotNull
    public static SchedulerGuard getInstance() {
        return INSTANCE;
    }

    // ---- configuration ---------------------------------------------------

    /**
     * 覆盖默认限额（服务端启动装配时调用）。传 {@code <=0} 表示该维度不限制。
     * 这是「安全功能可配置」的入口，配置缺失时保持默认宽松值。
     */
    public static void configure(final int provisionalLimitPerOwner,
                                 final int systemInflightLimit,
                                 final int anonymousInflightLimit) {
        SchedulerGuard.provisionalLimitPerOwner = provisionalLimitPerOwner;
        SchedulerGuard.systemInflightLimit = systemInflightLimit;
        SchedulerGuard.anonymousInflightLimit = anonymousInflightLimit;
        LOGGER.info("[SchedulerGuard] limits configured: provisionalPerOwner={}, system={}, anonymous={}",
                provisionalLimitPerOwner, systemInflightLimit, anonymousInflightLimit);
    }

    // ---- admission -------------------------------------------------------

    /**
     * 判定一次提交是否准入，并在准入时占用对应的受限名额。
     *
     * <p>规则单一来源，桥接层不应再各自实现一份。</p>
     *
     * @param owner  提交属主（null 视为 system）
     * @param source 提交来源
     * @return 准入结果；{@code allowed=true} 时必须配套一次 {@link #release}
     */
    @NotNull
    public Admission admit(@Nullable final PluginId owner, @NotNull final Source source) {
        final PluginId id = (owner == null) ? LMili.SYSTEM_OWNER_ID : owner;

        // 1) 内部共享属主：允许但计入全局在途名额
        if (id.equals(LMili.SYSTEM_OWNER_ID)) {
            if (source == Source.BUKKIT_BRIDGE) {
                // 兼容桥查不到属主 → 不能算进 system 份额，单独限额
                return admitAnonymous();
            }
            return admitSystem();
        }

        final PluginIdentityManager mgr = LMili.getPluginIdentityManager();
        final PluginStatus status = (mgr == null) ? null : mgr.getStatus(id).orElse(null);

        // 2) 未注册（onEnable 窗口）：临时放行，但占 per-owner 名额，禁止刷量
        if (status == null) {
            return admitProvisional(id);
        }

        // 3) 已注册：lifecycle 硬门槛
        if (!status.canSchedule()) {
            return deny(id, "STATUS", "plugin " + id.value() + " in status " + status
                    + " cannot submit scheduler tasks", deniedStatus);
        }

        // 4) 已注册：实时推导的 SchedulerDomain 并发闸门（消费 maxConcurrentTasks）
        final SchedulerDomain domain = effectiveDomain(mgr, id, status);
        final PluginRuntimeContext ctx = PluginRuntimeContext.forPluginId(id);
        final int inflight = inflight(ctx);
        if (domain != null && !domain.canSubmit(inflight)) {
            return deny(id, "DOMAIN", "plugin " + id.value()
                    + " exceeded scheduler domain concurrency (" + domain.maxConcurrentTasks()
                    + "), inflight=" + inflight, deniedDomain);
        }

        // 5) 已注册：runtime context 的资源配额（quota 上限）。
        // Mili start - fix（S-07）：检查与占额合并为一次原子 CAS，杜绝并发提交同时通过、最终超额。
        if (ctx != null) {
            final ResourceQuota quota = ctx.resourceQuota();
            final int maxConcurrent = (domain != null)
                    ? domain.maxConcurrentTasks() : quota.maxConcurrentTasks();
            if (!quota.tryReserve(maxConcurrent, quota.maxQueuedTasks())) {
                return deny(id, "QUOTA", "plugin " + id.value()
                        + " exceeded resource quota (running=" + quota.tasksRunning()
                        + ", queued=" + quota.tasksQueued() + ")", deniedQuota);
            }
            admittedRegular.incrementAndGet();
            return Admission.allowWithQuota("regular admission (quota reserved)");
        }

        admittedRegular.incrementAndGet();
        return Admission.ALLOW;
    }

    /**
     * 释放一次准入占用的受限名额。必须与 {@link #admit} 配对（在任务终态回调里调用）。
     * 未占名额的 {@link Reservation#NONE} 无需调用，调用也是无副作用。
     */
    public void release(@NotNull final Reservation reservation) {
        switch (reservation) {
            case SYSTEM -> dec(systemReserved);
            case ANONYMOUS -> dec(anonymousReserved);
            case PROVISIONAL, NONE -> { /* provisional 需带 owner，见 releaseProvisional */ }
        }
    }

    /** 释放 provisional 名额（需要属主以定位 per-owner 计数）。 */
    public void releaseProvisional(@NotNull final PluginId owner) {
        final AtomicInteger counter = provisionalReserved.get(owner);
        if (counter != null) dec(counter);
    }

    private static void dec(@NotNull final AtomicInteger counter) {
        counter.updateAndGet(v -> Math.max(0, v - 1));
    }

    // ---- 受限名额实现 ----------------------------------------------------

    @NotNull
    private Admission admitProvisional(@NotNull final PluginId owner) {
        final int limit = provisionalLimitPerOwner;
        final AtomicInteger counter = provisionalReserved.computeIfAbsent(
                owner, k -> new AtomicInteger());
        while (true) {
            final int current = counter.get();
            if (limit > 0 && current >= limit) {
                return deny(owner, "PROVISIONAL_LIMIT",
                        "unregistered owner " + owner.value() + " exceeded provisional submission limit ("
                                + limit + "); possible task flood during startup",
                        deniedProvisionalLimit);
            }
            if (counter.compareAndSet(current, current + 1)) {
                break;
            }
        }
        admittedProvisional.incrementAndGet();
        return Admission.allow(Reservation.PROVISIONAL,
                "provisional admission for unregistered owner " + owner.value());
    }

    @NotNull
    private Admission admitSystem() {
        final int limit = systemInflightLimit;
        final int current = systemReserved.incrementAndGet();
        if (limit > 0 && current > limit) {
            dec(systemReserved);
            return deny(LMili.SYSTEM_OWNER_ID, "SYSTEM_LIMIT",
                    "lmili.system inflight submissions exceeded limit (" + limit + ")",
                    deniedSystemLimit);
        }
        admittedSystem.incrementAndGet();
        return Admission.allow(Reservation.SYSTEM, "system admission");
    }

    @NotNull
    private Admission admitAnonymous() {
        final int limit = anonymousInflightLimit;
        final int current = anonymousReserved.incrementAndGet();
        if (limit > 0 && current > limit) {
            dec(anonymousReserved);
            return deny(LMili.SYSTEM_OWNER_ID, "ANONYMOUS_LIMIT",
                    "bukkit-bridge anonymous submissions exceeded limit (" + limit + ")",
                    deniedAnonymousLimit);
        }
        admittedAnonymous.incrementAndGet();
        // Mili start - fix: 逐次 WARN 会在「每 tick 一个兼容桥任务」的插件下刷屏（50/s）。
        // 改为首次详报 + 每 256 条汇总一次，保留可观测性。
        final long since = anonymousSinceReport.incrementAndGet();
        if (since == 1L) {
            LOGGER.warn("[SchedulerGuard] anonymous bukkit-bridge submission admitted "
                    + "({}/{}); owner could not be resolved to a plugin identity",
                    current, limit > 0 ? limit : "∞");
        } else if (since % 256L == 0L) {
            LOGGER.warn("[SchedulerGuard] anonymous bukkit-bridge submissions still unresolved; "
                    + "{} admitted since last report (in-flight {}/{})",
                    since, current, limit > 0 ? limit : "∞");
        }
        // Mili end
        return Admission.allow(Reservation.ANONYMOUS, "anonymous bukkit-bridge admission");
    }

    @NotNull
    private static Admission deny(@NotNull final PluginId owner,
                                  @NotNull final String kind,
                                  @NotNull final String message,
                                  @NotNull final AtomicLong counter) {
        counter.incrementAndGet();
        LOGGER.warn("[SchedulerGuard] DENY {} {}", kind, message);
        return new Admission(false, Reservation.NONE, kind + ": " + message, false);
    }

    // ---- helpers ---------------------------------------------------------

    /** 当前在途（running + queued）近似值。 */
    private static int inflight(@Nullable final PluginRuntimeContext ctx) {
        if (ctx == null) return 0;
        final ResourceQuota q = ctx.resourceQuota();
        return (int) Math.min(Integer.MAX_VALUE, q.tasksRunning() + q.tasksQueued());
    }

    /**
     * 按当前 status/type 现算有效的 SchedulerDomain，而不是读构造期快照。
     *
     * <p>Mili start - fix: {@code PluginRuntimeContext} 的域是构建时一次性固化的，
     * OBSERVE→ACTIVE 迁移后仍按旧域判定。守卫在每次准入时按实时状态推导，
     * 使 {@code maxConcurrentTasks}/{@code acceptsSubmissions} 真正生效（阶段一先落地
     * 「安全相关的并发闸门」，优先级提示待队列支持后接入）。</p>
     */
    @Nullable
    private static SchedulerDomain effectiveDomain(@NotNull final PluginIdentityManager mgr,
                                                   @NotNull final PluginId id,
                                                   @NotNull final PluginStatus status) {
        final Optional<PluginIdentity> found = mgr.find(id);
        if (found.isEmpty()) return null;
        final PluginIdentity identity = found.get();

        if (identity.type() == PluginType.ADDON) {
            final Optional<PluginId> parent = identity.parentId();
            if (parent.isPresent()) {
                final PluginRuntimeContext parentCtx = PluginRuntimeContext.forPluginId(parent.get());
                if (parentCtx != null) {
                    return parentCtx.schedulerDomain();
                }
                return SchedulerDomain.forAddon(id, parent.get());
            }
            return SchedulerDomain.forActive(id);
        }

        return switch (status) {
            case ACTIVE   -> SchedulerDomain.forActive(id);
            case OBSERVE  -> SchedulerDomain.forObserve(id);
            case CONFLICT -> SchedulerDomain.forConflict(id);
            default       -> SchedulerDomain.forRejected(id);
        };
    }

    // ---- diagnostics -----------------------------------------------------

    /** 守卫计数快照，用于诊断与 {@code /pld status}。 */
    public record Snapshot(long admittedRegular,
                           long admittedProvisional,
                           long admittedSystem,
                           long admittedAnonymous,
                           long deniedStatus,
                           long deniedQuota,
                           long deniedDomain,
                           long deniedProvisionalLimit,
                           long deniedSystemLimit,
                           long deniedAnonymousLimit,
                           int provisionalInUse,
                           int systemInUse,
                           int anonymousInUse) {

        public long totalDenied() {
            return deniedStatus + deniedQuota + deniedDomain
                    + deniedProvisionalLimit + deniedSystemLimit + deniedAnonymousLimit;
        }

        @Override
        @NotNull
        public String toString() {
            return "SchedulerGuard{admittedRegular=" + admittedRegular
                    + ", admittedProvisional=" + admittedProvisional
                    + ", admittedSystem=" + admittedSystem
                    + ", admittedAnonymous=" + admittedAnonymous
                    + ", deniedStatus=" + deniedStatus
                    + ", deniedQuota=" + deniedQuota
                    + ", deniedDomain=" + deniedDomain
                    + ", deniedProvisionalLimit=" + deniedProvisionalLimit
                    + ", deniedSystemLimit=" + deniedSystemLimit
                    + ", deniedAnonymousLimit=" + deniedAnonymousLimit
                    + ", provisionalInUse=" + provisionalInUse
                    + ", systemInUse=" + systemInUse
                    + ", anonymousInUse=" + anonymousInUse + "}";
        }
    }

    @NotNull
    public Snapshot snapshot() {
        return new Snapshot(
                admittedRegular.get(), admittedProvisional.get(),
                admittedSystem.get(), admittedAnonymous.get(),
                deniedStatus.get(), deniedQuota.get(), deniedDomain.get(),
                deniedProvisionalLimit.get(), deniedSystemLimit.get(),
                deniedAnonymousLimit.get(),
                sum(provisionalReserved), systemReserved.get(), anonymousReserved.get());
    }

    private static int sum(@NotNull final ConcurrentMap<PluginId, AtomicInteger> map) {
        int total = 0;
        for (final AtomicInteger v : map.values()) total += Math.max(0, v.get());
        return total;
    }

    /** 测试/关闭时清理运行态。 */
    public static void resetForTests() {
        INSTANCE.provisionalReserved.clear();
        INSTANCE.systemReserved.set(0);
        INSTANCE.anonymousReserved.set(0);
        INSTANCE.anonymousSinceReport.set(0);
        INSTANCE.admittedRegular.set(0);
        INSTANCE.admittedProvisional.set(0);
        INSTANCE.admittedSystem.set(0);
        INSTANCE.admittedAnonymous.set(0);
        INSTANCE.deniedStatus.set(0);
        INSTANCE.deniedQuota.set(0);
        INSTANCE.deniedDomain.set(0);
        INSTANCE.deniedProvisionalLimit.set(0);
        INSTANCE.deniedSystemLimit.set(0);
        INSTANCE.deniedAnonymousLimit.set(0);
    }
}
