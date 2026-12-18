package fun.bm.mili.lmili.coordinator;

import com.mojang.logging.LogUtils;
import fun.bm.mili.lmili.api.coordinator.ComponentState;
import fun.bm.mili.lmili.api.coordinator.Coordinator;
import fun.bm.mili.lmili.api.coordinator.CoordinatorComponent;
import fun.bm.mili.lmili.api.coordinator.CoordinatorHealth;
import fun.bm.mili.lmili.api.LMili;
import fun.bm.mili.lmili.api.coordinator.CoordinatorSubscription;
import fun.bm.mili.lmili.api.identity.PluginId;
import fun.bm.mili.lmili.api.identity.PluginIdentityManager;
import fun.bm.mili.lmili.api.identity.PluginStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * LMili 中心协调器 —— 内部组件的统一生命周期与强交互中枢。
 *
 * <p>它解决的问题（此前散落在各处、彼此不连通）：
 * <ul>
 *   <li>组件生命周期各自为政（{@code MiliOptimizations.init} 是死代码、
 *       {@code MiliRuntime.registerModule} 零调用）；</li>
 *   <li>组件之间只能靠静态 Holder 硬耦合，无法声明依赖与能力；</li>
 *   <li>事件总线只有插件侧、server 侧零生产者；</li>
 *   <li>控制面资源（CPU/IO 预算、worker 数）没有统一的分配入口。</li>
 * </ul>
 *
 * <h3>核心能力</h3>
 * <ol>
 *   <li>依赖序生命周期 —— 按 {@link MiliComponent#dependencies()} 拓扑序启动、
 *       逆序停止；依赖缺失则该组件 FAILED，其余组件不受影响（故障隔离）。</li>
 *   <li>能力注册表 —— 组件通过 {@link CoordinatorContext#provide} 发布能力、
 *       通过 {@link MiliComponent#requires()} 声明前置能力；协调器做 fail-fast 装配校验。</li>
 *   <li>统一事件总线 —— 内部组件与插件共用一条总线；插件可订阅内部事件。</li>
 *   <li>资源分配 —— {@link #allocate} 按总量与优先级把配额分配给各组件。</li>
 * </ol>
 *
 * <h3>线程模型</h3>
 * <p>{@link #start()} / {@link #stop()} 各自在调用线程上串行执行
 * （一次只处理一个组件），组件之间不会并发启动。事件发布为同步派发。
 * 组件实现内部的后台线程须自行保证线程安全。
 *
 * @since 26.2-R0.2
 */
public final class MiliCoordinator implements Coordinator {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 事件主题：组件生命周期变化 */
    public static final String TOPIC_COMPONENT_LIFECYCLE = "component.lifecycle";
    /** 事件主题：协调器就绪 */
    public static final String TOPIC_COORDINATOR_READY = "coordinator.ready";

    private final Map<String, ComponentRuntime> components = new ConcurrentHashMap<>();
    private final Map<String, Object> capabilities = new ConcurrentHashMap<>();
    private final Map<String, ResourcePool> pools = new ConcurrentHashMap<>();

    /** 插件组件 id 前缀：与内部组件命名空间隔离，避免 id/能力冲突。 */
    private static final String PLUGIN_COMPONENT_PREFIX = "plugin.";

    /** 组件 id → 属主插件 id（仅插件注册的组件）。 */
    private final Map<String, PluginId> pluginComponentOwners = new ConcurrentHashMap<>();
    private final List<InternalSubscription<?>> subscriptions = new CopyOnWriteArrayList<>();

    private final AtomicReference<Boolean> started = new AtomicReference<>(Boolean.FALSE);
    private final AtomicLong startedAtNanos = new AtomicLong(0L);
    private final CoordinatorContext context = new CoordinatorContext(this);

    /**
     * Mili start - fix（S-17）：生命周期互斥锁。
     *
     * <p>仅有 {@code started} 的 CAS 不足以让 start/stop 并发安全：
     * stop 可能在 start 的组件循环中途把标志翻回 FALSE，随后两边同时推进，
     * 造成「协调器已停止但部分组件仍被启动」的不一致。这里把两个方法整体串行化。</p>
     */
    private final Object lifecycleLock = new Object();

    // ================= 注册 =================

    /**
     * 注册一个组件。
     *
     * <p>必须在 {@link #start()} 之前调用；重复 id 会抛异常（fail-fast，避免静默覆盖）。
     *
     * @param component 组件
     * @throws IllegalStateException id 重复
     */
    public void register(@NotNull final MiliComponent component) {
        final String id = component.id();
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("component id must not be blank");
        }
        final ComponentRuntime runtime = new ComponentRuntime(component);
        final ComponentRuntime prev = this.components.putIfAbsent(id, runtime);
        if (prev != null) {
            throw new IllegalStateException("Component already registered: " + id);
        }
        LOGGER.info("[Coordinator] Registered component '{}' (deps={})", id, component.dependencies());
    }

    /** 注销组件（未注册则忽略） */
    public void unregister(@NotNull final String id) {
        this.components.remove(id);
    }

    // ================= 第三方插件组件注册 =================

    /**
     * 注册一个<b>插件提供</b>的协调器组件（Mili start - fix）。
     *
     * <p>改造前 {@link #register} 只能由服务端装配调用，第三方插件无法把自己的子系统
     * 纳入统一生命周期/能力体系，“更多插件接入”缺少一个正式入口。本方法在
     * {@link #register} 之上加了两道约束：</p>
     * <ul>
     *   <li><b>身份门槛</b>：属主必须已注册且当前状态允许调度（防未授权组件进入统一生命周期）；</li>
     *   <li><b>命名空间隔离</b>：实际组件 id 为 {@code plugin.<owner>.<id>}，避免与内部组件冲突。</li>
     * </ul>
     *
     * <p>若协调器已启动，则注册后立即启动该组件（依赖/能力校验同内部组件，失败只标记该组件 FAILED）。
     * 插件卸载时由 {@link #unregisterPluginComponents(PluginId)} 统一停止并注销。</p>
     *
     * @throws SecurityException 属主身份不允许注册
     * @throws IllegalStateException 组件 id 冲突
     */
    public void registerPluginComponent(@NotNull final PluginId owner,
                                        @NotNull final MiliComponent component) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(component, "component");
        final PluginIdentityManager mgr = LMili.getPluginIdentityManager();
        final PluginStatus status = (mgr == null) ? null : mgr.getStatus(owner).orElse(null);
        if (status == null || !status.canSchedule()) {
            throw new SecurityException("Plugin " + owner.value() + " (status=" + status
                    + ") cannot register coordinator components");
        }
        final String key = PLUGIN_COMPONENT_PREFIX + owner.value() + "." + component.id();
        synchronized (this.lifecycleLock) {
            if (this.components.containsKey(key)) {
                throw new IllegalStateException("Component already registered: " + key);
            }
            this.register(new PluginComponent(key, component));
            this.pluginComponentOwners.put(key, owner);

            final ComponentRuntime runtime = this.components.get(key);
            if (this.started.get() && runtime != null && runtime.state() == ComponentState.REGISTERED) {
                LOGGER.info("[Coordinator] Starting late plugin component '{}' for {}", key, owner.value());
                this.startComponent(runtime);
            }
        }
    }

    /**
     * 停止并注销某插件的全部组件（插件卸载时调用）。幂等。
     *
     * @return 实际注销的组件数
     */
    public int unregisterPluginComponents(@NotNull final PluginId owner) {
        synchronized (this.lifecycleLock) {
            final List<String> ids = new ArrayList<>();
            this.pluginComponentOwners.forEach((id, o) -> { if (o.equals(owner)) ids.add(id); });
            // Mili start - fix（S-19）：按依赖逆拓扑序停止，被依赖者后停；
            // ConcurrentHashMap 遍历顺序不保证依赖关系，可能先停掉依赖提供方。
            final Set<String> idSet = new HashSet<>(ids);
            final List<ComponentRuntime> stopOrder = new ArrayList<>();
            for (final ComponentRuntime runtime : this.resolveStartOrder()) {
                if (idSet.contains(runtime.id())) {
                    stopOrder.add(runtime);
                }
            }
            Collections.reverse(stopOrder);

            int removed = 0;
            for (final ComponentRuntime runtime : stopOrder) {
                final String id = runtime.id();
                this.components.remove(id);
                this.pluginComponentOwners.remove(id);
                removed++;
                if (runtime.state() != ComponentState.STARTED) {
                    continue;
                }
                runtime.state(ComponentState.STOPPING);
                try {
                    runtime.component.onStop(this.context);
                    runtime.state(ComponentState.STOPPED);
                    runtime.clearStarted();
                    LOGGER.info("[Coordinator] Stopped plugin component '{}'", id);
                } catch (final Throwable t) {
                    runtime.state(ComponentState.FAILED);
                    LOGGER.warn("[Coordinator] Plugin component '{}' failed to stop", id, t);
                }
            }
            return removed;
        }
    }

    /**
     * 统计某插件当前注册的组件数（诊断用）。
     */
    public int pluginComponentCount(@NotNull final PluginId owner) {
        int n = 0;
        for (final PluginId o : this.pluginComponentOwners.values()) {
            if (o.equals(owner)) n++;
        }
        return n;
    }

    /** 包装插件组件：id 使用命名空间键，其余全部委托原组件。 */
    private record PluginComponent(String key, MiliComponent delegate) implements MiliComponent {
        @Override public String id() { return key; }
        @Override public Set<String> dependencies() { return delegate.dependencies(); }
        @Override public Set<String> requires() { return delegate.requires(); }
        @Override public Set<String> provides() { return delegate.provides(); }
        @Override public void onStart(CoordinatorContext ctx) throws Exception { delegate.onStart(ctx); }
        @Override public void onStop(CoordinatorContext ctx) { delegate.onStop(ctx); }
        @Override public String healthDetail() { return delegate.healthDetail(); }
    }

    // ================= 生命周期 =================

    /**
     * 按依赖拓扑序启动全部组件。
     *
     * <p>幂等：重复调用直接返回。
     *
     * <p>单个组件启动失败只影响它自己（标记 FAILED）及其依赖者；其它组件继续启动。
     */
    public void start() {
        synchronized (this.lifecycleLock) {
        if (!this.started.compareAndSet(Boolean.FALSE, Boolean.TRUE)) {
            return;
        }
        this.startedAtNanos.set(System.nanoTime());

        final List<ComponentRuntime> order = this.resolveStartOrder();
        LOGGER.info("[Coordinator] Starting {} components (order={})", order.size(),
                order.stream().map(ComponentRuntime::id).toList());

        for (final ComponentRuntime runtime : order) {
            this.startComponent(runtime);
        }

        final CoordinatorHealth health = this.health();
        LOGGER.info("[Coordinator] Started: {}/{} components OK, {} failed",
                health.started(), health.total(), health.failed());
        this.publish(TOPIC_COORDINATOR_READY, new Coordinator.CoordinatorReadyEvent(order.size(), health));
        }
    }

    /**
     * 逆序停止全部已启动组件。
     *
     * <p>幂等：重复调用直接返回。单个组件停止异常只记录日志，不影响其它组件停止。
     */
    public void stop() {
        synchronized (this.lifecycleLock) {
        if (!this.started.compareAndSet(Boolean.TRUE, Boolean.FALSE)) {
            return;
        }
        // 逆拓扑序停止：被依赖者先停
        final List<ComponentRuntime> order = new ArrayList<>(this.resolveStartOrder());
        Collections.reverse(order);

        for (final ComponentRuntime runtime : order) {
            final ComponentState state = runtime.state();
            if (state != ComponentState.STARTED) {
                continue;
            }
            runtime.state(ComponentState.STOPPING);
            try {
                runtime.component.onStop(this.context);
                runtime.state(ComponentState.STOPPED);
                runtime.clearStarted();
                LOGGER.info("[Coordinator] Stopped component '{}'", runtime.id());
                this.publishLifecycle(runtime, ComponentState.STOPPED, null);
            } catch (Throwable t) {
                // 停止失败只记录 —— 关服路径必须尽力完成所有组件的停止
                runtime.state(ComponentState.FAILED);
                runtime.detail("stop failed: " + t);
                LOGGER.warn("[Coordinator] Component '{}' failed to stop", runtime.id(), t);
                this.publishLifecycle(runtime, ComponentState.FAILED, "stop failed: " + t);
            }
        }
        // 缺口接入：clearSubscriptions() 此前零调用 —— 关服后残留的内部订阅
        // 会让监听器无法被 GC，且 stop 之后不应再向已停止的组件派发事件。
        this.clearSubscriptions();
        this.startedAtNanos.set(0L);
        LOGGER.info("[Coordinator] Stopped");
        }
    }

    /** 启动单个组件（含依赖校验与失败隔离） */
    private void startComponent(final ComponentRuntime runtime) {
        final MiliComponent component = runtime.component;
        final String id = runtime.id();

        // 依赖校验：声明的依赖组件必须已成功启动
        final Set<String> deps = component.dependencies();
        for (final String dep : deps) {
            final ComponentRuntime depRuntime = this.components.get(dep);
            if (depRuntime == null) {
                this.failComponent(runtime, "missing dependency component: " + dep);
                return;
            }
            if (depRuntime.state() != ComponentState.STARTED) {
                this.failComponent(runtime, "dependency not started: " + dep + " (" + depRuntime.state() + ")");
                return;
            }
        }

        // 能力校验：前置能力必须已注册
        final Set<String> requires = component.requires();
        for (final String capability : requires) {
            if (!this.capabilities.containsKey(capability)) {
                this.failComponent(runtime, "missing required capability: " + capability);
                return;
            }
        }

        runtime.state(ComponentState.STARTING);
        this.publishLifecycle(runtime, ComponentState.STARTING, null);
        try {
            component.onStart(this.context);
            runtime.state(ComponentState.STARTED);
            runtime.markStarted();
            runtime.detail(component.healthDetail());
            LOGGER.info("[Coordinator] Started component '{}'", id);
            this.publishLifecycle(runtime, ComponentState.STARTED, runtime.detail());
        } catch (Throwable t) {
            // Mili start - fix（S-18）：onStart 可能已经创建了部分资源（线程/池/句柄），
            // 必须给组件一个明确的回滚机会，否则会残留。失败本身仍只影响该组件。
            try {
                component.onRollback(this.context);
            } catch (Throwable rt) {
                LOGGER.warn("[Coordinator] Component '{}' rollback after start failure also failed", id, rt);
            }
            // 故障隔离：单个组件启动失败不拖垮其它组件
            this.failComponent(runtime, "start failed: " + t);
            LOGGER.warn("[Coordinator] Component '{}' failed to start", id, t);
        }
    }

    private void failComponent(final ComponentRuntime runtime, final String reason) {
        runtime.state(ComponentState.FAILED);
        runtime.detail(reason);
        runtime.clearStarted();
        this.publishLifecycle(runtime, ComponentState.FAILED, reason);
    }

    private void publishLifecycle(final ComponentRuntime runtime,
                                  final ComponentState state,
                                  final String detail) {
        try {
            this.publish(TOPIC_COMPONENT_LIFECYCLE,
                    new Coordinator.ComponentLifecycleEvent(runtime.id(), state, detail));
        } catch (Throwable t) {
            LOGGER.warn("[Coordinator] Failed to publish lifecycle event for '{}'", runtime.id(), t);
        }
    }

    /**
     * 计算启动顺序（依赖拓扑序）。
     *
     * <p>使用深度优先 + 环检测；存在环时，被环内组件按 id 字典序追加到末尾（不丢组件），
     * 并记录 WARN —— 环是配置错误，但不应导致其它组件无法启动。
     */
    private List<ComponentRuntime> resolveStartOrder() {
        final Map<String, ComponentRuntime> byId = new TreeMap<>(this.components);
        final List<ComponentRuntime> order = new ArrayList<>(byId.size());
        final Set<String> emitted = new HashSet<>();
        final Deque<String> stack = new ArrayDeque<>();

        for (final String id : byId.keySet()) {
            this.visit(id, byId, emitted, order, stack, new HashSet<>());
        }
        return order;
    }

    private void visit(final String id,
                        final Map<String, ComponentRuntime> byId,
                        final Set<String> emitted,
                        final List<ComponentRuntime> order,
                        final Deque<String> stack,
                        final Set<String> onStack) {
        if (emitted.contains(id)) {
            return;
        }
        if (!onStack.add(id)) {
            // 依赖成环：记录并跳过（不递归展开）
            LOGGER.warn("[Coordinator] Dependency cycle detected involving '{}' (stack={})", id, stack);
            return;
        }
        stack.push(id);
        final ComponentRuntime runtime = byId.get(id);
        if (runtime != null) {
            final List<String> deps = new ArrayList<>(runtime.component.dependencies());
            Collections.sort(deps);
            for (final String dep : deps) {
                if (byId.containsKey(dep)) {
                    this.visit(dep, byId, emitted, order, stack, onStack);
                }
            }
        }
        stack.pop();
        onStack.remove(id);
        if (emitted.add(id) && runtime != null) {
            order.add(runtime);
        }
    }

    // ================= 能力注册表 =================

    /**
     * 注册能力实例（同名覆盖时记录 WARN）。
     *
     * @param capability 能力标识
     * @param instance   能力实例
     */
    public void provideCapability(@NotNull final String capability, @NotNull final Object instance) {
        final Object prev = this.capabilities.put(capability, instance);
        if (prev != null && prev != instance) {
            LOGGER.warn("[Coordinator] Capability '{}' overridden (previous={})",
                    capability, prev.getClass().getSimpleName());
        }
    }

    /** 获取能力实例（未注册返回 null） */
    @Nullable
    public Object findCapability(@NotNull final String capability) {
        return this.capabilities.get(capability);
    }

    /** 已注册能力名（只读快照） */
    @NotNull
    public Set<String> capabilityNames() {
        return Set.copyOf(this.capabilities.keySet());
    }

    // ================= 事件总线 =================

    /**
     * 发布强类型事件（同步派发）。
     *
     * <p>单个订阅者抛异常被隔离并记录，不影响其它订阅者与发布者。
     *
     * <p>同时转发到插件事件总线：这补上了此前"插件事件总线只有消费者、
     * 没有生产者"的缺口 —— 插件现在可以真正订阅到 server 内部的生命周期事件。
     * 转发使用 {@code LMili.SYSTEM_OWNER_ID} 作为发布者。
     *
     * @param topic   主题
     * @param payload 负载
     * @return 被通知的内部订阅者数量
     */
    public int publish(@NotNull final String topic, @NotNull final Object payload) {
        int notified = 0;
        for (final InternalSubscription<?> sub : this.subscriptions) {
            // Mili start - fix（S-16）：cancel() 后不得再派发；CopyOnWriteArrayList 的快照
            // 遍历也可能持有已取消订阅，必须逐个检查 active。
            if (!sub.isActive()) {
                continue;
            }
            if (!sub.topic.equals(topic)) {
                continue;
            }
            if (!sub.accepts(payload)) {
                continue;
            }
            try {
                sub.deliver(payload);
                notified++;
            } catch (Throwable t) {
                // 隔离：订阅者异常不影响其它订阅者
                LOGGER.warn("[Coordinator] Event listener for topic '{}' failed", topic, t);
            }
        }
        // 转发到插件侧（失败不影响内部派发）
        try {
            final fun.bm.mili.lmili.api.event.PluginEventBus bus =
                    fun.bm.mili.lmili.api.LMili.eventBus();
            if (bus != null) {
                bus.publish(fun.bm.mili.lmili.api.LMili.SYSTEM_OWNER_ID, topic, payload);
            }
        } catch (Throwable t) {
            LOGGER.warn("[Coordinator] Failed to forward event '{}' to plugin bus", topic, t);
        }
        return notified;
    }

    /**
     * 订阅协调器事件（内部使用；插件走 {@link Coordinator#subscribe}）。
     */
    @NotNull
    <T> CoordinatorSubscription subscribeInternal(@NotNull final String topic,
                                                 @NotNull final Class<T> eventType,
                                                 @NotNull final Consumer<T> listener) {
        final InternalSubscription<T> sub = new InternalSubscription<>(topic, eventType, listener);
        this.subscriptions.add(sub);
        return sub;
    }

    /**
     * {@link Coordinator#subscribe} 的公开实现：插件订阅协调器事件。
     *
     * <p>与内部订阅共用同一张表；取消订阅走返回的 {@link CoordinatorSubscription}。
     */
    @Override
    @NotNull
    public <T> CoordinatorSubscription subscribe(@NotNull final String topic,
                                                @NotNull final Class<T> eventType,
                                                @NotNull final Consumer<T> listener) {
        return subscribeInternal(topic, eventType, listener);
    }

    /** 取消全部订阅（关服时调用） */
    public void clearSubscriptions() {
        this.subscriptions.clear();
    }

    /** 内部订阅实现 */
    private static final class InternalSubscription<T> implements CoordinatorSubscription {
        private final String topic;
        private final Class<T> eventType;
        private final Consumer<T> listener;
        private final AtomicReference<Boolean> active = new AtomicReference<>(Boolean.TRUE);

        InternalSubscription(final String topic, final Class<T> eventType, final Consumer<T> listener) {
            this.topic = topic;
            this.eventType = eventType;
            this.listener = listener;
        }

        String topic() {
            return this.topic;
        }

        boolean accepts(final Object payload) {
            return this.eventType.isInstance(payload);
        }

        @SuppressWarnings("unchecked")
        void deliver(final Object payload) {
            this.listener.accept((T) payload);
        }

        @Override
        public void cancel() {
            this.active.set(Boolean.FALSE);
        }

        @Override
        public boolean isActive() {
            return this.active.get();
        }
    }

    // ================= 资源分配 =================

    /**
     * 申请资源配额。
     *
     * <p>池未创建时按申请量足额返回（不预建池，便于按需使用）；池已创建时按总量
     * 与已分配额计算实际可分配量。
     *
     * @param resource 资源标识
     * @param amount   申请量
     * @return 实际获配量
     */
    public int allocate(@NotNull final String resource, final int amount) {
        if (amount <= 0) {
            return 0;
        }
        final ResourcePool pool = this.pools.computeIfAbsent(resource, ResourcePool::new);
        return pool.allocate(amount);
    }

    /**
     * 创建一个带总量的资源池（限制该资源的总分配上限）。
     *
     * @param resource 资源标识
     * @param total    总量
     */
    public void createPool(@NotNull final String resource, final int total) {
        this.pools.compute(resource, (k, v) -> {
            if (v == null) {
                return new ResourcePool(total);
            }
            v.setTotal(total);
            return v;
        });
    }

    /** 资源池（总量 + 已分配量） */
    static final class ResourcePool {
        private final String name;
        private final AtomicLong total = new AtomicLong(Long.MAX_VALUE);
        private final AtomicLong allocated = new AtomicLong(0L);

        ResourcePool(final String name) {
            this.name = name;
        }

        ResourcePool(final long total) {
            this.name = "pool";
            this.total.set(total);
        }

        String name() {
            return this.name;
        }

        void setTotal(final long value) {
            this.total.set(value);
        }

        int allocate(final int amount) {
            // CAS 循环：保证并发下不超发
            while (true) {
                final long currentAllocated = this.allocated.get();
                final long limit = this.total.get();
                final long remaining = limit - currentAllocated;
                if (remaining <= 0L) {
                    return 0;
                }
                final int grant = (int) Math.min(amount, remaining);
                if (this.allocated.compareAndSet(currentAllocated, currentAllocated + grant)) {
                    return grant;
                }
            }
        }

        /** 释放配额（组件停止时归还） */
        void release(final int amount) {
            if (amount <= 0) {
                return;
            }
            this.allocated.addAndGet(-amount);
        }

        long allocated() {
            return this.allocated.get();
        }

        long total() {
            return this.total.get();
        }
    }

    // ================= 只读视图 =================

    @Override
    public boolean isAvailable() {
        return Boolean.TRUE.equals(this.started.get());
    }

    @Override
    @NotNull
    public List<CoordinatorComponent> components() {
        final List<CoordinatorComponent> out = new ArrayList<>(this.components.size());
        for (final ComponentRuntime runtime : this.components.values()) {
            out.add(new CoordinatorComponent(
                    runtime.id(),
                    runtime.state(),
                    Set.copyOf(runtime.component.dependencies()),
                    runtime.detail(),
                    runtime.uptimeMillis()));
        }
        out.sort((a, b) -> a.id().compareTo(b.id()));
        return Collections.unmodifiableList(out);
    }

    @Override
    @NotNull
    public Optional<CoordinatorComponent> component(@NotNull final String id) {
        final ComponentRuntime runtime = this.components.get(id);
        if (runtime == null) {
            return Optional.empty();
        }
        return Optional.of(new CoordinatorComponent(
                runtime.id(),
                runtime.state(),
                Set.copyOf(runtime.component.dependencies()),
                runtime.detail(),
                runtime.uptimeMillis()));
    }

    @Override
    @NotNull
    public CoordinatorHealth health() {
        int startedCount = 0;
        int failed = 0;
        int stopped = 0;
        for (final ComponentRuntime runtime : this.components.values()) {
            switch (runtime.state()) {
                case STARTED -> startedCount++;
                case FAILED -> failed++;
                case STOPPED -> stopped++;
                default -> {
                }
            }
        }
        final long uptime = this.startedAtNanos.get() == 0L
                ? 0L
                : (System.nanoTime() - this.startedAtNanos.get()) / 1_000_000L;
        return new CoordinatorHealth(this.components.size(), startedCount, failed, stopped, uptime);
    }

    /** 组件运行时记录（内部诊断用） */
    @NotNull
    Map<String, ComponentRuntime> runtimes() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(this.components));
    }
}
