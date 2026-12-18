package fun.bm.mili.config.modules.misc;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.MISC, name = "leaves_packet_event", comments = """
        Leaves 数据包事件配置（桩）""")
public class LeavesPacketEventConfig implements IConfigModule {
    @ConfigInfo(name = "enabled", comments = """
            是否启用 Leaves 数据包事件""")
    public static boolean enabled = false;
}
