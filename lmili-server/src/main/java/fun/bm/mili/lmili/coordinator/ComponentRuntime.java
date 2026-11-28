package fun.bm.mili.lmili.coordinator;

import fun.bm.mili.lmili.api.coordinator.ComponentState;

import java.util.concurrent.atomic.AtomicReference;

/**
 * 协调器内部持有的单个组件运行时记录。
 *
 * <p>状态迁移由协调器单线程驱动，外部只读；{@link #state} 用
 * {@link AtomicReference} 以保证 API 读取线程能看到最新值。
 */
final class ComponentRuntime {

    final MiliComponent component;
    final ComponentState initialState;

    private final AtomicReference<ComponentState> state = new AtomicReference<>(ComponentState.REGISTERED);
    private final AtomicReference<String> detail = new AtomicReference<>(null);
    private final AtomicReference<Long> startedAtNanos = new AtomicReference<>(0L);

    ComponentRuntime(final MiliComponent component) {
        this.component = component;
        this.initialState = ComponentState.REGISTERED;
    }

    String id() {
        return this.component.id();
    }

    ComponentState state() {
        return this.state.get();
    }

    void state(final ComponentState next) {
        this.state.set(next);
    }

    String detail() {
        return this.detail.get();
    }

    void detail(final String value) {
        this.detail.set(value);
    }

    void markStarted() {
        this.startedAtNanos.set(System.nanoTime());
    }

    void clearStarted() {
        this.startedAtNanos.set(0L);
    }

    /** 已运行毫秒数（未启动为 0） */
    long uptimeMillis() {
        final long start = this.startedAtNanos.get();
        if (start == 0L) {
            return 0L;
        }
        return (System.nanoTime() - start) / 1_000_000L;
    }
}
