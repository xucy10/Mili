package fun.bm.mili.config.modules.misc;

import fun.bm.mili.config.IConfigModule;
import fun.bm.mili.config.flags.ConfigClassInfo;
import fun.bm.mili.config.flags.ConfigInfo;
import fun.bm.mili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.MISC, name = "save_portal_tickets")
public class SavePortalTicketsConfig implements IConfigModule {
    @ConfigInfo(name = "do_save", comments = "whether or not to save the portal tickets when server stopping," +
            " this would make it acts like mc before 1.21.5," +
            " and won't auto active the portal chunk loader when server started again.")
    public static boolean doSave = true;
}
