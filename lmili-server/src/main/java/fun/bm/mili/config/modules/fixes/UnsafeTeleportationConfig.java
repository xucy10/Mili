package fun.bm.mili.config.modules.fixes;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.FIXES, name = "allow_unsafe_teleportation")
public class UnsafeTeleportationConfig implements IConfigModule {
    @ConfigInfo(name = "enabled", comments = """
            启用后允许非玩家实体进入末地传送门。
            若想使用沙子复制（sand duping），请开启此项。
            警告：这会带来一些不安全的问题，可在此了解更多：https://github.com/PaperMC/Folia/issues/297""")
    public static boolean enabled = false;
}