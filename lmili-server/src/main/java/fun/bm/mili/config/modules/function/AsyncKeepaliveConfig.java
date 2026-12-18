package fun.bm.mili.config.modules.function;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.config.flags.HotReloadUnsupported;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.FUNCTION, name = "async-keepalive", comments = """
        异步 keepalive 处理（网络稳定性）""")
public class AsyncKeepaliveConfig implements IConfigModule {
    @HotReloadUnsupported
    @ConfigInfo(name = "enable", comments = """
            keepalive 处理是否由异步 keepalive 管理器执行""")
    public static boolean asyncKeepalive = true;

    @ConfigInfo(name = "timeout-seconds", comments = """
            连接被断开前的 keepalive 超时时间（秒）""")
    public static int asyncKeepaliveTimeoutSeconds = 30;
}
