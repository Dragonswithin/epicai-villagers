package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.population.VillagerDeathPlaceStore;
import ai.epic.villagers.population.VillagerResidentDirectory;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.time.Instant;
import java.util.Optional;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerHostileDeaths}: a resident a mob killed while on an errand holds that errand for its
 * village and keeps replacements from beds near where it fell; a fall holds nothing; an errand noted too long before the
 * death holds nothing.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerHostileDeathsTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();

    @Test
    void aHostileDeathOnAnErrandHoldsItAndMarksThePlace(final VillagerDatabase database) throws Exception {
        final VillagerResidentView miner = VillagerResidentViews.view(
            this.world, 14, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerErrandHolds errands = new VillagerErrandHolds(null,
            actorId -> ApiResult.failure(ApiOutcome.UNAVAILABLE, "no_scene", "fixture"),
            (actorId, point) -> ApiResult.failure(ApiOutcome.UNAVAILABLE, "no_ray", "fixture"), Logger.getLogger("test"));
        final VillagerDeathPlaces places = new VillagerDeathPlaces(this.core.perception::scene, new VillagerDeathPlaceStore(database),
            Logger.getLogger("test"));
        final long[] tick = {100L};
        final java.util.List<VillagerResidentView> reports = new java.util.ArrayList<>();
        final long[] captureTick = { tick[0] };
        final VillagerHostileDeaths deaths = new VillagerHostileDeaths(() -> VillagerResidentViews.capture(captureTick[0], miner),
            new VillagerResidentDirectory(), errands, places, id -> this.world.world(), () -> tick[0], (seen, now) -> reports.add(seen));

        errands.on(Set.of(miner.actorId()), VillagerErrandHolds.QUARRY, 100L);
        deaths.onDeath(death(miner, "minecraft:fall"));
        assertTrue(errands.villages(VillagerErrandHolds.QUARRY).isEmpty(), "a fall says nothing of hostiles");

        tick[0] = 100L + VillagerErrandHolds.ERRAND_MEMORY_TICKS + 1L;
        deaths.onDeath(death(miner, "minecraft:mob_attack"));
        assertTrue(errands.villages(VillagerErrandHolds.QUARRY).isEmpty(), "an errand noted too long ago holds nothing");
        assertTrue(places.holds(this.world.worldId(), 14, 64, 0), "the place is marked all the same");

        errands.on(Set.of(miner.actorId()), VillagerErrandHolds.QUARRY, tick[0]);
        deaths.onDeath(death(miner, "minecraft:arrow"));
        assertEquals(Set.of("village-a"), errands.villages(VillagerErrandHolds.QUARRY), "a skeleton's arrow holds the quarry");
        assertFalse(errands.villages(VillagerErrandHolds.DIRT_PIT).contains("village-a"));
        assertTrue(reports.isEmpty(), "an old capture, or a fall, supplies no fresh location for a guard");
        captureTick[0] = tick[0];
        deaths.onDeath(death(miner, "minecraft:arrow"));
        assertEquals(List.of(miner), reports);
    }

    private static CoreEvent death(final VillagerResidentView view, final String damage) {
        return new CoreEvent(1L, CoreEventKind.ACTOR_LIFECYCLE, Optional.of(view.actorId()), Optional.empty(), "actor_died", 1L,
            Instant.EPOCH, Optional.of(new CoreEventDetail.ActorLifecycle(CoreEventDetail.ActorTransition.DIED, Optional.of(damage))),
            CoreEvent.UNKNOWN_BOOT);
    }
}
