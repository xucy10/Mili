package fun.bm.mili.config.modules.function;

import fun.bm.mili.config.IConfigModule;
import fun.bm.mili.config.flags.ConfigClassInfo;
import fun.bm.mili.config.flags.ConfigInfo;
import fun.bm.mili.config.flags.TransformedConfig;
import fun.bm.mili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.FUNCTION, name = "redstone")
public class RedstoneUpdateConfig implements IConfigModule {
    @TransformedConfig(name = "locked_hopper_no_nc_update", directory = {"function", "redstone"}, transformComments = false)
    @ConfigInfo(name = "placing-locked-hopper-no-nc-updates", comments =
            """
                    放置锁定的漏斗不再发送邻居方块更新。
                    这可以防止放置锁定漏斗时破坏红石装置。""")
    public static boolean placingLockedHopperNoNCUpdates = false;
}
