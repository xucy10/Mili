package fun.bm.mili.config.modules.misc;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.MISC, name = "save_portal_tickets")
public class SavePortalTicketsConfig implements IConfigModule {
    @ConfigInfo(name = "do_save", comments = "服务器停止时是否保存传送门 ticket，" +
            " 开启后行为接近 1.21.5 之前的 MC，" +
            " 且服务器再次启动时不会自动激活传送门区块加载器。")
    public static boolean doSave = true;
}
