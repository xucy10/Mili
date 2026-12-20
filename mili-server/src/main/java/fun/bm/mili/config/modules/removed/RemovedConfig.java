package fun.bm.mili.config.modules.removed;

import fun.bm.mili.config.IConfigModule;
import fun.bm.mili.config.flags.ConfigClassInfo;
import fun.bm.mili.config.flags.ConfigInfo;
import fun.bm.mili.config.flags.TransformedConfig;
import fun.bm.mili.enums.EnumConfigCategory;

/**
 * Mili start - merged: 原 fun 版与 luminol 版的已移除配置重定向条目并集，
 * 统一到 mili 配置域。所有条目 transform = false（仅保留重定向占位，无功能）。
 */
@ConfigClassInfo(category = EnumConfigCategory.REMOVED, name = "removed_config")
public class RemovedConfig implements IConfigModule {
    @TransformedConfig(name = "optimizedTable", directory = {"optimizations", "waypoint"}, transform = false)
    @TransformedConfig(name = "enabled", directory = {"fixes", "end-void-ring"}, transform = false)
    @TransformedConfig(name = "enabled", directory = {"gameplay", "end_void_rings"}, transform = false)
    @TransformedConfig(name = "datapack_command_enabled", directory = {"experiment", "command"}, transform = false)
    @TransformedConfig(name = "disable_end_crystal_check", directory = {"fixes", "end_crystal"}, transform = false)
    @TransformedConfig(name = "disable_end_crystal_check", directory = {"misc", "end_crystal"}, transform = false)
    @TransformedConfig(name = "allow_skip_cooldown", directory = {"misc", "revert_raid_changes"}, transform = false)
    @TransformedConfig(name = "bad_omen_infinite", directory = {"misc", "revert_raid_changes"}, transform = false)
    @TransformedConfig(name = "skip_height_check", directory = {"misc", "revert_raid_changes"}, transform = false)
    @TransformedConfig(name = "skip_self_raid_check", directory = {"misc", "revert_raid_changes"}, transform = false)
    @TransformedConfig(name = "use_old_position_find", directory = {"misc", "revert_raid_changes"}, transform = false)
    @TransformedConfig(name = "vanilla_hopper", directory = {"misc", "redstone"}, transform = false)
    @TransformedConfig(name = "old_replaceable_by_mushrooms", directory = {"misc", "old-feature"}, transform = false)
    @TransformedConfig(name = "old_nether_portal_collision", directory = {"misc", "old-feature"}, transform = false)
    @TransformedConfig(name = "better_shulker_box", directory = {"misc", "container_expansion"}, transform = false)
    @TransformedConfig(name = "vanilla_fluid_pushing", directory = {"fixes", "collision_behavior"}, transform = false)
    @TransformedConfig(name = "vanilla_fluid_pushing", directory = {"misc", "vanilla_fluid_pushing"}, transform = false)
    @TransformedConfig(name = "useAlternateKeepAlive", directory = {"optimizations", "alternative_keepalive_handling"}, transform = false)
    @TransformedConfig(name = "enabled", directory = {"experiment", "enable_tick_command"}, transform = false)
    @TransformedConfig(name = "barrel_rows", directory = {"misc", "container_expansion"}, transform = false)
    @TransformedConfig(name = "enderchest_rows", directory = {"misc", "container_expansion"}, transform = false)
    @TransformedConfig(name = "enabled", directory = {"experiment", "entity_damage_source_trace"}, transform = false)
    @TransformedConfig(name = "allow_bad_omen_trigger_raid", directory = {"misc", "revert_raid_changes"}, transform = false)
    @TransformedConfig(name = "give_bad_omen_when_kill_patrol_leader", directory = {"misc", "revert_raid_changes"}, transform = false)
    @TransformedConfig(name = "revert_274911", directory = {"misc", "revert_raid_changes"}, transform = false)
    @TransformedConfig(name = "enabled", directory = {"experiment", "ray_tracking_entity_tracker"}, transform = false)
    @TransformedConfig(name = "skip_marker_armor_stands", directory = {"experiment", "ray_tracking_entity_tracker"}, transform = false)
    @TransformedConfig(name = "check_interval_ms", directory = {"experiment", "ray_tracking_entity_tracker"}, transform = false)
    @TransformedConfig(name = "tracing_distance", directory = {"experiment", "ray_tracking_entity_tracker"}, transform = false)
    @TransformedConfig(name = "hitbox_limit", directory = {"experiment", "ray_tracking_entity_tracker"}, transform = false)
    @ConfigInfo(name = "removed", comments =
            """
                    已移除的配置重定向到此，无任何功能。""")
    public static boolean enabled = true;
}
// Mili end
