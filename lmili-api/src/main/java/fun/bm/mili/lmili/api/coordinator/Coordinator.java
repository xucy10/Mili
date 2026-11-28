package fun.bm.mili.lmili.api.coordinator;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * LMili 中心协调器 —— 插件与 server 内部组件之间的<b>唯一交互入口</b>。
 *
 * <p>它把 server 内部散落的组件（调度器、OLinear IO、区块系统、村民优化、
 * 观测面、身份系统……）纳入<b>统一生命周期</b>与<b>统一事件总线</b>，
 * 让插件可以：
 * <ul>
 *   <li>查询任意内部组件的运行状态与健康度（{@link #components()} / {@link #component(String)}）；</li>
 *   <li>订阅内部生命周期与运行时事件（{@link #subscribe(String, Class, Consumer)}）；</li>
 *   <li>在不直接依赖内部实现类的前提下，强交互地与组件协作。</li>
 * </ul>
 *
 * <h3>使用方式</h3>
 * <pre>{@code
 * Coordinator hub = LMili.coordinator();
 * if (hub == null || !hub.isAvailable()) {
 *     // 降级：按旧方式自行处理
 *     return;
 * }
 *
 * // 1. 观察内部组件
 * hub.components().forEach(c ->
 *     logger.info("{} -> {} ({})", c.id(), c.state(), c.detail()));
 *
 * // 2. 订阅内部事件（强类型）
 * try (CoordinatorSubscription sub = hub.subscribe(
 *         "olinear.io.state", IOStateEvent.class, evt -> {
 *     logger.info("IO queue depth = {}", evt.queueDepth());
 * })) {
 *     // ... 业务逻辑
 * }
 * }</pre>
 *
 * <h3>语义保证</h3>
 * <ul>
 *   <li>订阅回调<b>同步</b>执行于事件发布线程；回调抛异常<b>不影响</b>其它订阅者，也不影响发布者
 *       （异常被隔离并记录日志）。</li>
 *   <li>同一 {@code pluginId + topic + 事件类型} 重复订阅<b>幂等</b>（不会重复回调）。</li>
 *   <li>协调器未装配时 {@link LMili#coordinator()} 返回 {@code null}；插件须做空值检查。</li>
 * </ul>
 *
 * @since 26.2-R0.2
 */
public interface Coordinator {

    /** 协调器是否已就绪（server 侧已装配） */
    boolean isAvailable();

    /** 全部已注册组件的只读快照（按 id 字典序） */
    @NotNull List<CoordinatorComponent> components();

    /** 按 id 查询单个组件（不存在返回空） */
    @NotNull Optional<CoordinatorComponent> component(@NotNull String id);

    /** 协调器整体健康快照 */
    @NotNull CoordinatorHealth health();

    /**
     * 订阅协调器事件。
     *
     * @param topic       事件主题（如 {@code "component.lifecycle"} / {@code "olinear.io.state"}）
     * @param eventType   事件 payload 类型（强类型过滤）
     * @param listener    事件回调
     * @param <T>         事件 payload 类型
     * @return 订阅句柄（可取消）
     */
    @NotNull <T> CoordinatorSubscription subscribe(@NotNull String topic,
                                                  @NotNull Class<T> eventType,
                                                  @NotNull Consumer<T> listener);

    /** 组件生命周期事件 payload（主题 {@code "component.lifecycle"}） */
    record ComponentLifecycleEvent(@NotNull String componentId,
                                    @NotNull ComponentState state,
                                    @Nullable String detail) {
    }

    /** 协调器就绪事件 payload（主题 {@code "coordinator.ready"}） */
    record CoordinatorReadyEvent(int componentCount, @NotNull CoordinatorHealth health) {
    }
}
