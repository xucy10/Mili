package fun.bm.mili.config.modules.function;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.FUNCTION, name = "technical_survival_mode", comments = """
        科技生存模式配置（桩）""")
public class TechnicalSurvivalModeConfig implements IConfigModule {
    @ConfigInfo(name = "enabled", comments = """
            是否启用科技生存模式""")
    public static boolean enabled = false;
}
