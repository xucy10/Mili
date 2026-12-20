package fun.bm.mili.config.modules.function;

import fun.bm.mili.config.IConfigModule;
import fun.bm.mili.config.flags.ConfigClassInfo;
import fun.bm.mili.config.flags.ConfigInfo;
import fun.bm.mili.config.flags.TransformedConfig;
import fun.bm.mili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.FUNCTION, name = "redstone")
public class RedStoneConfig implements IConfigModule {
    @TransformedConfig(name = "shears_rotate", directory = {"misc", "redstone"})
    @TransformedConfig(name = "allow_skip_cooldown", directory = {"misc", "redstone"})
    @ConfigInfo(name = "shears_rotate", comments =
            """
                    允许使用剪刀右键旋转方块。""")
    public static boolean shears = false;
}