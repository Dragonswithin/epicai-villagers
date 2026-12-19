package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationState;
import ai.epic.villagers.VillagerCoreApiFixture;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerNavigationOutcomes}: watched ends, early ends, foreign ids, forgetting. */
final class VillagerNavigationOutcomesTest {
    @Test
    void recordsTheEndOfWatchedRequestsOnly() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerNavigationOutcomes outcomes = core.outcomes();
        final NavigationRequestId arriving = NavigationRequestId.random();
        final NavigationRequestId failing = NavigationRequestId.random();
        final NavigationRequestId foreign = NavigationRequestId.random();
        outcomes.watch(arriving);
        outcomes.watch(failing);

        assertFalse(outcomes.ended(arriving));
        core.events.publish(CoreEventKind.NAVIGATION, null, arriving.value().toString(), "navigation_arrived");
        core.events.publish(CoreEventKind.NAVIGATION, null, failing.value().toString(), "navigation_failed_no_route");
        core.events.publish(CoreEventKind.NAVIGATION, null, foreign.value().toString(), "navigation_cancelled");
        core.events.publish(CoreEventKind.NAVIGATION, null, "not-a-uuid", "navigation_arrived");

        assertTrue(outcomes.outcome(arriving).orElseThrow().arrived());
        assertEquals(NavigationState.FAILED, outcomes.outcome(failing).orElseThrow().state());
        assertEquals("navigation_failed_no_route", outcomes.outcome(failing).orElseThrow().code());
        assertEquals(2, outcomes.trackedCount());
        assertEquals("not_watched", outcomes.outcome(foreign).orElseThrow().code());

        outcomes.forget(arriving);
        outcomes.forget(failing);
        assertEquals(0, outcomes.trackedCount());
    }

    @Test
    void adoptsAnEndCorePublishedBeforeTheRequestWasWatched() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerNavigationOutcomes outcomes = core.outcomes();
        final NavigationRequestId early = NavigationRequestId.random();

        core.events.publish(CoreEventKind.NAVIGATION, null, early.value().toString(), "navigation_failed_actor_unavailable");
        outcomes.watch(early);

        assertEquals(NavigationState.FAILED, outcomes.outcome(early).orElseThrow().state());
    }
}
