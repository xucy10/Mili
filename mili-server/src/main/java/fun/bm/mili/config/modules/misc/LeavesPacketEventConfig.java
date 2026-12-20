package fun.bm.mili.config.modules.misc;

import fun.bm.mili.config.IConfigModule;
import fun.bm.mili.config.flags.ConfigClassInfo;
import fun.bm.mili.config.flags.ConfigInfo;
import fun.bm.mili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.MISC, name = "leaves_packet_event")
public class LeavesPacketEventConfig implements IConfigModule {
    @ConfigInfo(name = "enabled", comments = """
            启用 Leaves 数据包事件 API，用于自定义数据包拦截。
            默认禁用——仅在需要数据包事件 API 时启用。""")
    public static boolean enabled = false;
}
