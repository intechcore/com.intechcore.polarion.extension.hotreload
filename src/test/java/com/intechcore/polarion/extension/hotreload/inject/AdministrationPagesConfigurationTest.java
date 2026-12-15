package com.intechcore.polarion.extension.hotreload.inject;

import com.intechcore.polarion.extension.hotreload.internal.Reflect;
import org.apache.hivemind.impl.ConfigurationPointImpl;
import org.apache.hivemind.impl.ShutdownCoordinatorImpl;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AdministrationPagesConfigurationTest {

    @Test
    void buildsLazyElementsAndUpdatesTheProxyConsumersHold() {
        ConfigurationPointImpl point = new ConfigurationPointImpl();
        point.setShutdownCoordinator(new ShutdownCoordinatorImpl());
        List<?> heldByConsumer = point.getElements();

        ContributionInjector.syncElements(point, List.of("a", "b"));

        assertThat(point.getElements()).isEqualTo(List.of("a", "b"));
        assertThat(heldByConsumer).isEqualTo(List.of("a", "b"));
    }

    @Test
    void keepsTheDeclaredOrderAndAppendsNewEntries() {
        ConfigurationPointImpl point = new ConfigurationPointImpl();
        Reflect.setField(point, "_elements", List.of("a", "b", "c"));

        ContributionInjector.syncElements(point, List.of("c", "d", "a"));

        assertThat(point.getElements()).isEqualTo(List.of("a", "c", "d"));
    }
}
