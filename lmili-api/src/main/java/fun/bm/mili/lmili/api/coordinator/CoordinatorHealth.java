package fun.bm.mili.lmili.api.coordinator;

/**
 * 中心协调器整体健康快照（插件可见）。
 *
 * @param total        注册组件总数
 * @param started      已成功启动数
 * @param failed       启动失败数
 * @param stopped      已停止数
 * @param uptimeMillis 协调器已运行毫秒数
 */
public record CoordinatorHealth(
        int total,
        int started,
        int failed,
        int stopped,
        long uptimeMillis
) {

    /** 是否全部组件均已成功启动（无失败） */
    public boolean isHealthy() {
        return this.failed == 0 && this.started == this.total;
    }

    /** 是否有组件启动失败 */
    public boolean hasFailure() {
        return this.failed > 0;
    }
}
