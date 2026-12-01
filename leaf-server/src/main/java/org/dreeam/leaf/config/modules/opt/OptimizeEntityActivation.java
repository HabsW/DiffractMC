package org.dreeam.leaf.config.modules.opt;

import org.dreeam.leaf.config.ConfigModule;
import org.dreeam.leaf.config.ConfigCategory;
import org.dreeam.leaf.config.annotations.Experimental;

public class OptimizeEntityActivation extends ConfigModule {

    public String getBasePath() {
        return ConfigCategory.PERF.basePath() + ".optimize-entity-activation";
    }

    @Experimental
    public static boolean enabled = !diffract.Edition.ISLANDS; // Diffract - low edition on (passed the redstone and natural tests)

    @Override
    public void onLoaded() {
        enabled = globalConfig.getBoolean(getBasePath(), enabled);
    }
}
