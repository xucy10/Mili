package fun.bm.mili.farm;

import fun.bm.mili.config.modules.function.TechnicalSurvivalModeConfig;

/**
 * Mili start - single gating point for 生电（技术性生存）behaviour switches.
 *
 * <p>Patches hook the NMS call sites that carry Paper's machine-hostile limits and ask this
 * class whether the limit should apply. Keeping the decision here (instead of referencing the
 * config class from every patch) means the intent of each switch is documented in one place
 * and new sub-switches can be added without touching more patches.</p>
 *
 * <p>See docs/FARM_TOGGLES.md for the behaviour contract per switch.</p>
 */
public final class FarmToggles {

    private FarmToggles() {}

    /** TSM 总开关：启用后绕过下列 Paper 限制。 */
    public static boolean tsm() {
        return TechnicalSurvivalModeConfig.enabled;
    }

    /**
     * TSM 启用时是否跳过原版挤压伤害（gamerule {@code max_entity_cramming}）。
     * 生电运输通道/刷怪塔常用：避免生物被挤死。可由配置单独关闭。
     */
    public static boolean crammingDamageDisabled() {
        return tsm() && TechnicalSurvivalModeConfig.disableEntityCrammingDamage;
    }
}
