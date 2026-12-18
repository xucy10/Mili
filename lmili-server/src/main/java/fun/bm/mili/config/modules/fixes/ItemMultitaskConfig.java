package fun.bm.mili.config.modules.fixes;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.config.flags.TransformedConfig;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.FIXES, name = "item_multitask")
public class ItemMultitaskConfig implements IConfigModule {
    @TransformedConfig(name = "enabled", directory = {"function", "item_multitask"})
    @ConfigInfo(name = "enabled", comments = """
            防止服务器在方块交互或快捷栏槽位切换时打断物品状态。""")
    public static boolean enabled = false;
}
