package fun.bm.mili.nexus.server;

import com.mojang.logging.LogUtils;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.slf4j.Logger;

import java.util.List;

/**
 * Nexus 诊断命令 —— {@code /nexusdiag}，仅 OP（权限 mili.admin.nexus）。
 *
 * <p>输出事实：运行状态、会话数、指标摘要、计算引擎与缓存统计、区块智能与
 * 媒体服务诊断。不做任何隐藏状态修改。
 */
public final class NexusDiagnostics {

    private static final Logger LOGGER = LogUtils.getLogger();

    private NexusDiagnostics() {
    }

    /** 注册命令；失败仅记录，不阻断服务器启动。 */
    public static void register() {
        try {
            final Command command = new Command("nexusdiag",
                    "Show LMili Nexus runtime diagnostics", "/nexusdiag", List.of()) {
                @Override
                public boolean execute(final CommandSender sender, final String label, final String[] args) {
                    return run(sender);
                }
            };
            command.setPermission("mili.admin.nexus");
            Bukkit.getCommandMap().register("lmili", command);
        } catch (final Throwable t) {
            LOGGER.warn("[Nexus] failed to register /nexusdiag: {}", t.toString());
        }
    }

    /** 执行诊断输出。 */
    public static boolean run(final CommandSender sender) {
        final NexusManager manager = NexusManager.get();
        sender.sendMessage("§b[Nexus] state=" + (manager != null && manager.isEnabled() ? "running" : "stopped/disabled"));
        if (manager == null) {
            return true;
        }
        sender.sendMessage("§7sessions=" + manager.sessions().size());
        for (final NexusSession session : manager.sessions()) {
            sender.sendMessage(String.format(
                    "§7- %s handshaked=%s caps=%s proto=%d",
                    session.playerName(), session.isHandshaked(),
                    session.capabilities(), session.negotiatedProtocolVersion()));
        }
        sender.sendMessage("§7metrics=" + manager.metrics().summary());
        if (manager.computeEngine() != null) {
            sender.sendMessage("§7compute=" + manager.computeEngine().stats());
        }
        if (manager.chunkIntelligence() != null) {
            sender.sendMessage("§7chunk=" + manager.chunkIntelligence().diagnostics());
        }
        if (manager.mediaService() != null) {
            sender.sendMessage("§7media=" + manager.mediaService().diagnostics());
        }
        return true;
    }
}
