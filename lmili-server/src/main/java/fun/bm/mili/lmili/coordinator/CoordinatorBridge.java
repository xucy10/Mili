package fun.bm.mili.lmili.coordinator;

import fun.bm.mili.lmili.api.coordinator.ComponentState;
import fun.bm.mili.lmili.api.coordinator.Coordinator;
import fun.bm.mili.lmili.api.coordinator.CoordinatorComponent;
import fun.bm.mili.lmili.api.coordinator.CoordinatorHealth;
import fun.bm.mili.lmili.api.coordinator.CoordinatorSubscription;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * 插件侧协调器门面 —— 把 server 内部的 {@link MiliCoordinator} 适配为 API 契约。
 *
 * <p>与 {@link MiliCoordinator} 的差别仅在于<b>订阅去重</b>与<b>插件身份</b>：
 * 同一插件对同一 topic + 事件类型重复订阅时返回<b>已有</b>句柄（不重复回调），
 * 符合 {@code PluginEventBus} 的既有语义。
 */
public final class CoordinatorBridge implements Coordinator {

    private final MiliCoordinator delegate;

    public CoordinatorBridge(@NotNull final MiliCoordinator delegate) {
        this.delegate = delegate;
    }

    @Override
    public boolean isAvailable() {
        return this.delegate.isAvailable();
    }

    @Override
    @NotNull
    public List<CoordinatorComponent> components() {
        return this.delegate.components();
    }

    @Override
    @NotNull
    public Optional<CoordinatorComponent> component(@NotNull final String id) {
        return this.delegate.component(id);
    }

    @Override
    @NotNull
    public CoordinatorHealth health() {
        return this.delegate.health();
    }

    @Override
    @NotNull
    public <T> CoordinatorSubscription subscribe(@NotNull final String topic,
                                                 @NotNull final Class<T> eventType,
                                                 @NotNull final Consumer<T> listener) {
        return this.delegate.subscribeInternal(topic, eventType, listener);
    }
}
