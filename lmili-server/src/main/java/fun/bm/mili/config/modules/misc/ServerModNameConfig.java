package fun.bm.mili.config.modules.misc;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.MISC, name = "server_mod_name")
public class ServerModNameConfig implements IConfigModule {
    @ConfigInfo(name = "name", comments = "决定 F3 调试界面中显示的服务器 Mod 名称。")
    public static String serverModName = "Lmili";

    @ConfigInfo(name = "vanilla_spoof", comments = "忽略任何插件的修改以及本配置块中设置的服务器 Mod 名称，强制发送原版 brand 名称")
    public static boolean fakeVanilla = false;
}