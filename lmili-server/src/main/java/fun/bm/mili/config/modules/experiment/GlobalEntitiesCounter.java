package fun.bm.mili.config.modules.experiment;

/**
 * 全局实体计数开关的常量持有类。
 *
 * <p>{@code experiment.global_entities_counter} 配置块已在 26.2 配置清理中移除：
 * 其 {@code enabled} 字段被 NMS 补丁（{@code ServerLevel} / {@code ServerChunkCache} /
 * {@code Mob} / {@code RegionizedWorldData}）以静态字段形式直接引用，无法随配置模块
 * 一并删除，故保留等价常量以维持编译与既有行为（功能默认关闭）。</p>
 */
public final class GlobalEntitiesCounter {

    /** 是否启用全局实体计数。 */
    public static final boolean enabled = false;

    private GlobalEntitiesCounter() {}
}
