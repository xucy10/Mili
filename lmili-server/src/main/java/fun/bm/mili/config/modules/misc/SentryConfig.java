package fun.bm.mili.config.modules.misc;

import fun.bm.mili.config.TomlConfigData;
import gg.pufferfish.pufferfish.sentry.SentryManager;
import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.CommandSuggestions;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;
import org.apache.logging.log4j.Level;
import org.jetbrains.annotations.Nullable;

import java.util.Set;

@ConfigClassInfo(category = EnumConfigCategory.MISC, name = "sentry")
public class SentryConfig implements IConfigModule {

    @ConfigInfo(name = "dsn", comments =
            " 用于改进错误日志的 Sentry DSN，留空则禁用。\n" +
                    " 可从 https://sentry.io/ 获取。")
    public static String sentryDsn = "";

    @CommandSuggestions(suggest = {"OFF", "FATAL", "ERROR", "WARN", "INFO", "DEBUG", "TRACE", "ALL"})
    @ConfigInfo(name = "log_level", comments = " 大于等于该等级的日志将被记录。")
    public static String logLevel = "WARN";

    @ConfigInfo(name = "only_log_thrown", comments = " 启用后仅记录带 Throwable 的日志。")
    public static boolean onlyLogThrown = true;

    @Override
    public void onLoaded(TomlConfigData configInstance, @Nullable Set<Exception> exs) {
        String sentryEnvironment = System.getenv("SENTRY_DSN");

        sentryDsn = sentryEnvironment != null && !sentryEnvironment.isBlank()
                ? sentryEnvironment
                : configInstance.contains("sentry.dsn") ? configInstance.get("sentry.dsn") : sentryDsn;

        logLevel = configInstance.contains("sentry.log-level") ? configInstance.get("sentry.log-level") : logLevel;
        onlyLogThrown = configInstance.contains("sentry.only-log-thrown") ? configInstance.get("sentry.only-log-thrown") : onlyLogThrown;

        if (sentryDsn != null && !sentryDsn.isBlank()) {
            SentryManager.init(Level.getLevel(logLevel));
        }
    }
}