package fun.bm.mili.config.modules.fixes;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.FIXES, name = "pathfinding_fixes")
public class PathfindingFixesConfig implements IConfigModule {
    @ConfigInfo(name = "break_down_pathfinding_when_out_of_region", comments = "当寻路触及当前 tick region 之外的方块时，重新计算路径或停止寻路")
    public static boolean breakDownPathfindingWhenOutOfRegion = false;
    @ConfigInfo(name = "do_not_pathfind_to_not_owned_targets", comments = "当寻路目标不在当前 tick region 内时跳过该目标")
    public static boolean doNotPathfindToNotOwnedTargets = false;
}
