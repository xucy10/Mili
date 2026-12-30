package fun.bm.mili.config.modules.optimizations;

import fun.bm.mili.config.IConfigModule;
import fun.bm.mili.config.flags.ConfigClassInfo;
import fun.bm.mili.config.flags.ConfigInfo;
import fun.bm.mili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.OPTIMIZATIONS, name = "end_dragon")
public class OptimizedDragonRespawnConfig implements IConfigModule {
    @ConfigInfo(name = "optimized_dragon_respawn")
    public static boolean optimizedRespawn = false;
}
