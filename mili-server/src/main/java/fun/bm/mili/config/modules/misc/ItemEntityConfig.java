package fun.bm.mili.config.modules.misc;

import fun.bm.mili.config.IConfigModule;
import fun.bm.mili.config.flags.ConfigClassInfo;
import fun.bm.mili.config.flags.ConfigInfo;
import fun.bm.mili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.MISC, name = "item-entity")
public class ItemEntityConfig implements IConfigModule {
    @ConfigInfo(name = "follow-tick-sequence-merge", comments = """
            由于 Paper 修改了合并半径，
            当合并半径较大且包含大量物品的堆叠卡在意外位置时，
            单个物品可能永远无法到达目的地。
            此配置选项用于修复此行为。""")
    public static boolean followTickSequenceMerge = false;
}