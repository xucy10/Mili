package fun.bm.mili.config.modules.function;

import fun.bm.mili.MiliLogger;
import fun.bm.mili.command.PluginIdCommand;
import fun.bm.mili.config.TomlConfigData;
import fun.bm.mili.identity.PluginIdentityBootstrap;
import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.config.flags.DoNotLoad;
import fun.bm.mili.lmili.enums.EnumConfigCategory;
import org.jetbrains.annotations.Nullable;

import java.util.Set;

/**
 * Wires the LMili Plugin ID System into the server bootstrap.
 *
 * <p>Discovered by {@code ConfigsInstance}, which scans
 * {@code fun.bm.mili.config.modules}. On {@link #onLoaded} we install the
 * bootstrap listener and register the {@code /pluginid} command.</p>
 */
@ConfigClassInfo(category = EnumConfigCategory.FUNCTION,
                 name = "plugin-identity-system",
                 comments = "LMili 插件 ID 系统引导。\n"
                         + "启用后，每个 Bukkit 插件都会在 PluginEnableEvent 时注册到\n"
                         + "LMili Identity Registry；重复的 id 会被检测并记录为 PluginIdentityConflict。")
public final class PluginIdentitySystemConfig implements IConfigModule {

    @ConfigInfo(name = "enabled",
                comments = "总开关。设为 false 可禁用整个身份识别系统。")
    private boolean enabled = true;

    @DoNotLoad
    private static volatile PluginIdentityBootstrap BOOTSTRAP;

    @DoNotLoad
    private static volatile PluginIdCommand COMMAND;

    public boolean isEnabled() { return enabled; }

    @Override
    public void onLoaded(final TomlConfigData configInstance,
                         @Nullable final Set<Exception> errors) {
        if (!enabled) {
            MiliLogger.LOGGER.info("[LMiliIdentity] Plugin Identity System disabled by config.");
            return;
        }
        if (BOOTSTRAP == null) {
            BOOTSTRAP = new PluginIdentityBootstrap();
            try {
                BOOTSTRAP.install();
                MiliLogger.LOGGER.info("[LMiliIdentity] Plugin Identity System enabled.");
            } catch (final Throwable t) {
                MiliLogger.LOGGER.error("[LMiliIdentity] Failed to install bootstrap", t);
            }
        }
        if (COMMAND == null) {
            try {
                COMMAND = new PluginIdCommand();
                COMMAND.register();
            } catch (final Throwable t) {
                MiliLogger.LOGGER.error("[LMiliIdentity] Failed to register /pluginid command", t);
            }
        }
    }

    @Override
    public void onUnloaded(final TomlConfigData configInstance) {
        if (COMMAND != null) {
            try { COMMAND.unregister(); } catch (final Throwable ignored) { }
            COMMAND = null;
        }
        BOOTSTRAP = null;
    }

    public static synchronized void resetForTests() {
        BOOTSTRAP = null;
        COMMAND = null;
    }
}