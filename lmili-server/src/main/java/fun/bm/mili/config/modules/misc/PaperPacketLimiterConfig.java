package fun.bm.mili.config.modules.misc;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.config.flags.TransformedConfig;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.MISC, name = "force_disable_packet_limiter_of_paper", comments =
        "强制并完全禁用 Paper 的所有数据包限制器。它可防止使用某些快速合成 Mod 时被踢出，\n" +
                "但会对安全性产生负面影响"
)
public class PaperPacketLimiterConfig implements IConfigModule {
    @TransformedConfig(name = "force_disable", directory = {"optimizations", "force_disable_packet_limiter_of_paper"})
    @ConfigInfo(name = "force_disable")
    public static boolean forceDisable = false;
}
