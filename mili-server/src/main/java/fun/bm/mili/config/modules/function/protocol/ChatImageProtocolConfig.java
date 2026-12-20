package fun.bm.mili.config.modules.function.protocol;

import fun.bm.mili.config.IConfigModule;
import fun.bm.mili.config.flags.ConfigClassInfo;
import fun.bm.mili.config.flags.ConfigInfo;
import fun.bm.mili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.FUNCTION, name = "chat-image", directory = {"protocol"})
public class ChatImageProtocolConfig implements IConfigModule {
    @ConfigInfo(name = "enabled", comments = """
            启用聊天图片协议""")
    public static boolean enabled = false;
}
