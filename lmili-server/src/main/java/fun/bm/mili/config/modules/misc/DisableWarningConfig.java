package fun.bm.mili.config.modules.misc;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.config.flags.TransformedConfig;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.MISC, name = "disable_warning")
public class DisableWarningConfig implements IConfigModule {
    @TransformedConfig(name = "enabled", directory = {"misc", "heightmap_warn_disable"})
    @ConfigInfo(name = "disable_heightmap_warning", comments =
            """
                    禁用 heightmap 检查的警告""")
    public static boolean disableHeightmapWarning = false;
    @ConfigInfo(name = "disable_offline_mode_warning", comments = "禁用服务器启动时日志中弹出的离线模式警告")
    public static boolean disableOfflineModeWarning = false;
    @TransformedConfig(name = "enabled", directory = {"misc", "disable_moved_wrongly_threshold"})
    @ConfigInfo(name = "disable_moved_wrongly_threshold_warning", comments = "禁用“错误移动”警告与检查")
    public static boolean disableMovedWronglyThresholdWarning = false;
}
