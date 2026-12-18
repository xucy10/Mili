package fun.bm.mili.config.modules.misc;

import fun.bm.mili.config.TomlConfigData;
import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.config.flags.DoNotLoad;
import fun.bm.mili.lmili.enums.EnumConfigCategory;
import fun.bm.mili.lmili.utils.AutoUpdateHelper;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Set;

@ConfigClassInfo(
        category = EnumConfigCategory.MISC,
        name = "auto_update",
        comments = """
                按计划检查 GitHub Releases 获取更新的 Mili jar。
                下载内容暂存在 auto_update/mili，并写入 auto_update/core.path，
                供 Hyacinthusclip 在下次重启时消费。
                若设置了 target_jar_path，Mili 还会尝试直接替换该启动器 jar。"""
)
public class AutoUpdateConfig implements IConfigModule {
    @ConfigInfo(name = "enabled", comments = "Mili 是否自动检查更新。")
    public static boolean enabled = false;

    @ConfigInfo(name = "check_times", comments = "每日检查时间列表（HH:mm），基于服务器本地时区。")
    public static List<String> checkTimes = List.of("06:00");

    @ConfigInfo(name = "allow_prerelease", comments = "选择更新时是否允许预发布版本。")
    public static boolean allowPrerelease = false;

    @ConfigInfo(name = "target_jar_path", comments = """
            可选的启动器 jar 路径，用于在下载成功后替换。
            留空则保留在 auto_update/mili 暂存，
            由 Hyacinthusclip 在重启时通过 auto_update/core.path 切换。""")
    public static String targetJarPath = "";

    @DoNotLoad
    public AutoUpdateHelper instance = null;

    @Override
    public void onLoaded(TomlConfigData configInstance, @Nullable Set<Exception> exs) {
        if (enabled) {
            if (instance == null) {
                instance = new AutoUpdateHelper();
            }
            instance.load(false);
        }
    }

    @Override
    public void onUnloaded(TomlConfigData configInstance) {
        if (instance != null) instance.shutdown();
    }
}
