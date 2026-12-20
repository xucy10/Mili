package fun.bm.mili.config.modules.function;

import fun.bm.mili.config.IConfigModule;
import fun.bm.mili.config.flags.ConfigClassInfo;
import fun.bm.mili.config.flags.ConfigInfo;
import fun.bm.mili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.FUNCTION, name = "technical-survival-mode")
public class TechnicalSurvivalModeConfig implements IConfigModule {
    @ConfigInfo(name = "enabled", comments =
            """
                    MC 技术性生存模式总开关。
                    启用后会绕过以下 Paper 限制（详见 docs/FARM_TOGGLES.md）：
                    怪物生成计数、漏斗满仓冷却、拥挤伤害（可单独关闭）、
                    末影水晶无敌修复、蜜蜂释放失败冷却、卡住实体 POI 重试延迟。
                    注：原注释提到的「TNT 每刻最大刻数」在 26.2 的 NMS 中没有对应限制读取点，已不列入。""")
    public static boolean enabled = false;

    // Mili start - 显式子开关：默认跟随 TSM 总开关（启用 TSM 时禁用挤压伤害），
    // 让语义可被单独关闭，而不必整体关掉 TSM。
    @ConfigInfo(name = "disable-entity-cramming-damage", comments =
            """
                    TSM 启用时是否禁用原版挤压伤害（max_entity_cramming）。
                    生电运输通道/刷怪塔通常需要禁用，避免生物被挤死；
                    若你的机器依赖挤压伤害（如经验农场），把它设为 false。""")
    public static boolean disableEntityCrammingDamage = true;
    // Mili end
}
