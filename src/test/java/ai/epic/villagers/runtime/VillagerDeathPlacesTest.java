package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.perception.VisibleEntityFact;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.population.VillagerDeathPlaceStore;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerDeathPlaces}: a bed near a place where a mob killed a resident is
 * held, also after a restart over the same database; a resident standing near that sees a hostile
 * there keeps it held and one that sees none gives it up; and the second dawn after the death gives
 * it up though nobody saw it.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerDeathPlacesTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView witness = VillagerResidentViews.view(
        this.world, 10, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );

    @Test
    void aBedNearAMobDeathIsHeldUntilAResidentSeesThePlaceClear(final VillagerDatabase database) throws IOException {
        final VillagerDeathPlaceStore store = new VillagerDeathPlaceStore(database);
        final VillagerDeathPlaces places = new VillagerDeathPlaces(this.core.perception::scene, store, Logger.getLogger("test"));
        this.world.time(13_000L);
        places.died(this.world.worldId(), 14.5D, 64.0D, 0.5D, 13_000L);
        assertTrue(places.holds(this.world.worldId(), 20, 64, 0));
        assertFalse(places.holds(this.world.worldId(), 40, 64, 0), "a bed farther off is not held");
        assertFalse(places.holds(UUID.randomUUID(), 20, 64, 0));

        final VillagerDeathPlaces restarted = new VillagerDeathPlaces(this.core.perception::scene, store, Logger.getLogger("test"));
        assertTrue(restarted.holds(this.world.worldId(), 20, 64, 0), "the hold outlives a restart");

        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.witness);
        this.core.perception.scenes.put(this.witness.actorId(), List.of(new VisibleEntityFact(UUID.randomUUID(), Optional.empty(),
            "minecraft:zombie", VillagerCoreApiFixture.position(16.0D, 64.0D, 0.5D), Optional.empty(), Map.of("hostile", "true"), false)));
        restarted.tick(1L, capture);
        assertEquals(1, restarted.held(), "a zombie stands there");
        this.core.perception.scenes.put(this.witness.actorId(), List.of());
        restarted.tick(2L, capture);
        assertEquals(1, restarted.held(), "not looked at again before the next check is due");
        restarted.tick(1L + VillagerDeathPlaces.CHECK_PERIOD_TICKS, capture);
        assertEquals(0, restarted.held());
        assertTrue(store.load().isEmpty());
    }

    @Test
    void aPlaceNobodySeesIsGivenUpAtTheSecondDawn() {
        final VillagerDeathPlaces places = new VillagerDeathPlaces(this.core.perception::scene, VillagerDeathPlaceStore.none(), Logger.getLogger("test"));
        places.died(this.world.worldId(), 200.5D, 64.0D, 0.5D, 13_000L);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.witness);
        this.world.time(24_100L);
        places.tick(1L, capture);
        assertEquals(1, places.held(), "the first dawn is when the replacement would come anyway");
        this.world.time(48_000L);
        places.tick(1L + VillagerDeathPlaces.CHECK_PERIOD_TICKS, capture);
        assertEquals(0, places.held());
    }

    @Test
    void theLoadedWorldClockExpiresAHoldWithoutASurvivingWitness(final VillagerDatabase database) throws IOException {
        final var store = new VillagerDeathPlaceStore(database);
        final var places = new VillagerDeathPlaces(this.core.perception::scene, store, Logger.getLogger("test"));
        places.died(this.world.worldId(), 4.5D, 64, 0.5D, 1_000L);
        this.world.time(24_000L);
        places.tick(1L, List.of(), id -> this.world.world());
        assertTrue(places.holds(this.world.worldId(), 4, 64, 0));
        this.world.time(48_000L);
        places.tick(101L, List.of(), id -> null);
        assertTrue(places.holds(this.world.worldId(), 4, 64, 0), "a missing world supplies no clock");
        places.tick(201L, List.of(), id -> this.world.world());
        assertFalse(places.holds(this.world.worldId(), 4, 64, 0));
        assertTrue(store.load().isEmpty());
    }

    @Test
    void aPlaceHeldFromBeforeTheClockWasSetBackIsGivenUp() {
        final VillagerDeathPlaces places = new VillagerDeathPlaces(this.core.perception::scene, VillagerDeathPlaceStore.none(), Logger.getLogger("test"));
        places.died(this.world.worldId(), 200.5D, 64.0D, 0.5D, 100_000L);
        this.world.time(1_000L);
        places.tick(1L, VillagerResidentViews.capture(1L, this.witness));
        assertEquals(0, places.held(), "its hold would run six days where a hold runs two at most");
    }
}
