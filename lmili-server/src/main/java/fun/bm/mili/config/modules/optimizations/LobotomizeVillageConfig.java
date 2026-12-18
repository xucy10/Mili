package fun.bm.mili.config.modules.optimizations;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.OPTIMIZATIONS, name = "lobotomize_villager", comments = "当村民无法移动时对其进行“脑叶切除”（不会禁用交易）")
public class LobotomizeVillageConfig implements IConfigModule {
    @ConfigInfo(name = "enabled")
    public static boolean villagerLobotomizeEnabled = false;
    @ConfigInfo(name = "check_interval", comments = "检查村民是否需要“脑叶切除”的间隔（tick）")
    public static int villagerLobotomizeCheckInterval = 100;
    @ConfigInfo(name = "wait_until_trade_locked", comments = "等待村民被交易锁定后再进行“脑叶切除”")
    public static boolean villagerLobotomizeWaitUntilTradeLocked = false;
}