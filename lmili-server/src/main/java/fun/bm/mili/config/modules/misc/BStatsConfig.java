package fun.bm.mili.config.modules.misc;

import fun.bm.mili.metrics.MiliMetrics;
import fun.bm.mili.config.TomlConfigData;
import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.util.Properties;
import java.util.Set;

@ConfigClassInfo(category = EnumConfigCategory.MISC, name = "bstats")
public class BStatsConfig implements IConfigModule {
    private static final Logger LOGGER = LoggerFactory.getLogger("MiliBStats");
    public static int pluginId = 0;

    @Override
    public void onLoaded(TomlConfigData configInstance, @Nullable Set<Exception> exs) {
        pluginId = loadPluginId();
        if (pluginId <= 0) {
            LOGGER.info("[MiliBStats] bStats disabled (pluginId=0 or not set)");
            return;
        }
        LOGGER.info("[MiliBStats] bStats enabled, pluginId={}", pluginId);
        MiliMetrics.init();
    }

    private static int loadPluginId() {
        try (InputStream is = BStatsConfig.class.getClassLoader().getResourceAsStream("mili.properties")) {
            if (is == null) {
                LOGGER.warn("[MiliBStats] mili.properties not found");
                return 0;
            }
            Properties props = new Properties();
            props.load(is);
            String val = props.getProperty("bstats_plugin_id", "0").trim();
            // Mili start - fix: 构建期占位符未被替换时（\${bstats_plugin_id}）或非数字配置
            // 不应抛出 NumberFormatException 并打印完整栈 —— 这是配置缺失而非程序错误。
            if (!val.matches("\\d+")) {
                LOGGER.info("[MiliBStats] bstats_plugin_id 非数字（当前值: {}），按未配置处理，bStats 禁用", val);
                return 0;
            }
            return Integer.parseInt(val);
            // Mili end
        // Mili start - fix: catch Throwable instead of Exception to handle Errors
        } catch (Throwable e) {
            LOGGER.warn("[MiliBStats] Failed to load plugin id", e);
            return 0;
        }
        // Mili end
    }
}
