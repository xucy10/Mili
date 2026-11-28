package fun.bm.mili.config.modules.unsupported;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

/**
 * 禁用 Folia 兼容性检查配置。
 *
 * <p>此类用于控制是否在 Paper/Bukkit 环境中禁用 Folia 兼容性检查。
 * 在纯 Paper 环境中，Folia 检查是不必要的，可以安全禁用。
 *
 * <p>注意：此类为兼容性保留类，新功能请使用 {@link LMiliDisableFoliaCheckConfig}。
 *
 * <p>Mili 接入：本类实现 {@link IConfigModule} 并标注 {@link ConfigClassInfo}，
 * 其字段由 {@code ConfigsInstance} 反射读写 TOML。为避免与
 * {@code LMiliDisableFoliaCheckConfig}（键路径 {@code unsupported.disable-folia-check.*}）
 * 冲突，本类使用独立的键路径 {@code unsupported.disable-check-for-folia-supported.*}。
 *
 * @since 2.0.0
 */
// Mili start - fix: 接入 IConfigModule，此前未实现该接口导致字段永远吃硬编码默认值
@ConfigClassInfo(category = EnumConfigCategory.UNSUPPORTED, name = "disable-check-for-folia-supported")
public final class DisableCheckForFoliaSupported implements IConfigModule {

    /**
     * 是否在 Paper 环境中禁用 Folia 兼容性检查。
     *
     * <p>在纯 Paper 环境中，Folia 检查是不必要的，可以安全禁用。
     */
    @ConfigInfo(name = "disable-for-paper", comments = "是否在 Paper 环境中禁用 Folia 兼容性检查（兼容保留项，推荐使用 unsupported.disable-folia-check）")
    public static volatile boolean disableForPaper = true;

    // Mili start - fix: ConfigsInstance 反射实例化模块要求 public 无参构造，
    // 原私有构造会导致 instanceAllModule() 抛 NoSuchMethodException
    public DisableCheckForFoliaSupported() {}
    // Mili end
}
// Mili end
