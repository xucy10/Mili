package fun.bm.mili.config.modules.optimizations;

import fun.bm.mili.config.IConfigModule;
import fun.bm.mili.config.flags.ConfigClassInfo;
import fun.bm.mili.config.flags.ConfigInfo;
import fun.bm.mili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.OPTIMIZATIONS, name = "use_async_protocol_switching")
public class AsyncProtocolChangeConfig implements IConfigModule {
    @ConfigInfo(name = "enabled", comments = """
            Uses async protocol preparation for mc.
            Warn: Due to the packet sequence was changed by this optimization, it might be\s
             uncompatible with some plugins(ViaVersion etc.)""")
    public static boolean enabled = false;
}
