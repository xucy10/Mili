package fun.bm.mili.config.modules.optimizations;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.OPTIMIZATIONS, name = "projectile")
public class ProjectileChunkReduceConfig implements IConfigModule {
    @ConfigInfo(name = "max-loads-per-tick", comments = "控制一个 tick 内允许抛射物同步加载的区块数量。")
    public static int maxProjectileLoadsPerTick;
    @ConfigInfo(name = "max-loads-per-projectile", comments = "控制抛射物在其生命周期内可加载的区块数量，超过后自动移除。")
    public static int maxProjectileLoadsPerProjectile;
}