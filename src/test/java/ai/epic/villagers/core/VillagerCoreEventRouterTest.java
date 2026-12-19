package ai.epic.villagers.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.villagers.VillagerCoreApiFixture;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerCoreEventRouter}: one subscription for the handled kinds,
 * routing by kind, isolation of a failing handler, and closing.
 */
final class VillagerCoreEventRouterTest {
    @Test
    void routesEachKindToItsHandlersAndKeepsDeliveringPastAFailingOne() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final List<String> received = new ArrayList<>();
        final VillagerCoreEventRouter router = new VillagerCoreEventRouter(core.events, Logger.getLogger("test"))
            .on(CoreEventKind.NAVIGATION, "failing", event -> {
                throw new IllegalStateException("handler bug");
            })
            .on(CoreEventKind.NAVIGATION, "navigation", event -> received.add("nav:" + event.code()))
            .on(CoreEventKind.STATE, "state", event -> received.add("state:" + event.code()));

        assertTrue(router.open().succeeded());
        assertEquals(1, core.events.openSubscriptions());
        core.events.publish(CoreEventKind.NAVIGATION, null, null, "navigation_arrived");
        core.events.publish(CoreEventKind.STATE, null, null, "reflex_started_harm_egress");
        core.events.publish(CoreEventKind.NAVIGATION, null, null, "navigation_cancelled");
        core.events.publish(CoreEventKind.CONTROL, null, null, "bed_woken_by_damage");

        assertEquals(List.of("nav:navigation_arrived", "state:reflex_started_harm_egress", "nav:navigation_cancelled"), received);
        assertThrows(IllegalStateException.class, () -> router.on(CoreEventKind.CONTROL, "late", CoreEvent::code));

        router.close();
        router.close();
        core.events.publish(CoreEventKind.NAVIGATION, null, null, "navigation_arrived");
        assertEquals(3, received.size());
        assertEquals(0, core.events.openSubscriptions());
    }
}
