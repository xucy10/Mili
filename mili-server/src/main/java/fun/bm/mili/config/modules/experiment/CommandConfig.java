package fun.bm.mili.config.modules.experiment;

import fun.bm.mili.config.IConfigModule;
import fun.bm.mili.config.flags.ConfigClassInfo;
import fun.bm.mili.config.flags.ConfigInfo;
import fun.bm.mili.config.flags.HotReloadUnsupported;
import fun.bm.mili.config.flags.TransformedConfig;
import fun.bm.mili.enums.EnumConfigCategory;

/**
 * Mili start - merged: 原 fun 版（tick/function/waypoint/scoreboard/save-all）与
 * luminol 版（data/command-block/waypoints）字段并集，统一到 mili 配置域。
 */
@ConfigClassInfo(category = EnumConfigCategory.EXPERIMENT, name = "command")
public class CommandConfig implements IConfigModule {
    @TransformedConfig(name = "enable", directory = {"experiment", "force_the_data_command_to_be_enabled"})
    @ConfigInfo(name = "enable_data_command")
    @HotReloadUnsupported
    public static boolean data = false;

    @TransformedConfig(name = "enabled", directory = {"experiment", "force_enable_command_block_command_execution"})
    @ConfigInfo(name = "enable_command_block", comments = """
            Force to enable command blocks.
            ATTENTION: WOULD CAUSE SERVER CRASHING AS SOME THREADING ISSUE!!!
            DO NOT ENABLE UNLESS YOU KNOW WHAT YOU ARE DOING!!!
            """)
    public static boolean commandBlock = false;

    @ConfigInfo(name = "enable_waypoints_and_waypoint_command", comments = """
            Enable waypoint and waypoint command.
            WARN: Still under testing
            """)
    @HotReloadUnsupported
    public static boolean waypointsAndWaypointCommand = false;

    @ConfigInfo(name = "tick_command_enabled", comments =
            """
                    允许使用 tick 命令""")
    public static boolean tick = false;

    @ConfigInfo(name = "function_command_enabled", comments =
            """
                    允许使用 function 命令""")
    public static boolean function = false;

    @TransformedConfig(name = "enable-waypoint", directory = {"experiment", "waypoint bar"})
    @TransformedConfig(name = "enable-waypoint", directory = {"experiment", "waypoint_bar"})
    @ConfigInfo(name = "waypoint_command_enabled", comments =
            """
                    允许使用 waypoint 命令和定位栏""")
    public static boolean waypoint = false;

    @ConfigInfo(name = "scoreboard_command_enabled", comments =
            """
                    允许使用 scoreboard 命令""")
    public static boolean scoreboard = false;

    @ConfigInfo(name = "enabled", directory = {"save_all_command"}, comments =
            """
                    允许使用 save-all 命令""")
    public static boolean saveAll = false;

    @ConfigInfo(name = "log_all_process", directory = {"save_all_command"}, comments =
            """
                    将 save-all 命令的所有过程记录到控制台""")
    public static boolean logAllProcess = false;

    @ConfigInfo(name = "save_all_command_timeout", directory = {"save_all_command"}, comments = """
            区块保存超时报告前的最大秒数。""")
    public static long saveAllTimeout = 30;
}
// Mili end
