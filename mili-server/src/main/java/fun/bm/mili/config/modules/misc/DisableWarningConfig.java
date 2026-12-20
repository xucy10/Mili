package fun.bm.mili.config.modules.misc;

import fun.bm.mili.config.IConfigModule;
import fun.bm.mili.config.flags.ConfigClassInfo;
import fun.bm.mili.config.flags.ConfigInfo;
import fun.bm.mili.config.flags.TransformedConfig;
import fun.bm.mili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.MISC, name = "disable_warning")
public class DisableWarningConfig implements IConfigModule {
    @TransformedConfig(name = "enabled", directory = {"misc", "heightmap_warn_disable"})
    @ConfigInfo(name = "disable_heightmap_warning", comments =
            """
                    Disable heightmap-check's warning""")
    public static boolean disableHeightmapWarning = false;
    @ConfigInfo(name = "disable_offline_mode_warning", comments = "Disable offline warns popped in the log when starting the server")
    public static boolean disableOfflineModeWarning = false;
    @TransformedConfig(name = "enabled", directory = {"misc", "disable_moved_wrongly_threshold"})
    @ConfigInfo(name = "disable_moved_wrongly_threshold_warning", comments = "Disable wrongly move warns and checks")
    public static boolean disableMovedWronglyThresholdWarning = false;
}
