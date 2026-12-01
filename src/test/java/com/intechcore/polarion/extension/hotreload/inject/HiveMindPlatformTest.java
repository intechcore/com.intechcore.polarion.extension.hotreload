package com.intechcore.polarion.extension.hotreload.inject;

import com.polarion.platform.core.IPlatform;
import com.polarion.platform.core.PlatformContext;
import com.polarion.platform.guice.ipi.GuicePlatform;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

class HiveMindPlatformTest {

    @Test
    void takesThePlatformItselfUpToPolarion2606() {
        IPlatform platform = mock(IPlatform.class);
        try (MockedStatic<PlatformContext> context = mockStatic(PlatformContext.class)) {
            context.when(PlatformContext::getPlatform).thenReturn(platform);

            assertSame(platform, ContributionInjector.hiveMindPlatform());
        }
    }

    @Test
    void takesTheHiveMindPlatformBehindGuicePlatformSincePolarion2612() {
        try (MockedStatic<PlatformContext> context = mockStatic(PlatformContext.class)) {
            context.when(PlatformContext::getPlatform).thenReturn(new GuicePlatform());

            assertSame(GuicePlatform.HIVE_MIND_PLATFORM, ContributionInjector.hiveMindPlatform());
        }
    }
}
