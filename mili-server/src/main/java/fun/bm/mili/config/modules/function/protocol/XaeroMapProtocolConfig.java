package fun.bm.mili.config.modules.function.protocol;

import fun.bm.mili.config.IConfigModule;
import fun.bm.mili.config.flags.ConfigClassInfo;
import fun.bm.mili.config.flags.ConfigInfo;
import fun.bm.mili.enums.EnumConfigCategory;

import java.util.Random;

@ConfigClassInfo(category = EnumConfigCategory.FUNCTION, name = "xaero-map", directory = {"protocol"})
public class XaeroMapProtocolConfig implements IConfigModule {
    @ConfigInfo(name = "enabled", comments = """
            启用 Xaero 世界地图协议支持""")
    public static boolean enabled = false;
    @ConfigInfo(name = "xaeroMapServerID")
    public static int xaeroMapServerID = new Random().nextInt();
}
