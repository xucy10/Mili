package fun.bm.mili.lmili.coordinator;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Optional;

/**
 * 协调器上下文 —— 组件在 {@link MiliComponent#onStart} 时获得，用于与其它组件<b>强交互</b>。
 *
 * <p>提供三类能力：
 * <ol>
 *   <li><b>能力提供 / 获取</b> —— {@link #provide} / {@link #requireCapability}：
 *       组件 A 发布能力，组件 B 声明依赖并直接取用，替代散落的静态 Holder。</li>
 *   <li><b>事件发布</b> —— {@link #publish}：向统一事件总线发布强类型事件。</li>
 *   <li><b>资源分配</b> —— {@link #allocate}：向分配器申请配额（CPU/IO 预算、worker 数等）。</li>
 * </ol>
 *
 * <p><b>线程安全</b>：本类所有方法均线程安全，可在任意线程调用。
 */
public final class CoordinatorContext {

    private final MiliCoordinator coordinator;

    CoordinatorContext(final MiliCoordinator coordinator) {
        this.coordinator = coordinator;
    }

    /**
     * 发布一个能力实例（供其它组件获取）。
     *
     * <p>同名能力重复提供时<b>后者覆盖前者</b>（后启动的组件可覆盖先启动的默认实现，
     * 实现"可插拔"语义）；覆盖会记录 WARN 日志便于诊断。
     *
     * @param capability 能力标识（与 {@link MiliComponent#provides()} 一致）
     * @param instance   能力实例（非 null）
     */
    public void provide(@NotNull final String capability, @NotNull final Object instance) {
        this.coordinator.provideCapability(capability, instance);
    }

    /**
     * 获取必需的能力（不存在则抛异常）。
     *
     * @param capability 能力标识
     * @param <T>        能力类型
     * @return 能力实例
     * @throws IllegalStateException 能力未注册
     */
    @NotNull
    public <T> T requireCapability(@NotNull final String capability) {
        final Object found = this.coordinator.findCapability(capability);
        if (found == null) {
            throw new IllegalStateException("Capability not registered: " + capability);
        }
        @SuppressWarnings("unchecked")
        final T typed = (T) found;
        return typed;
    }

    /**
     * 获取可选能力（不存在返回空）。
     *
     * @param capability 能力标识
     * @param <T>        能力类型
     * @return 能力实例；未注册返回 {@link Optional#empty()}
     */
    @NotNull
    public <T> Optional<T> findCapability(@NotNull final String capability) {
        final Object found = this.coordinator.findCapability(capability);
        if (found == null) {
            return Optional.empty();
        }
        @SuppressWarnings("unchecked")
        final T typed = (T) found;
        return Optional.of(typed);
    }

    /**
     * 发布强类型事件到统一事件总线（同步派发）。
     *
     * @param topic   事件主题
     * @param payload 事件负载（非 null）
     */
    public void publish(@NotNull final String topic, @NotNull final Object payload) {
        this.coordinator.publish(topic, payload);
    }

    /**
     * 申请一份资源配额（见 {@link MiliCoordinator#allocate}）。
     *
     * @param resource 资源标识（如 {@code "olinear.io.workers"}）
     * @param amount   申请数量
     * @return 实际获配数量（受总量与优先级限制，可能小于申请值）
     */
    public int allocate(@NotNull final String resource, final int amount) {
        return this.coordinator.allocate(resource, amount);
    }

    /** 协调器引用（组件间直接协作时使用；一般通过能力获取即可） */
    @NotNull
    public MiliCoordinator coordinator() {
        return this.coordinator;
    }

    /**
     * 注册一个内部事件监听器。
     *
     * @param topic    事件主题
     * @param listener 回调
     * @param <T>      事件负载类型
     * @return 订阅句柄
     */
    @NotNull
    public <T> fun.bm.mili.lmili.api.coordinator.CoordinatorSubscription subscribe(
            @NotNull final String topic,
            @NotNull final Class<T> eventType,
            @NotNull final java.util.function.Consumer<T> listener) {
        return this.coordinator.subscribeInternal(topic, eventType, listener);
    }

    /** 便捷方法：能力是否已注册 */
    public boolean hasCapability(@NotNull final String capability) {
        return this.coordinator.findCapability(capability) != null;
    }

    /** 便捷方法：当前已注册的能力名（只读快照） */
    @NotNull
    public java.util.Set<String> capabilities() {
        return this.coordinator.capabilityNames();
    }

    /** 便捷方法：发布事件（允许 null 负载时静默忽略） */
    public void publishOrIgnore(@Nullable final String topic, @Nullable final Object payload) {
        if (topic != null && payload != null) {
            this.coordinator.publish(topic, payload);
        }
    }
}
