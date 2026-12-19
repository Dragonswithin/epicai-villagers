package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.event.CoreEventKind;
import ai.epic.villagers.VillagerCoreApiFixture;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerWorkOutcomes}: world-action, inventory, and entity-interaction
 * ends for watched ids, read from Core's typed details only.
 */
final class VillagerWorkOutcomesTest {
    @Test
    void recordsCompletionsAndFailuresOfWatchedRequestsOnly() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorkOutcomes outcomes = core.workOutcomes();
        final UUID harvest = UUID.randomUUID();
        final UUID pickup = UUID.randomUUID();
        final UUID other = UUID.randomUUID();
        outcomes.watch(harvest);
        outcomes.watch(pickup);

        assertTrue(outcomes.outcome(harvest).isEmpty());
        core.events.publish(CoreEventKind.WORLD_ACTION, null, harvest.toString(), "world_action_completed");
        core.events.publish(CoreEventKind.INVENTORY, null, pickup.toString(), "pickup_failed_item_gone");
        core.events.publish(CoreEventKind.INVENTORY, null, other.toString(), "container_transfer_completed");

        assertTrue(outcomes.outcome(harvest).orElseThrow().completed());
        assertFalse(outcomes.outcome(pickup).orElseThrow().completed());
        assertEquals("pickup_failed_item_gone", outcomes.outcome(pickup).orElseThrow().code());
        assertEquals("not_watched", outcomes.outcome(other).orElseThrow().code());
        outcomes.forget(harvest);
        assertEquals("not_watched", outcomes.outcome(harvest).orElseThrow().code());
    }

    @Test
    void adoptsAnEndCorePublishedBeforeTheRequestWasWatched() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorkOutcomes outcomes = core.workOutcomes();
        final UUID early = UUID.randomUUID();

        core.events.publish(CoreEventKind.INVENTORY, null, early.toString(), "pickup_failed_item_gone");
        outcomes.watch(early);

        assertEquals("pickup_failed_item_gone", outcomes.outcome(early).orElseThrow().code());
    }

    @Test
    void followsEntityInteractionsAndIgnoresBedEntriesAndUntypedEvents() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorkOutcomes outcomes = core.workOutcomes();
        final UUID shear = UUID.randomUUID();
        final UUID bed = UUID.randomUUID();
        final UUID untyped = UUID.randomUUID();
        outcomes.watch(shear);
        outcomes.watch(bed);
        outcomes.watch(untyped);

        core.events.publish(CoreEventKind.CONTROL, null, shear.toString(), "entity_interaction_failed_nothing_to_shear");
        core.events.publish(CoreEventKind.CONTROL, null, bed.toString(), "bed_entry_completed");
        core.events.publish(CoreEventKind.WORLD_ACTION, null, untyped.toString(), "world_action_completed", null);

        assertEquals("entity_interaction_failed_nothing_to_shear", outcomes.outcome(shear).orElseThrow().code());
        assertFalse(outcomes.outcome(shear).orElseThrow().completed());
        assertTrue(outcomes.outcome(bed).isEmpty());
        assertTrue(outcomes.outcome(untyped).isEmpty());
    }
}
