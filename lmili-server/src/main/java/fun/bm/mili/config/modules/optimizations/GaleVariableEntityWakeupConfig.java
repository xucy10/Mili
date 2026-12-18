package fun.bm.mili.config.modules.optimizations;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.OPTIMIZATIONS, name = "variable_entity_waking_up")
public class GaleVariableEntityWakeupConfig implements IConfigModule {
    @ConfigInfo(name = "entity_wakeup_duration_ratio_standard_deviation", comments = """
            若将该值设为任意大于 0 的数，非活跃实体将随时间分散地被唤醒，而不是大量实体同时唤醒，让实体表现更自然。
            本设置是休眠时长的变异系数，即 σ / μ（标准差与均值之比）。

            换句话说，本设置就是 σ 值，常规休眠时长会乘上 normal_distribution(μ = 1, σ) 的因子。
            若给定值 ≤ 0，则禁用可变实体唤醒。""")
    public static double entityWakeUpDurationRatioStandardDeviation = 0.2;
}