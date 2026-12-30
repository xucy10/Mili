package fun.bm.mili.misc;

import fun.bm.mili.config.modules.optimizations.TechnicalMCOptimizerConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Mili start - semantic tests for the TechnicalMCOptimizer predicates that NMS patches now
 * consult. The critical property is the OFF behaviour: a disabled optimizer must be
 * completely inert (never change vanilla decisions); only an explicit configuration may
 * alter them.
 */
class TechnicalMCOptimizerTest {

    private void withConfig(Runnable body) {
        boolean oldEnabled = TechnicalMCOptimizerConfig.enabled;
        int oldHopper = TechnicalMCOptimizerConfig.hopperTickRate;
        int oldDispenser = TechnicalMCOptimizerConfig.dispenserTickRate;
        boolean oldMinecart = TechnicalMCOptimizerConfig.minecartTickOptimization;
        boolean oldMerge = TechnicalMCOptimizerConfig.itemEntityMergeOptimization;
        double oldMergeDist = TechnicalMCOptimizerConfig.maxItemMergeDistance;
        try {
            body.run();
        } finally {
            TechnicalMCOptimizerConfig.enabled = oldEnabled;
            TechnicalMCOptimizerConfig.hopperTickRate = oldHopper;
            TechnicalMCOptimizerConfig.dispenserTickRate = oldDispenser;
            TechnicalMCOptimizerConfig.minecartTickOptimization = oldMinecart;
            TechnicalMCOptimizerConfig.itemEntityMergeOptimization = oldMerge;
            TechnicalMCOptimizerConfig.maxItemMergeDistance = oldMergeDist;
        }
    }

    @Test
    void hopperAndDispenserAreInertWhenDisabled() {
        withConfig(() -> {
            TechnicalMCOptimizerConfig.enabled = false;
            TechnicalMCOptimizerConfig.hopperTickRate = 0;      // would pause every hopper
            TechnicalMCOptimizerConfig.dispenserTickRate = 0;   // would pause every dispenser
            assertFalse(TechnicalMCOptimizer.shouldSkipHopperTick(), "disabled optimizer must not skip");
            assertFalse(TechnicalMCOptimizer.shouldSkipDispenserTick(), "disabled optimizer must not skip");
        });
    }

    @Test
    void zeroRatePausesWhenEnabled() {
        withConfig(() -> {
            TechnicalMCOptimizerConfig.enabled = true;
            TechnicalMCOptimizerConfig.hopperTickRate = 0;
            TechnicalMCOptimizerConfig.dispenserTickRate = 0;
            assertTrue(TechnicalMCOptimizer.shouldSkipHopperTick());
            assertTrue(TechnicalMCOptimizer.shouldSkipDispenserTick());
        });
    }

    @Test
    void minecartOnlySkipsEmptyUnload() {
        withConfig(() -> {
            TechnicalMCOptimizerConfig.enabled = false;
            TechnicalMCOptimizerConfig.minecartTickOptimization = true;
            assertFalse(TechnicalMCOptimizer.shouldOptimizeMinecart(false, false), "inert when disabled");

            TechnicalMCOptimizerConfig.enabled = true;
            TechnicalMCOptimizerConfig.minecartTickOptimization = false;
            assertFalse(TechnicalMCOptimizer.shouldOptimizeMinecart(false, false), "inert when switch off");

            TechnicalMCOptimizerConfig.minecartTickOptimization = true;
            assertTrue(TechnicalMCOptimizer.shouldOptimizeMinecart(false, false));
            assertFalse(TechnicalMCOptimizer.shouldOptimizeMinecart(true, false), "passenger present");
            assertFalse(TechnicalMCOptimizer.shouldOptimizeMinecart(false, true), "cargo present");
        });
    }

    @Test
    void itemMergeIsAllowedUnlessShrunkByConfig() {
        withConfig(() -> {
            TechnicalMCOptimizerConfig.enabled = false;
            TechnicalMCOptimizerConfig.itemEntityMergeOptimization = true;
            TechnicalMCOptimizerConfig.maxItemMergeDistance = 0.5;
            assertTrue(TechnicalMCOptimizer.shouldMergeItemEntities(0.25), "vanilla merge untouched when disabled");

            TechnicalMCOptimizerConfig.enabled = true;
            TechnicalMCOptimizerConfig.itemEntityMergeOptimization = false;
            assertTrue(TechnicalMCOptimizer.shouldMergeItemEntities(0.25), "vanilla merge untouched when switch off");

            TechnicalMCOptimizerConfig.itemEntityMergeOptimization = true;
            assertTrue(TechnicalMCOptimizer.shouldMergeItemEntities(0.25));
            assertFalse(TechnicalMCOptimizer.shouldMergeItemEntities(0.36), "outside configured distance");
        });
    }
}
