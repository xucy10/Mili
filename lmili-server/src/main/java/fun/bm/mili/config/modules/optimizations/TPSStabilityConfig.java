package fun.bm.mili.config.modules.optimizations;

import fun.bm.mili.config.TomlConfigData;
import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Set;

/**
 * TPS 稳定配置 —— 控制 TPS 稳定器的行为。
 *
 * <p>TPS 稳定器通过动态调整 tick 预算来保持 TPS 稳定在 20。
 *
 * <p>Mili 接入：本类实现 {@link IConfigModule} 并标注 {@link ConfigClassInfo}，
 * 其字段由 {@code ConfigsInstance} 反射读写 TOML；原有的 {@link #load(java.util.Map)}
 * / {@link #getConfig()} 映射旁路保持不变。
 *
 * <h3>配置项</h3>
 * <ul>
 *   <li>{@link #enabled} - 是否启用 TPS 稳定器</li>
 *   <li>{@link #targetTps} - 目标 TPS</li>
 *   <li>{@link #degradeThreshold} - 降级阈值（TPS 低于此值开始降级）</li>
 *   <li>{@link #recoveryThreshold} - 恢复阈值（TPS 高于此值恢复正常）</li>
 *   <li>{@link #maxEntityLimitRatio} - 实体数量限制比例</li>
 *   <li>{@link #enableDynamicViewDistance} - 是否启用动态视距调整</li>
 * </ul>
 *
 * @since 2.0.0
 */
@ConfigClassInfo(category = EnumConfigCategory.OPTIMIZATIONS, name = "tps-stability")
public final class TPSStabilityConfig implements IConfigModule {

    /**
     * 是否启用 TPS 稳定器。
     */
    @ConfigInfo(name = "enabled", comments = "是否启用 TPS 稳定器")
    public static volatile boolean enabled = true;

    /**
     * 目标 TPS。
     */
    @ConfigInfo(name = "target-tps", comments = "目标 TPS", range = {1.0, 20.0})
    public static volatile double targetTps = 20.0;

    /**
     * 降级阈值：TPS 低于此值开始降级。
     */
    @ConfigInfo(name = "degrade-threshold", comments = "降级阈值：TPS 低于此值开始降级", range = {1.0, 20.0})
    public static volatile double degradeThreshold = 19.0;

    /**
     * 恢复阈值：TPS 高于此值恢复正常。
     */
    @ConfigInfo(name = "recovery-threshold", comments = "恢复阈值：TPS 高于此值恢复正常", range = {1.0, 20.0})
    public static volatile double recoveryThreshold = 19.5;

    /**
     * 轻度降级阈值：TPS 低于此值进入轻度降级。
     */
    @ConfigInfo(name = "light-degrade-threshold", comments = "轻度降级阈值：TPS 低于此值进入轻度降级", range = {1.0, 20.0})
    public static volatile double lightDegradeThreshold = 18.0;

    /**
     * 中度降级阈值：TPS 低于此值进入中度降级。
     */
    @ConfigInfo(name = "moderate-degrade-threshold", comments = "中度降级阈值：TPS 低于此值进入中度降级", range = {1.0, 20.0})
    public static volatile double moderateDegradeThreshold = 15.0;

    /**
     * 重度降级阈值：TPS 低于此值进入重度降级。
     */
    @ConfigInfo(name = "severe-degrade-threshold", comments = "重度降级阈值：TPS 低于此值进入重度降级", range = {1.0, 20.0})
    public static volatile double severeDegradeThreshold = 12.0;

    /**
     * 实体数量限制比例（0.0-1.0）。
     * 当 TPS 低于中度降级阈值时，限制实体数量。
     */
    @ConfigInfo(name = "max-entity-limit-ratio", comments = "实体数量限制比例（0.0-1.0），当 TPS 低于中度降级阈值时生效", range = {0.0, 1.0})
    public static volatile double maxEntityLimitRatio = 0.75;

    /**
     * 是否启用动态视距调整。
     * 当 TPS 降低时，自动降低视距以减少负载。
     */
    @ConfigInfo(name = "enable-dynamic-view-distance", comments = "是否启用动态视距调整（TPS 降低时自动降视距）")
    public static volatile boolean enableDynamicViewDistance = true;

    /**
     * 最低视距（当 TPS 降低时不会低于此值）。
     */
    @ConfigInfo(name = "min-view-distance", comments = "最低视距", range = {2, 32})
    public static volatile int minViewDistance = 4;

    /**
     * 最高视距（正常情况下的视距）。
     */
    @ConfigInfo(name = "max-view-distance", comments = "最高视距", range = {2, 32})
    public static volatile int maxViewDistance = 12;

    /**
     * 配置路径。
     */
    public static final String CONFIG_PATH = "optimizations.tps-stability";

    // Mili start - fix: ConfigsInstance 反射实例化模块要求 public 无参构造，
    // 原私有构造会导致 instanceAllModule() 抛 NoSuchMethodException
    public TPSStabilityConfig() {}
    // Mili end

    @Override
    public void onLoaded(TomlConfigData configInstance, @Nullable Set<Exception> e) {
        // Mili start - fix: 从 TOML 显式回写静态字段，与 load(Map) 旁路使用同一组键
        final String p = CONFIG_PATH + ".";
        enabled = get(p + "enabled", enabled, configInstance);
        targetTps = get(p + "target-tps", targetTps, configInstance);
        degradeThreshold = get(p + "degrade-threshold", degradeThreshold, configInstance);
        recoveryThreshold = get(p + "recovery-threshold", recoveryThreshold, configInstance);
        lightDegradeThreshold = get(p + "light-degrade-threshold", lightDegradeThreshold, configInstance);
        moderateDegradeThreshold = get(p + "moderate-degrade-threshold", moderateDegradeThreshold, configInstance);
        severeDegradeThreshold = get(p + "severe-degrade-threshold", severeDegradeThreshold, configInstance);
        maxEntityLimitRatio = Math.max(0.0, Math.min(1.0,
                get(p + "max-entity-limit-ratio", maxEntityLimitRatio, configInstance)));
        enableDynamicViewDistance = get(p + "enable-dynamic-view-distance", enableDynamicViewDistance, configInstance);
        minViewDistance = Math.max(2, get(p + "min-view-distance", minViewDistance, configInstance));
        maxViewDistance = Math.max(minViewDistance, get(p + "max-view-distance", maxViewDistance, configInstance));
        // Mili end
    }

    /**
     * 从配置加载。
     *
     * @param config 配置映射
     */
    public static void load(@NotNull java.util.Map<String, Object> config) {
        if (config.containsKey("enabled")) {
            enabled = Boolean.TRUE.equals(config.get("enabled"));
        }
        if (config.containsKey("target-tps")) {
            Object val = config.get("target-tps");
            if (val instanceof Number) {
                targetTps = ((Number) val).doubleValue();
            }
        }
        if (config.containsKey("degrade-threshold")) {
            Object val = config.get("degrade-threshold");
            if (val instanceof Number) {
                degradeThreshold = ((Number) val).doubleValue();
            }
        }
        if (config.containsKey("recovery-threshold")) {
            Object val = config.get("recovery-threshold");
            if (val instanceof Number) {
                recoveryThreshold = ((Number) val).doubleValue();
            }
        }
        if (config.containsKey("light-degrade-threshold")) {
            Object val = config.get("light-degrade-threshold");
            if (val instanceof Number) {
                lightDegradeThreshold = ((Number) val).doubleValue();
            }
        }
        if (config.containsKey("moderate-degrade-threshold")) {
            Object val = config.get("moderate-degrade-threshold");
            if (val instanceof Number) {
                moderateDegradeThreshold = ((Number) val).doubleValue();
            }
        }
        if (config.containsKey("severe-degrade-threshold")) {
            Object val = config.get("severe-degrade-threshold");
            if (val instanceof Number) {
                severeDegradeThreshold = ((Number) val).doubleValue();
            }
        }
        if (config.containsKey("max-entity-limit-ratio")) {
            Object val = config.get("max-entity-limit-ratio");
            if (val instanceof Number) {
                maxEntityLimitRatio = Math.max(0.0, Math.min(1.0, ((Number) val).doubleValue()));
            }
        }
        if (config.containsKey("enable-dynamic-view-distance")) {
            enableDynamicViewDistance = Boolean.TRUE.equals(config.get("enable-dynamic-view-distance"));
        }
        if (config.containsKey("min-view-distance")) {
            Object val = config.get("min-view-distance");
            if (val instanceof Number) {
                minViewDistance = Math.max(2, ((Number) val).intValue());
            }
        }
        if (config.containsKey("max-view-distance")) {
            Object val = config.get("max-view-distance");
            if (val instanceof Number) {
                maxViewDistance = Math.max(minViewDistance, ((Number) val).intValue());
            }
        }
    }

    /**
     * 获取配置映射。
     *
     * @return 配置映射
     */
    @NotNull
    public static java.util.Map<String, Object> getConfig() {
        java.util.Map<String, Object> config = new java.util.LinkedHashMap<>();
        config.put("enabled", enabled);
        config.put("target-tps", targetTps);
        config.put("degrade-threshold", degradeThreshold);
        config.put("recovery-threshold", recoveryThreshold);
        config.put("light-degrade-threshold", lightDegradeThreshold);
        config.put("moderate-degrade-threshold", moderateDegradeThreshold);
        config.put("severe-degrade-threshold", severeDegradeThreshold);
        config.put("max-entity-limit-ratio", maxEntityLimitRatio);
        config.put("enable-dynamic-view-distance", enableDynamicViewDistance);
        config.put("min-view-distance", minViewDistance);
        config.put("max-view-distance", maxViewDistance);
        return config;
    }

    @Override
    @NotNull
    public String toString() {
        return "TPSStabilityConfig{" +
                "enabled=" + enabled +
                ", targetTps=" + targetTps +
                ", degradeThreshold=" + degradeThreshold +
                ", recoveryThreshold=" + recoveryThreshold +
                ", enableDynamicViewDistance=" + enableDynamicViewDistance +
                ", viewDistance=[" + minViewDistance + "-" + maxViewDistance +
                "]}";
    }
}
