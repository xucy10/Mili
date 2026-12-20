package fun.bm.mili.config.modules.function.protocol;

import fun.bm.mili.config.IConfigModule;
import fun.bm.mili.config.flags.ConfigClassInfo;
import fun.bm.mili.config.flags.ConfigInfo;
import fun.bm.mili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.FUNCTION, name = "bbor", directory = {"protocol"})
public class BBORProtocolConfig implements IConfigModule {
    @ConfigInfo(name = "enabled", comments = """
            启用 BBOR 协议支持""")
    public static boolean enabled = false;
}