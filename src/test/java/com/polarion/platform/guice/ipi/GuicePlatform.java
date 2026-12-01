package com.polarion.platform.guice.ipi;

import com.polarion.platform.core.IPlatform;

/**
 * Stands in for the platform class of Polarion 2612, which is not on the test class path.
 * ContributionInjector recognizes it by its name and asks it for the HiveMind platform behind it.
 */
public class GuicePlatform implements IPlatform {

    public static final Object HIVE_MIND_PLATFORM = new Object();

    public static Object getHiveMindPlatform() {
        return HIVE_MIND_PLATFORM;
    }

    @Override
    public <T> T lookupService(Class<T> serviceClass) {
        return null;
    }
}
