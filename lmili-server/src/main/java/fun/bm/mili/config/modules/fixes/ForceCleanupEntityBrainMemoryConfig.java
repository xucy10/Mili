package fun.bm.mili.config.modules.fixes;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.config.flags.TransformedConfig;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.FIXES, name = "force_cleanup_drop_non_owned_entity_memory_module", comments = "本配置是对每个生物大脑内存中归属数据错误问题的临时修复，详情见 https://github.com/PaperMC/Folia/issues/203")
public class ForceCleanupEntityBrainMemoryConfig implements IConfigModule {
    @TransformedConfig(name = "enabled_for_entity", directory = {"optimizations", "enabled_for_entity"})
    @TransformedConfig(name = "enabled_for_entity", directory = {"experiment", "enabled_for_entity"})
    @ConfigInfo(name = "enabled_for_entity", comments = "启用后，实体大脑会清理类型为 entity 且不属于当前 tickregion 的记忆")
    public static boolean enabledForEntity = false;

    @TransformedConfig(name = "enabled_for_block_pos", directory = {"optimizations", "enabled_for_block_pos"})
    @TransformedConfig(name = "enabled_for_block_pos", directory = {"experiment", "enabled_for_block_pos"})
    @ConfigInfo(name = "enabled_for_block_pos", comments = "启用后，实体大脑会清理类型为 block_pos 且不属于当前 tickregion 的记忆")
    public static boolean enabledForBlockPos = false;

    @ConfigInfo(name = "enabled_for_position_tracker", comments = "启用后，实体大脑会清理类型为 position_tracker 且不属于当前 tickregion 的记忆")
    public static boolean enabledForPositionTracker = false;
}