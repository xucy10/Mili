package fun.bm.mili.config.modules.experiment;

/**
 * 实体异常捕获器开关的常量持有类。
 *
 * <p>{@code experiment.disable_entity_exception_catchers} 配置块已在 26.2 配置清理中移除：
 * 其 {@code enabled} 字段被 NMS 补丁（{@code Level}）以静态字段形式直接引用，无法随配置
 * 模块一并删除，故保留等价常量以维持编译与既有行为（功能默认关闭）。</p>
 */
public final class DisableEntityCatchConfig {

    /** 是否在实体 tick 出错时直接抛出而非移除实体。 */
    public static final boolean enabled = false;

    private DisableEntityCatchConfig() {}
}
