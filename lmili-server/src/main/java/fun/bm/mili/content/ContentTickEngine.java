package fun.bm.mili.content;

import com.mojang.logging.LogUtils;
import fun.bm.mili.api.CancellableTask;
import fun.bm.mili.api.Mili;
import fun.bm.mili.api.Scheduler;
import fun.bm.mili.api.content.ContentOrphanedException;
import fun.bm.mili.api.content.ContentTickContext;
import fun.bm.mili.api.content.ContentTickHandle;
import fun.bm.mili.api.content.ContentTickRegistration;
import fun.bm.mili.api.content.ContentTickRegistry;
import fun.bm.mili.identity.scope.PluginScopeRegistry;
import fun.bm.mili.lmili.api.LMili;
import fun.bm.mili.lmili.api.identity.PluginId;
import fun.bm.mili.lmili.api.identity.PluginRuntimeContext;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Mili start - fix：内容时间刻引擎（新增内容的专有时间刻）。
 *
 * <p>插件通过 {@code Mili.scheduler().contentTicking()} 注册一个 tick 模板并把具体坐标
 * {@code track} 进去；引擎按周期把所有被追踪的位置经统一调度（{@code forChunk}）投到各自
 * 区块所属区域的 tick 上下文执行。整条链路没有插件侧线程：周期驱动走 LMili 延迟调度，
 * 单条目执行走区域调度，属主归因、守卫准入、配额与禁用联锁全部复用既有体系。</p>
 *
 * <h2>语义</h2>
 * <ul>
 *   <li>模板必须先由 {@link ServerContentRegistry} 登记同名内容 id，否则拒绝注册。</li>
 *   <li>位置随区块卸载 / 世界卸载自动失效（孤儿计数 +1 并 untrack）；处理器抛
 *       {@link ContentOrphanedException} 同样按孤儿处理。</li>
 *   <li>单条目执行超过预算只记账（超预算计数 +1），不中断区域线程；下一轮照常进行。</li>
 *   <li>插件卸载时其模板与全部追踪位置被清理，周期任务取消。</li>
 * </ul>
 */
public final class ContentTickEngine implements ContentTickRegistry {

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final ContentTickEngine INSTANCE = new ContentTickEngine();

    public static @NotNull ContentTickEngine getInstance() {
        return INSTANCE;
    }

    /** 已注册的 tick 模板（按内容 id）。 */
    private final ConcurrentHashMap<String, Template> templates = new ConcurrentHashMap<>();

    private ContentTickEngine() {
    }

    @Override
    public @NotNull ContentTickHandle register(@NotNull final ContentTickRegistration registration) {
        Objects.requireNonNull(registration, "registration");
        final PluginId owner = requireOwner("content tick register");

        // 内容必须已在权威注册表登记，避免出现「有 tick 无定义」的下发缺口
        if (ServerContentRegistry.getInstance().findById(registration.contentId()) == null) {
            throw new IllegalArgumentException("content '" + registration.contentId()
                    + "' is not registered in Mili.contentRegistry(); register it first");
        }

        final Template template = new Template(owner, registration);
        final Template previous = this.templates.put(registration.contentId(), template);
        if (previous != null) {
            previous.cancel();
        }
        template.start();
        LOGGER.info("[ContentTick] {} registered tick template '{}' (period={}t, budget={}ms)",
                owner.value(), registration.contentId(),
                registration.periodTicks(), registration.effectiveBudgetMillis());
        return template;
    }

    @Override
    public int registrationCount() {
        return this.templates.size();
    }

    /**
     * 插件卸载/禁用：清理其全部模板与追踪位置。
     */
    public void onPluginUnloaded(@NotNull final PluginId owner) {
        final List<Template> removed = new ArrayList<>();
        this.templates.entrySet().removeIf(e -> {
            if (e.getValue().owner().equals(owner)) {
                removed.add(e.getValue());
                return true;
            }
            return false;
        });
        for (final Template t : removed) {
            t.cancel();
        }
        if (!removed.isEmpty()) {
            LOGGER.info("[ContentTick] dropped {} tick template(s) of {}", removed.size(), owner.value());
        }
    }

    /** 引擎整体诊断快照（含全部模板的追踪数与孤儿/超预算计数）。 */
    public @NotNull Stats snapshot() {
        long tracked = 0;
        long orphans = 0;
        long overBudget = 0;
        long failures = 0;
        for (final Template t : this.templates.values()) {
            tracked += t.trackedCount();
            orphans += t.orphans();
            overBudget += t.overBudget();
            failures += t.failures();
        }
        return new Stats(this.templates.size(), tracked, orphans, overBudget, failures);
    }

    public record Stats(long templates, long trackedPositions,
                        long orphaned, long overBudget, long failed) {
    }

    // ---- template -------------------------------------------------------

    /**
     * 一个内容 tick 模板 + 其追踪位置集合。实现 {@link ContentTickHandle} 以暴露
     * track / untrack / cancel 与诊断计数。
     */
    private final class Template implements ContentTickHandle {

        private final PluginId owner;
        private final String contentId;
        private final long periodMillis;
        private final long budgetMillis;
        private final ContentTickHandlerRef handler;
        /** 位置匹配谓词：返回 false 的位置本轮跳过，仍保留在追踪集合中。 */
        private final java.util.function.Predicate<ContentTickContext> matcher;

        /** 追踪位置：只保存世界名与坐标，不持有 World 强引用。 */
        private final Set<Pos> tracked = ConcurrentHashMap.newKeySet();

        private volatile CancellableTask cycle;
        private volatile boolean cancelled;

        private final java.util.concurrent.atomic.AtomicLong orphanCount =
                new java.util.concurrent.atomic.AtomicLong();
        private final java.util.concurrent.atomic.AtomicLong overBudgetCount =
                new java.util.concurrent.atomic.AtomicLong();
        private final java.util.concurrent.atomic.AtomicLong failureCount =
                new java.util.concurrent.atomic.AtomicLong();

        /** 包装 handler 以保留原始接口签名。 */
        private interface ContentTickHandlerRef {
            void handle(@NotNull ContentTickContext context) throws ContentOrphanedException;
        }

        Template(@NotNull final PluginId owner, @NotNull final ContentTickRegistration registration) {
            this.owner = owner;
            this.contentId = registration.contentId();
            // 游戏刻 → 毫秒（1 tick = 50ms）
            this.periodMillis = Math.max(1L, registration.periodTicks() * 50L);
            this.budgetMillis = registration.effectiveBudgetMillis();
            this.handler = registration.handler()::tick;
            this.matcher = registration::matches;
        }

        void start() {
            scheduleNext(0L);
        }

        private void scheduleNext(final long delayMillis) {
            if (this.cancelled) return;
            try {
                final Scheduler scheduler = Mili.scheduler();
                this.cycle = scheduler.runDelayedCancellable(this::runCycle,
                        Math.max(0L, delayMillis), TimeUnit.MILLISECONDS);
            } catch (final Throwable t) {
                if (!this.cancelled) {
                    LOGGER.warn("[ContentTick] failed to schedule cycle for '{}': {}",
                            this.contentId, t.toString());
                }
            }
        }

        /**
         * 周期驱动：把当前追踪快照逐条投到各自区块所属区域执行，然后续期。
         * 本方法运行在 LMili 异步调度线程上（虚拟线程），只做投递，不直接触碰世界状态。
         */
        private void runCycle() {
            if (this.cancelled) return;
            final Scheduler scheduler = Mili.scheduler();
            final List<Pos> snapshot;
            synchronized (this.tracked) {
                snapshot = List.copyOf(this.tracked);
            }
            for (final Pos pos : snapshot) {
                if (this.cancelled) return;
                final World world = Bukkit.getWorld(pos.worldName());
                if (world == null) {
                    orphan(pos, ContentOrphanedException.Reason.WORLD_UNLOADED);
                    continue;
                }
                try {
                    scheduler.forChunk(world, pos.chunkX(), pos.chunkZ())
                            .runAt(world, pos.chunkX(), pos.chunkZ(), ctx -> tickOne(pos, world));
                } catch (final Throwable t) {
                    // 提交被拒（属主被禁用/超配额等）：计入失败，等待下一轮重试
                    this.failureCount.incrementAndGet();
                }
            }
            scheduleNext(this.periodMillis);
        }

        /**
         * 单条目执行：校验位置有效性、执行处理器、按耗时记超预算。
         * 运行在目标区块所属区域的 tick 线程上。
         */
        private void tickOne(@NotNull final Pos pos, @NotNull final World world) {
            if (this.cancelled) return;
            if (!world.isChunkLoaded(pos.chunkX(), pos.chunkZ())) {
                orphan(pos, ContentOrphanedException.Reason.CHUNK_UNLOADED);
                return;
            }
            final ContentTickContext context =
                    new ContentTickContext(world, pos.x(), pos.y(), pos.z(), this.contentId);
            // 内容已被替换/破坏时谓词返回 false：本轮不执行，位置保持追踪，
            // 插件无需在每次破坏时手动 untrack。
            if (!this.matcher.test(context)) {
                return;
            }
            final long start = System.nanoTime();
            try {
                this.handler.handle(context);
            } catch (final ContentOrphanedException e) {
                orphan(pos, mapReason(e.getReason()));
                return;
            } catch (final Throwable t) {
                this.failureCount.incrementAndGet();
                LOGGER.warn("[ContentTick] handler '{}' failed at {}: {}",
                        this.contentId, pos, t.toString());
                return;
            }
            final long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            if (elapsedMs > this.budgetMillis) {
                this.overBudgetCount.incrementAndGet();
            }
        }

        private void orphan(@NotNull final Pos pos, @NotNull final ContentOrphanedException.Reason reason) {
            if (this.tracked.remove(pos)) {
                this.orphanCount.incrementAndGet();
            }
        }

        private static ContentOrphanedException.Reason mapReason(@NotNull final ContentOrphanedException.Reason r) {
            return switch (r) {
                case REMOVED -> ContentOrphanedException.Reason.REMOVED;
                case CHUNK_UNLOADED -> ContentOrphanedException.Reason.CHUNK_UNLOADED;
                case WORLD_UNLOADED -> ContentOrphanedException.Reason.WORLD_UNLOADED;
                default -> ContentOrphanedException.Reason.OTHER;
            };
        }

        // ---- ContentTickHandle ------------------------------------------

        @Override
        public @NotNull String contentId() {
            return this.contentId;
        }

        @Override
        public void track(@NotNull final World world, final int x, final int y, final int z) {
            Objects.requireNonNull(world, "world");
            if (this.cancelled) return;
            this.tracked.add(new Pos(world.getName(), x, y, z));
        }

        @Override
        public void untrack(@NotNull final World world, final int x, final int y, final int z) {
            Objects.requireNonNull(world, "world");
            this.tracked.remove(new Pos(world.getName(), x, y, z));
        }

        @Override
        public int trackedCount() {
            return this.tracked.size();
        }

        @Override
        public boolean cancel() {
            this.cancelled = true;
            // 从引擎索引中移除，避免已取消模板继续计入 registrationCount/snapshot；
            // 仅当映射仍指向本实例时才删除，防止误删同 id 的后续注册。
            ContentTickEngine.this.templates.remove(this.contentId, this);
            final CancellableTask c = this.cycle;
            boolean ok = false;
            if (c != null) {
                ok = c.cancel();
            }
            this.tracked.clear();
            return ok || c == null;
        }

        @Override
        public boolean isCancelled() {
            return this.cancelled;
        }

        @Override
        public boolean isDone() {
            return this.cancelled;
        }

        long orphans() { return this.orphanCount.get(); }
        long overBudget() { return this.overBudgetCount.get(); }
        long failures() { return this.failureCount.get(); }

        @NotNull PluginId owner() { return this.owner; }
    }

    private record Pos(@NotNull String worldName, int x, int y, int z) {

        int chunkX() { return x >> 4; }
        int chunkZ() { return z >> 4; }

        @Override
        public String toString() {
            return worldName + " (" + x + ',' + y + ',' + z + ")";
        }
    }

    /**
     * 解析并校验提交属主：必须是已注册且当前允许调度的插件身份。
     */
    private static @NotNull PluginId requireOwner(@NotNull final String action) {
        PluginId owner = LMili.currentOwner();
        if (owner == null) {
            owner = PluginScopeRegistry.getInstance().resolveCallerPlugin().orElse(null);
        }
        if (owner == null || owner.equals(LMili.SYSTEM_OWNER_ID)) {
            throw new SecurityException("content " + action + " must be attributed to a "
                    + "registered plugin identity (call from plugin code or bind the owner)");
        }
        final PluginRuntimeContext ctx = PluginRuntimeContext.forPluginId(owner);
        if (ctx == null || !ctx.identity().status().canSchedule()) {
            throw new SecurityException("plugin '" + owner.value() + "' cannot " + action
                    + ": status=" + (ctx == null ? "unregistered" : ctx.identity().status()));
        }
        return owner;
    }
}
