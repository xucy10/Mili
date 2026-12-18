package fun.bm.mili.config.modules.misc;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.MISC, name = "username_checks")
public class UsernameCheckConfig implements IConfigModule {
    @ConfigInfo(name = "enabled", comments = "决定是否启用用户名检查。\n" +
            " 若玩家使用中文用户名可以禁用，但请注意禁用会带来安全影响")
    public static boolean enabled = true;
}