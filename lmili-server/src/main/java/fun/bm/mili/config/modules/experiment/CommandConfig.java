package fun.bm.mili.config.modules.experiment;

/**
 * 命令实验开关的常量持有类。
 *
 * <p>{@code experiment.command} 配置块已在 26.2 配置清理中移除：这些开关默认关闭，
 * 且被 NMS 补丁（{@code Commands} / {@code BaseCommandBlock}）以静态字段形式直接引用，
 * 无法随配置模块一并删除，故保留等价常量以维持编译与既有行为。</p>
 */
public final class CommandConfig {

    /** 是否注册 data 命令。 */
    public static final boolean data = false;

    /** 是否允许命令方块执行命令。 */
    public static final boolean commandBlock = false;

    /** 是否注册 waypoint 命令与定位栏。 */
    public static final boolean waypointsAndWaypointCommand = false;

    // Mili start - 以下开关在 LMili 的配置清理中随 experiment.command 块一并移除，
    // 但 Mili 侧的 Carpet 兼容层（CarpetCompatSync）与 save-all 流程仍按静态字段读写，
    // 故保留等价的可变静态字段以维持既有行为，不重新引入配置注解体系。
    /** 允许使用 tick 命令（由 Carpet 兼容层同步）。 */
    public static boolean tick = false;

    /** 允许使用 function 命令。 */
    public static boolean function = false;

    /** 允许使用 scoreboard 命令。 */
    public static boolean scoreboard = false;

    /** 允许使用 save-all 命令。 */
    public static boolean saveAll = false;

    /** 将 save-all 命令的所有过程记录到控制台。 */
    public static boolean logAllProcess = false;

    /** 区块保存超时报告前的最大秒数。 */
    public static long saveAllTimeout = 30;
    // Mili end

    private CommandConfig() {}
}
