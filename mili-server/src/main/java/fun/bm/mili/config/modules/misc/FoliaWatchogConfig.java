package fun.bm.mili.config.modules.misc;

import fun.bm.mili.config.IConfigModule;
import fun.bm.mili.config.flags.ConfigClassInfo;
import fun.bm.mili.config.flags.ConfigInfo;
import fun.bm.mili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.MISC, name = "folia_watchdog")
public class FoliaWatchogConfig implements IConfigModule {
    @ConfigInfo(name = "tick_region_time_out_ms", comments = "Decides the interval of the watchdog prints the threads dumps of tickregions in stuck")
    public static int tickRegionTimeOutMs = 5000;
}