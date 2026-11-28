package fun.bm.mili.lmili.api.coordinator;

/**
 * 协调器事件订阅句柄（插件可见）。
 *
 * <p>插件卸载时应主动 {@link #cancel()}，否则订阅会残留到下一次 server 重启。
 */
public interface CoordinatorSubscription {

    /** 取消订阅（幂等） */
    void cancel();

    /** 当前是否仍处于订阅状态 */
    boolean isActive();
}
