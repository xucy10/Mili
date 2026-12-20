package fun.bm.mili.farm;

import fun.bm.mili.config.modules.function.TechnicalSurvivalModeConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Mili start - regression tests for the TSM gate (Batch 3 wiring).
 * <p>The gate must stay inert while TSM is disabled (default) so existing servers keep
 * Paper/vanilla behaviour, and must respect the explicit cramming sub-switch.</p>
 */
class FarmTogglesTest {

    @Test
    void disabledByDefaultAndFollowsTotalSwitch() {
        boolean oldEnabled = TechnicalSurvivalModeConfig.enabled;
        boolean oldCramming = TechnicalSurvivalModeConfig.disableEntityCrammingDamage;
        try {
            TechnicalSurvivalModeConfig.enabled = false;
            TechnicalSurvivalModeConfig.disableEntityCrammingDamage = true;
            assertFalse(FarmToggles.tsm());
            assertFalse(FarmToggles.crammingDamageDisabled(), "inert while TSM is off");

            TechnicalSurvivalModeConfig.enabled = true;
            assertTrue(FarmToggles.tsm());
            assertTrue(FarmToggles.crammingDamageDisabled());

            // sub-switch wins over the total switch
            TechnicalSurvivalModeConfig.disableEntityCrammingDamage = false;
            assertTrue(FarmToggles.tsm());
            assertFalse(FarmToggles.crammingDamageDisabled());
        } finally {
            TechnicalSurvivalModeConfig.enabled = oldEnabled;
            TechnicalSurvivalModeConfig.disableEntityCrammingDamage = oldCramming;
        }
    }
}
