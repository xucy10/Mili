package fun.bm.mili.config.modules.misc;

import fun.bm.mili.config.TomlConfigData;
import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Set;

/**
 * LMili 看门狗配置 —— 使用 LMili API 实现 tick region 超时检测。
 *
 * <p><b>设计目标</b>：替代 Folia 的看门狗配置，使用 LMili 统一调度 API
 * 实现 tick region 超时检测和报告。
 *
 * <p>Mili 接入：本类实现 {@link IConfigModule} 并标注 {@link ConfigClassInfo}，
 * 其字段由 {@code ConfigsInstance} 反射读写 TOML；原有的 {@link #load(java.util.Map)}
 * / {@link #getConfig()} 映射旁路保持不变。
 *
 * <h3>配置项</h3>
 * <ul>
 *   <li>{@link #tickRegionTimeOutMs} - tick region 超时时间（毫秒）</li>
 *   <li>{@link #enableWatchdog} - 是否启用看门狗</li>
 *   <li>{@link #logOnTimeout} - 超时时是否记录日志</li>
 *   <li>{@link #maxOverTickMs} - 最大 over-tick 时间（毫秒）</li>
 * </ul>
 *
 * @since 2.0.0
 */
@ConfigClassInfo(category = EnumConfigCategory.MISC, name = "watchdog")
public final class LMiliWatchdogConfig implements IConfigModule {

    /**
     * tick region 超时时间（毫秒）。
     *
     * <p>如果 tick region 执行时间超过此值，将触发超时警告。
     */
    @ConfigInfo(name = "tick-region-timeout-ms", comments = "tick region 超时时间（毫秒），超过将触发超时警告")
    public static volatile long tickRegionTimeOutMs = 5000;

    /**
     * 是否启用看门狗。
     */
    @ConfigInfo(name = "enable-watchdog", comments = "是否启用看门狗")
    public static volatile boolean enableWatchdog = true;

    /**
     * 超时时是否记录日志。
     */
    @ConfigInfo(name = "log-on-timeout", comments = "超时时是否记录日志")
    public static volatile boolean logOnTimeout = true;

    /**
     * 最大 over-tick 时间（毫秒）。
     *
     * <p>如果 tick 执行时间超过此值，将触发严重警告。
     */
    @ConfigInfo(name = "max-over-tick-ms", comments = "最大 over-tick 时间（毫秒），超过将触发严重警告")
    public static volatile long maxOverTickMs = 10000;

    /**
     * 配置路径。
     */
    public static final String CONFIG_PATH = "misc.watchdog";

    // Mili start - fix: ConfigsInstance 反射实例化模块要求 public 无参构造，
    // 原私有构造会导致 instanceAllModule() 抛 NoSuchMethodException
    public LMiliWatchdogConfig() {}
    // Mili end

    @Override
    public void onLoaded(TomlConfigData configInstance, @Nullable Set<Exception> e) {
        // Mili start - fix: 从 TOML 显式回写静态字段，与 load(Map) 旁路使用同一组键
        final String p = CONFIG_PATH + ".";
        tickRegionTimeOutMs = get(p + "tick-region-timeout-ms", tickRegionTimeOutMs, configInstance);
        enableWatchdog = get(p + "enable-watchdog", enableWatchdog, configInstance);
        logOnTimeout = get(p + "log-on-timeout", logOnTimeout, configInstance);
        maxOverTickMs = get(p + "max-over-tick-ms", maxOverTickMs, configInstance);
        // Mili end
    }

    /**
     * 检查给定的执行时间是否超时。
     *
     * @param elapsedMs 执行时间（毫秒）
     * @return true 如果超时
     */
    public static boolean isTimeout(long elapsedMs) {
        return elapsedMs > tickRegionTimeOutMs;
    }

    /**
     * 检查给定的执行时间是否严重超时。
     *
     * @param elapsedMs 执行时间（毫秒）
     * @return true 如果严重超时
     */
    public static boolean isSevereTimeout(long elapsedMs) {
        return elapsedMs > maxOverTickMs;
    }

    /**
     * 从配置加载。
     *
     * @param config 配置映射
     */
    public static void load(@NotNull java.util.Map<String, Object> config) {
        if (config.containsKey("tick-region-timeout-ms")) {
            Object val = config.get("tick-region-timeout-ms");
            if (val instanceof Number) {
                tickRegionTimeOutMs = ((Number) val).longValue();
            }
        }
        if (config.containsKey("enable-watchdog")) {
            enableWatchdog = Boolean.TRUE.equals(config.get("enable-watchdog"));
        }
        if (config.containsKey("log-on-timeout")) {
            logOnTimeout = Boolean.TRUE.equals(config.get("log-on-timeout"));
        }
        if (config.containsKey("max-over-tick-ms")) {
            Object val = config.get("max-over-tick-ms");
            if (val instanceof Number) {
                maxOverTickMs = ((Number) val).longValue();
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
        config.put("tick-region-timeout-ms", tickRegionTimeOutMs);
        config.put("enable-watchdog", enableWatchdog);
        config.put("log-on-timeout", logOnTimeout);
        config.put("max-over-tick-ms", maxOverTickMs);
        return config;
    }

    @Override
    @NotNull
    public String toString() {
        return "LMiliWatchdogConfig{" +
                "tickRegionTimeOutMs=" + tickRegionTimeOutMs +
                ", enableWatchdog=" + enableWatchdog +
                ", logOnTimeout=" + logOnTimeout +
                ", maxOverTickMs=" + maxOverTickMs +
                '}';
    }
}
