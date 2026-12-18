package fun.bm.mili.config.modules.fixes;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

// Mili start - fix: 接入 IConfigModule，此前未实现该接口导致字段永远吃硬编码默认值
@ConfigClassInfo(category = EnumConfigCategory.FIXES, name = "long_command_support")
public class LongCommandSupportConfig implements IConfigModule {
    // Mili end
    @ConfigInfo(name = "enabled", comments = """
            部分超长命令本可通过对话命令执行，但 Paper 已禁止该行为。
            启用此项可修复此问题。""")
    public static boolean enabled = true;
}
