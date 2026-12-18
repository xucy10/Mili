package fun.bm.mili.config.modules.experiment;

/**
 * 跨区事件助手开关的常量持有类。
 *
 * <p>{@code experiment.cross_region_helper} 配置块已在 26.2 配置清理中移除：
 * 其字段被 NMS 补丁（{@code ServerLevel}）以静态字段形式直接引用，无法随配置模块
 * 一并删除，故保留等价常量以维持编译与既有行为（功能默认关闭）。</p>
 */
public final class CrossRegionHelperConfig {

    /** 是否启用跨区事件助手。 */
    public static final boolean enabled = false;

    /** 队列轮询超时（毫秒）。 */
    public static final long queuePollTimeoutMs = 50;

    /** 每个目标区域允许的最大挂起事件数。 */
    public static final int maxPendingEventsPerRegion = 1024;

    private CrossRegionHelperConfig() {}
}
