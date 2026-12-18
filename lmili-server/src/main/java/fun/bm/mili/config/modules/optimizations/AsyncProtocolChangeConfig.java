package fun.bm.mili.config.modules.optimizations;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.OPTIMIZATIONS, name = "use_async_protocol_switching")
public class AsyncProtocolChangeConfig implements IConfigModule {
    @ConfigInfo(name = "enabled", comments = """
            为 MC 使用异步协议准备。
            警告：由于该优化改变了数据包顺序，可能与部分插件（ViaVersion 等）不兼容。""")
    public static boolean enabled = false;
}
