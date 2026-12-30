package fun.bm.mili.config.modules.function.protocol;

import fun.bm.mili.config.IConfigModule;
import fun.bm.mili.config.flags.ConfigClassInfo;
import fun.bm.mili.config.flags.ConfigInfo;
import fun.bm.mili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.FUNCTION, name = "rei", directory = {"protocol"})
public class REIServerProtocolConfig implements IConfigModule {
    @ConfigInfo(name = "enabled", comments = """
            启用 Roughly Enough Items 协议支持""")
    public static boolean enabled = false;
}