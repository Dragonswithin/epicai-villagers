package ai.epic.villagers.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.OwnerKey;
import ai.epic.villagers.VillagerCoreApiFixture;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerActorListing}: paging the actors Villagers controls, keeping only
 * its own namespace, and reporting incomplete listings.
 */
final class VillagerActorListingTest {
    @Test
    void pagesTheControlledActorsAndKeepsOnlyVillagersOwners() {
        final VillagerCoreApiFixture fixture = new VillagerCoreApiFixture();
        for (int index = 0; index < 260; index++) {
            final String namespace = index % 5 == 0 ? "other-plugin" : "epicai-villagers";
            fixture.actors.register(VillagerCoreApiFixture.snapshot(
                ActorId.random(),
                new OwnerKey(namespace, "actor-" + index),
                null,
                true,
                UUID.randomUUID()
            ));
        }

        final VillagerActorListing listing = VillagerActorListing.read(fixture.actors);

        assertTrue(listing.complete());
        assertEquals(208, listing.actors().size());
        assertEquals(2, fixture.actors.controlledListings);
        assertTrue(listing.actors().stream()
            .allMatch(summary -> "epicai-villagers".equals(summary.ownerKey().namespace())));
    }

    @Test
    void reportsAnIncompleteListingInsteadOfAnEmptyVillage() {
        final VillagerCoreApiFixture fixture = new VillagerCoreApiFixture();
        fixture.actors.listingFails = true;

        final VillagerActorListing listing = VillagerActorListing.read(fixture.actors);

        assertFalse(listing.complete());
        assertEquals("actor_registry_not_ready", listing.failureCode());
    }
}
