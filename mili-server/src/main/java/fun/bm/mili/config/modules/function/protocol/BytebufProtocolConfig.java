package fun.bm.mili.config.modules.function.protocol;

import fun.bm.mili.config.IConfigModule;
import fun.bm.mili.config.flags.ConfigClassInfo;
import fun.bm.mili.config.flags.ConfigInfo;
import fun.bm.mili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.FUNCTION, name = "bytebuf", directory = {"protocol"})
public class BytebufProtocolConfig implements IConfigModule {
    @ConfigInfo(name = "enabled", comments = """
            启用 bytebuf API 用于自定义数据包处理""")
    public static boolean enabled = true;
}
