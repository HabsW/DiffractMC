package org.dreeam.leaf.config.modules.opt;

import org.dreeam.leaf.config.ConfigModule;
import org.dreeam.leaf.config.ConfigCategory;
import org.dreeam.leaf.config.annotations.Experimental;
import org.dreeam.leaf.util.LeafConstants;

public class OptimizeDespawn extends ConfigModule {
    public String basePath() {
        return ConfigCategory.PERF.basePath() + ".optimize-mob-despawn";
    }

    @Experimental
    public static boolean enabled = !diffract.Edition.ISLANDS; // Diffract - low edition on (passed the redstone and natural tests)

    @Override
    public void onLoaded() {
        enabled = globalConfig.getBoolean(basePath(), enabled);
        if (enabled) {
            if (!LeafConstants.ENABLE_FMA) {
                LOGGER.info("NOTE: Recommend enabling FMA to work with optimize-mob-despawn.");
            }
        }
    }
}
