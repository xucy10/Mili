package fun.bm.mili.lmili.commands;

import fun.bm.mili.lmili.command.TPSStabilityCommand;
import fun.bm.mili.lmili.commands.bar.BarCommand;
import fun.bm.mili.lmili.commands.control.ControlCommand;

public class CommandRegister {
    /**
     * Register commands after config loading
     * This method is called after system configuration is fully loaded,
     * used to register commands that depend on complete configuration
     */
    public static void register() {
        new BarCommand().register();
        // AdaptiveRuntime Phase 6：/lmili control 命令树（§3.9 / §6.1）。
        // 命令树注册时取一次 PolicyController 接口引用（D-03：命令层零 Controller 引用）；
        // runtime 未装配时子命令 requires() 返回 false（fail-closed）。
        try {
            new ControlCommand().register();
        } catch (Throwable t) {
            // 命令树注册失败不允许阻断服务器启动（§6.2 规则 10）
            com.mojang.logging.LogUtils.getLogger().warn("[CommandRegister] Failed to register /lmili control tree", t);
        }
        // TPS 稳定器命令（Bukkit CommandExecutor 风格）—— 此前全仓零引用，
        // 导致 runtime/tps 整链（TPSStabilizer / TickMonitorHook / DynamicEntityLimiter）
        // 不可达。该命令没有 leaves RootNode 的 register() 机制，这里通过
        // CommandMap 注册，并在注册时激活监控链（initialize 内部检查
        // TPSStabilityConfig.enabled，禁用时仅记录日志不启动）。
        try {
            org.bukkit.command.Command tpsStabilityCommand = new org.bukkit.command.Command(
                    "tpsstability", "查看和控制 TPS 稳定器状态",
                    "/tpsstability <status|enable|disable|reset>", java.util.List.of()) {
                @Override
                public boolean execute(org.bukkit.command.CommandSender sender, String label, String[] args) {
                    return new TPSStabilityCommand().onCommand(sender, this, label, args);
                }
            };
            // 与其它 mili.admin.* 命令一致：默认仅 OP 可用
            tpsStabilityCommand.setPermission("mili.admin.tpsstability");
            org.bukkit.Bukkit.getCommandMap().register("lmili", tpsStabilityCommand);
            fun.bm.mili.lmili.runtime.tps.TickMonitorHook.getInstance().initialize();
        } catch (Throwable t) {
            // 命令注册失败不允许阻断服务器启动（§6.2 规则 10）
            com.mojang.logging.LogUtils.getLogger().warn("[CommandRegister] Failed to register /tpsstability", t);
        }
        // Nexus 诊断命令（/nexusdiag）；注册失败仅记录，不影响启动
        try {
            fun.bm.mili.nexus.server.NexusDiagnostics.register();
        } catch (Throwable t) {
            com.mojang.logging.LogUtils.getLogger().warn("[CommandRegister] Failed to register /nexusdiag", t);
        }
    }
}
