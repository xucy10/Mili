package fun.bm.mili.lmili.api.coordinator;

/**
 * 中心协调器组件状态（插件可见）。
 *
 * <p>状态迁移：
 * <pre>
 *   REGISTERED → STARTING → STARTED → STOPPING → STOPPED
 *                    │
 *                    └────────→ FAILED（启动异常）
 * </pre>
 *
 * <p>{@link #FAILED} 是终态之外的异常态：组件启动失败不影响其它组件继续运行
 * （协调器做故障隔离），但依赖它的组件会被标记为不可用。
 */
public enum ComponentState {

    /** 已注册到协调器，尚未启动 */
    REGISTERED(false),

    /** 启动中（正在执行 onStart） */
    STARTING(false),

    /** 已成功启动 */
    STARTED(true),

    /** 停止中（正在执行 onStop） */
    STOPPING(false),

    /** 已停止 */
    STOPPED(true),

    /** 启动失败（异常被隔离捕获，组件不可用） */
    FAILED(false);

    private final boolean terminal;

    ComponentState(final boolean terminal) {
        this.terminal = terminal;
    }

    /** 是否为终态（STOPPED / FAILED） */
    public boolean isTerminal() {
        return this.terminal;
    }

    /** 是否处于可用（运行中）状态 */
    public boolean isActive() {
        return this == STARTED;
    }
}
