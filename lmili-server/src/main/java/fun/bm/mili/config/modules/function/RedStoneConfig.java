package fun.bm.mili.config.modules.function;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.FUNCTION, name = "redstone", comments = """
        红石配置（桩）""")
public class RedStoneConfig implements IConfigModule {
    @ConfigInfo(name = "shears", comments = """
            剪刀能否作为红石元件的扳手使用""")
    public static boolean shears = false;
}
