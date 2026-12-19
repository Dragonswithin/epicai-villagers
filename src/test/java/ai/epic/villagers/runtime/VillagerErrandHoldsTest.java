package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.perception.EntitySightSnapshot;
import ai.epic.core.api.perception.ObservationCoverage;
import ai.epic.core.api.perception.ObservationLimitation;
import ai.epic.core.api.perception.SightLine;
import ai.epic.core.api.perception.VisibleEntityFact;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerErrandHolds}: an errand is held for the village whose resident a mob or a player
 * killed on it, and only that errand; it stays held while no guard has seen the place, and ends at the second dawn;
 * a skeleton's arrow and a creeper's blast count as hostile, starvation, a fall, drowning and suffocation do not.
 */
final class VillagerErrandHoldsTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView farmer = VillagerResidentViews.view(
        this.world, 10, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final VillagerErrandHolds holds = new VillagerErrandHolds(null,
        actorId -> ApiResult.failure(ApiOutcome.UNAVAILABLE, "no_scene", "fixture"),
            (actorId, point) -> ApiResult.failure(ApiOutcome.UNAVAILABLE, "no_ray", "fixture"), Logger.getLogger("test"));

    @Test
    void theErrandIsHeldForItsVillageUntilTheSecondDawnWhenNoGuardSeesItClear() {
        this.world.time(3_000L);
        final String village = this.farmer.villageKey();
        this.holds.died(village, VillagerErrandHolds.DIRT_PIT, this.world.worldId(), 149.5D, 96.0D, 172.5D, "Leon", 3_000L);
        assertEquals(Set.of(village), this.holds.villages(VillagerErrandHolds.DIRT_PIT));
        assertTrue(this.holds.villages(VillagerErrandHolds.QUARRY).isEmpty(), "the errand, not the role nor every errand");

        // A farmer near the place is no witness: only a guard's look counts.
        this.holds.tick(1L, VillagerResidentViews.capture(1L, this.farmer));
        assertEquals(Set.of(village), this.holds.villages(VillagerErrandHolds.DIRT_PIT), "still held");

        this.world.time(2L * VillagerErrandHolds.DAY_TICKS);
        this.holds.tick(1L + VillagerErrandHolds.CHECK_TICKS, VillagerResidentViews.capture(2L, this.farmer));
        assertTrue(this.holds.villages(VillagerErrandHolds.DIRT_PIT).isEmpty(), "taken up again at the second dawn");
    }

    @Test
    void guardNeedsAClearRayAndCompleteCurrentEntityCoverageToReleaseTheHold() {
        this.world.time(3_000L);
        final var guard = VillagerResidentViews.view(
            this.world, 10, "guard", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, true);
        final var exactSite = new WorldPosition(this.world.worldId(), "minecraft:overworld", 15.5, 64.8, 0.5, 0, 0);
        final var ray = new AtomicReference<>(new SightLine(false, 5.1, 4));
        final var coverage = new ObservationCoverage(32, 32, 0, 1, true);
        final var observed = new AtomicReference<EntitySightSnapshot>();
        final var holdsWithWitness = new VillagerErrandHolds(null, actor -> ApiResult.success(observed.get()),
            (actor, target) -> {
                assertEquals(guard.actorId(), actor);
                assertEquals(exactSite, target);
                return ApiResult.success(ray.get());
            }, Logger.getLogger("test"));
        final String village = guard.villageKey();
        holdsWithWitness.died(village, VillagerErrandHolds.QUARRY, this.world.worldId(), 15.5, 64, 0.5, "Axel", 3000);

        observed.set(new EntitySightSnapshot(guard.actorId(), List.of(), coverage,
            Set.of(ObservationLimitation.NONE), 0, 1000, Instant.EPOCH));
        holdsWithWitness.tick(0, VillagerResidentViews.capture(0, guard));
        assertEquals(Set.of(village), holdsWithWitness.villages(VillagerErrandHolds.QUARRY), "an occluded site stays held");

        ray.set(new SightLine(true, 5.1, 4));
        observed.set(new EntitySightSnapshot(guard.actorId(), List.of(), new ObservationCoverage(32, 32, 0, 0, false),
            Set.of(ObservationLimitation.UNLOADED_CHUNKS), 200, 200, Instant.EPOCH));
        holdsWithWitness.tick(200, VillagerResidentViews.capture(200, guard));
        assertEquals(Set.of(village), holdsWithWitness.villages(VillagerErrandHolds.QUARRY), "partial capture cannot clear");

        observed.set(new EntitySightSnapshot(guard.actorId(), List.of(), coverage,
            Set.of(ObservationLimitation.NONE), 200, 201, Instant.EPOCH));
        holdsWithWitness.tick(400, VillagerResidentViews.capture(400, guard));
        assertEquals(Set.of(village), holdsWithWitness.villages(VillagerErrandHolds.QUARRY), "stale capture cannot clear");

        final var hostile = new VisibleEntityFact(UUID.randomUUID(), Optional.empty(), "minecraft:zombie", exactSite,
            Optional.empty(), Map.of("hostile", "true"), false);
        observed.set(new EntitySightSnapshot(guard.actorId(), List.of(hostile), coverage,
            Set.of(ObservationLimitation.NONE), 600, 600, Instant.EPOCH));
        holdsWithWitness.tick(600, VillagerResidentViews.capture(600, guard));
        assertEquals(Set.of(village), holdsWithWitness.villages(VillagerErrandHolds.QUARRY), "a visible hostile keeps the hold");

        observed.set(new EntitySightSnapshot(guard.actorId(), List.of(), coverage,
            Set.of(ObservationLimitation.NONE), 800, 800, Instant.EPOCH));
        holdsWithWitness.tick(800, VillagerResidentViews.capture(800, guard));
        assertTrue(holdsWithWitness.villages(VillagerErrandHolds.QUARRY).isEmpty(), "a valid daylight witness releases the hold");
    }

    @Test
    void anArrowAndABlastAreHostileAndHungerAndAFallAreNot() {
        assertTrue(VillagerErrandHolds.hostile("minecraft:arrow"), "shot by a skeleton");
        assertTrue(VillagerErrandHolds.hostile("minecraft:explosion"), "blown up by a creeper");
        assertTrue(VillagerErrandHolds.hostile("mob_attack"));
        assertTrue(VillagerErrandHolds.hostile("minecraft:player_attack"));
        for (String other : new String[] {"minecraft:starve", "minecraft:fall", "minecraft:drown", "minecraft:in_wall", "minecraft:lava", ""}) {
            assertFalse(VillagerErrandHolds.hostile(other), other + " says nothing about hostiles at a place");
        }
    }
}
