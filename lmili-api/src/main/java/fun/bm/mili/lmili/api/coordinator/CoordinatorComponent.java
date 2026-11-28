package fun.bm.mili.lmili.api.coordinator;

import org.jetbrains.annotations.NotNull;

import java.util.Set;

/**
 * 中心协调器中的单个组件信息（插件可见，只读快照）。
 *
 * @param id           组件唯一标识（如 {@code "scheduler"} / {@code "olinear-io"}）
 * @param state        当前状态
 * @param dependsOn    该组件依赖的其它组件 id 集合（依赖序启动用）
 * @param detail       附加信息（失败原因 / 健康描述 / 版本号等，可为空）
 * @param uptimeMillis 该组件已运行的毫秒数（未启动为 0）
 */
public record CoordinatorComponent(
        @NotNull String id,
        @NotNull ComponentState state,
        @NotNull Set<String> dependsOn,
        String detail,
        long uptimeMillis
) {

    /** 是否已成功启动 */
    public boolean isRunning() {
        return this.state.isActive();
    }
}
