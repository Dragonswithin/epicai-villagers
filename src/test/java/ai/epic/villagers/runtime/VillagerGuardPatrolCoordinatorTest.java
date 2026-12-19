package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import java.util.List;
import java.util.Set;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerGuardPatrolCoordinator}: no loadout supplied, a dwelling cyclic patrol
 * through the posts inside the defended area only, off-duty cancel; stops along the village's streets
 * when it has them, outdoor stops only otherwise; a patrol kept while its guard is briefly unseen; and every patrol
 * ended by the rest's stop and given again at the wake.
 */
final class VillagerGuardPatrolCoordinatorTest {
    @Test
    void oneFreeGuardVisitsTheObservedDeathSiteThenYieldsToOrdinaryDuty() {
        final var core = new VillagerCoreApiFixture();
        final var world = new VillagerWorldFixture();
        final var catalog = new VillagerVillageFeatureCatalog((kind, foundWorld, x, y, z) -> world.location(x + .5, y, z + .5));
        final var patrols = new VillagerGuardPatrolCoordinator(core.navigation, core.outcomes(), catalog);
        final var victim = VillagerResidentViews.view(world, 10, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final var busy = VillagerResidentViews.view(world, 12, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true);
        final var guard = VillagerResidentViews.view(world, 17, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true);
        final var off = VillagerResidentViews.view(world, 11, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.SLEEPING, false);
        final var actual = VillagerResidentViews.capture(102L, busy, guard, off);
        patrols.reportDeath(victim, 100L);
        assertEquals(0, patrols.tick(101L, VillagerResidentViews.capture(99L, victim, guard), Set.of(), true).submitted());
        assertEquals(0, patrols.tick(102L, actual, Set.of(busy.actorId()), false).submitted());
        assertEquals(1, patrols.tick(103L, actual, Set.of(busy.actorId()), true).submitted());
        final var visit = core.navigation.submissions.getFirst();
        assertEquals(guard.actorId(), visit.actorId());
        assertEquals(victim.position().getX(), visit.target().x());
        assertEquals(victim.position().getZ(), visit.target().z());
        assertTrue(patrols.preempt(guard.actorId(), 104L));
        assertEquals(0, patrols.tick(106L, actual, Set.of(), true).submitted(), "the older report is not replayed");
        assertEquals(1, core.navigation.cancelled.size());
    }

    @Test
    void aReportedDeathReplacesOnlyTheRespondingGuardsOrdinaryPatrol() {
        final var core = new VillagerCoreApiFixture();
        final var world = new VillagerWorldFixture();
        final var catalog = new VillagerVillageFeatureCatalog((kind, foundWorld, x, y, z) -> world.location(x + .5, y, z + .5));
        catalog.observe("village-a", world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, world.worldId(), 4, 64, 0)), 0L);
        final var patrols = new VillagerGuardPatrolCoordinator(core.navigation, core.outcomes(), catalog);
        final var victim = VillagerResidentViews.view(world, 12, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final var guard = VillagerResidentViews.view(world, 10, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true);
        final var capture = VillagerResidentViews.capture(100L, guard);
        assertEquals(1, patrols.tick(100L, capture, Set.of(), true).submitted());
        patrols.reportDeath(victim, 101L);
        final var fresh = VillagerResidentViews.capture(141L, guard);
        final var response = patrols.tick(141L, fresh, Set.of(), true);
        assertEquals(1, response.submitted());
        assertEquals(1, response.cancelled());
        assertEquals(12.5, core.navigation.submissions.getLast().target().x());
        assertTrue(core.control.engagements.isEmpty(), "the location is not an enemy identity");
        assertEquals(1, patrols.tick(150L, fresh, Set.of(guard.actorId()), true).cancelled(),
            "actual combat or another holder cuts short a visit");
        assertTrue(patrols.activeActorIds().isEmpty());
    }

    @Test
    void twoDeathsInOneVillageAreVisitedOnceInOrder() {
        final var core = new VillagerCoreApiFixture();
        final var world = new VillagerWorldFixture();
        final var catalog = new VillagerVillageFeatureCatalog((kind, foundWorld, x, y, z) -> world.location(x, y, z));
        final var patrols = new VillagerGuardPatrolCoordinator(core.navigation, core.outcomes(), catalog);
        final var first = VillagerResidentViews.view(world, 7, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final var second = VillagerResidentViews.view(world, 19, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final var guard = VillagerResidentViews.view(world, 12, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true);
        final var other = VillagerResidentViews.view(world, 17, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true);
        final var capture = VillagerResidentViews.capture(140L, guard, other);
        patrols.reportDeath(first, 100L);
        patrols.reportDeath(second, 101L);
        assertEquals(1, patrols.tick(140L, capture, Set.of(), true).submitted());
        assertEquals(guard.actorId(), core.navigation.submissions.getFirst().actorId());
        assertEquals(first.position().getX(), core.navigation.submissions.getFirst().target().x());
        assertEquals(0, patrols.tick(150L, capture, Set.of(), true).submitted());
        core.navigation.arrive(core.navigation.requests.keySet().iterator().next());
        final var resumed = patrols.tick(160L, capture, Set.of(), true);
        assertEquals(1, resumed.completed());
        assertEquals(1, resumed.submitted());
        assertEquals(other.actorId(), core.navigation.submissions.getLast().actorId());
        assertEquals(second.position().getX(), core.navigation.submissions.getLast().target().x());
        assertEquals(2, core.navigation.submissions.size());
    }

    @Test
    void anUnloadedOrOutsideDeathIsNeverAnErrandAndRestDiscardsWaitingReports() {
        final var core = new VillagerCoreApiFixture();
        final var world = new VillagerWorldFixture();
        final var catalog = new VillagerVillageFeatureCatalog((kind, foundWorld, x, y, z) -> world.location(x, y, z));
        final var patrols = new VillagerGuardPatrolCoordinator(core.navigation, core.outcomes(), catalog);
        final var victim = VillagerResidentViews.view(world, 14, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final var outside = VillagerResidentViews.view(world, 190, "miner", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final var guard = VillagerResidentViews.view(world, 4, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true);
        final var fresh = VillagerResidentViews.capture(20L, guard);
        patrols.reportDeath(outside, 1L);
        assertEquals(0, patrols.tick(20L, fresh, Set.of(), true).submitted());
        patrols.reportDeath(victim, 2L);
        world.unloadedChunks.add("0,0");
        assertEquals(0, patrols.tick(22L, fresh, Set.of(), true).submitted());
        world.unloadedChunks.clear();
        assertEquals(0, patrols.tick(2L + VillagerGuardPatrolCoordinator.UNSEEN_TICKS, fresh, Set.of(), true).submitted());
        patrols.reportDeath(victim, 1300L);
        patrols.stop();
        assertEquals(0, patrols.tick(1340L, VillagerResidentViews.capture(1340L, guard), Set.of(), true).submitted());
        assertTrue(core.navigation.submissions.isEmpty());
    }

    @Test
    void suppliesNothingSubmitsCyclicPatrolAndCancelsOffDuty() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
            (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D)
        );
        catalog.observe("village-a", world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, world.worldId(), 0, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, world.worldId(), 12, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, world.worldId(), 20, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, world.worldId(), 90, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, world.worldId(), 4, 100, 0)
        ), 0L);
        final VillagerGuardPatrolCoordinator coordinator =
            new VillagerGuardPatrolCoordinator(core.navigation, core.outcomes(), catalog);
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 8, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        core.actors.register(guard.snapshot());

        final VillagerGuardPatrolCoordinator.PatrolSummary first = coordinator.tick(
            100L, VillagerResidentViews.capture(100L, guard), Set.of(), true
        );

        assertEquals(1, first.guards());
        assertEquals(1, first.submitted());
        assertTrue(core.mannequins.loadouts.isEmpty());
        final NavigationRequest request = core.navigation.submissions.getFirst();
        assertTrue(request.goalSequence().orElseThrow().cyclic());
        assertEquals(VillagerGuardPatrolCoordinator.POST_DWELL_TICKS, request.goalSequence().orElseThrow().dwellTicks());
        assertEquals(3, request.goalSequence().orElseThrow().goals().size());
        assertEquals(12.5D, request.target().x());

        final VillagerGuardPatrolCoordinator.PatrolSummary steady = coordinator.tick(
            200L, VillagerResidentViews.capture(200L, guard), Set.of(), true
        );
        assertEquals(0, steady.submitted());
        assertEquals(1, steady.activePatrols());

        final VillagerGuardPatrolCoordinator.PatrolSummary offDuty = coordinator.tick(
            300L,
            VillagerResidentViews.capture(300L, VillagerResidentViews.withPhase(guard, VillagerDailyPhase.RETURNING_HOME, false)),
            Set.of(),
            true
        );
        assertEquals(1, offDuty.cancelled());
        assertEquals(0, offDuty.activePatrols());
        assertEquals(1, core.navigation.cancelled.size());
    }

    @Test
    void aRestEndsEveryPatrolAndTheWakeGivesItAgain() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
            (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D)
        );
        catalog.observe("village-a", world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, world.worldId(), 0, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, world.worldId(), 12, 64, 0)
        ), 0L);
        final VillagerGuardPatrolCoordinator coordinator =
            new VillagerGuardPatrolCoordinator(core.navigation, core.outcomes(), catalog);
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 8, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        core.actors.register(guard.snapshot());
        assertEquals(1, coordinator.tick(100L, VillagerResidentViews.capture(100L, guard), Set.of(), true).submitted());

        // The rest's first pass: the cyclic walk is cancelled in Core, which it would never end by itself.
        coordinator.stop();
        assertEquals(1, core.navigation.cancelled.size());
        assertTrue(coordinator.activeActorIds().isEmpty());

        // The wake: the guard, still on shift, is given its patrol again.
        assertEquals(1, coordinator.tick(200L, VillagerResidentViews.capture(200L, guard), Set.of(), true).submitted());
    }

    @Test
    void patrolsOnlyOutdoorStopsAndKeepsItsPatrolWhileBrieflyUnseen() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
            (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D)
        );
        catalog.observe("village-a", world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, world.worldId(), 0, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, world.worldId(), 12, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, world.worldId(), 20, 64, 0)
        ), 0L);
        final VillagerGuardPatrolCoordinator coordinator = new VillagerGuardPatrolCoordinator(
            core.navigation, core.outcomes(), catalog, point -> point.getX() != 12.5D, null, ignored -> { }
        );
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 8, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        core.actors.register(guard.snapshot());
        coordinator.tick(100L, VillagerResidentViews.capture(100L, guard), Set.of(), true);
        assertTrue(core.navigation.submissions.getFirst().goalSequence().orElseThrow().goals().stream()
            .noneMatch(goal -> goal.x() == 12.5D), "the workstation's stand point is indoors");

        coordinator.tick(200L, VillagerResidentViews.capture(200L), Set.of(), true);
        assertTrue(core.navigation.cancelled.isEmpty(), "a guard missing from one capture keeps its patrol");
        coordinator.tick(200L + VillagerGuardPatrolCoordinator.UNSEEN_TICKS, VillagerResidentViews.capture(1_400L), Set.of(), true);
        assertEquals(1, core.navigation.cancelled.size(), "one missing that long loses it");
    }

    @Test
    void patrolsAlongTheStreetsWhenTheVillageHasThem() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
            (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D)
        );
        catalog.observe("village-a", world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, world.worldId(), 12, 64, 0)
        ), 0L);
        final VillagerPathWaypoints streets = new VillagerPathWaypoints((pathWorld, x, z) -> z == 0 && x % 2 == 0 ? 63 : Integer.MIN_VALUE);
        final VillagerGuardPatrolCoordinator coordinator = new VillagerGuardPatrolCoordinator(
            core.navigation, core.outcomes(), catalog, point -> true, streets, ignored -> { }
        );
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 8, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        core.actors.register(guard.snapshot());
        coordinator.tick(100L, VillagerResidentViews.capture(100L, guard), Set.of(), true);
        final List<ai.epic.core.api.WorldPosition> goals = core.navigation.submissions.getFirst().goalSequence().orElseThrow().goals();
        assertTrue(goals.size() > 1);
        assertTrue(goals.stream().allMatch(goal -> goal.z() == 0.5D && goal.y() == 64.0D), "every stop stands on the street");
        assertTrue(goals.stream().noneMatch(goal -> goal.x() == 12.5D), "the workstation is not a stop");
    }

    @Test
    void waitsForFeaturesAndHonoursAdmissionTurns() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
            (kind, observedWorld, x, y, z) -> new Location(observedWorld, x, y, z)
        );
        final VillagerGuardPatrolCoordinator coordinator =
            new VillagerGuardPatrolCoordinator(core.navigation, core.outcomes(), catalog);
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 8, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        core.actors.register(guard.snapshot());

        assertEquals(0, coordinator.tick(1L, VillagerResidentViews.capture(1L, guard), Set.of(), true).submitted());
        catalog.observe("village-a", world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, world.worldId(), 0, 64, 0)
        ), 1L);
        assertEquals(0, coordinator.tick(
            1L + VillagerGuardPatrolCoordinator.RETRY_COOLDOWN_TICKS, VillagerResidentViews.capture(2L, guard), Set.of(), false
        ).submitted());
        assertEquals(1, coordinator.tick(
            1L + VillagerGuardPatrolCoordinator.RETRY_COOLDOWN_TICKS, VillagerResidentViews.capture(3L, guard), Set.of(), true
        ).submitted());
        assertTrue(core.navigation.submissions.getFirst().goalSequence().isEmpty());
    }

    @Test
    void preemptionCancelsTheActivePatrolUntilTheCooldownPasses() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
            (kind, observedWorld, x, y, z) -> new Location(observedWorld, x, y, z)
        );
        catalog.observe("village-a", world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, world.worldId(), 0, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, world.worldId(), 20, 64, 0)
        ), 0L);
        final VillagerGuardPatrolCoordinator coordinator =
            new VillagerGuardPatrolCoordinator(core.navigation, core.outcomes(), catalog);
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 8, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        core.actors.register(guard.snapshot());

        assertTrue(!coordinator.preempt(guard.actorId(), 1L));
        assertEquals(1, coordinator.tick(1L, VillagerResidentViews.capture(1L, guard), Set.of(), true).submitted());

        assertTrue(coordinator.preempt(guard.actorId(), 2L));

        assertEquals(1, core.navigation.cancelled.size());
        assertTrue(coordinator.activeActorIds().isEmpty());
        assertEquals(0, coordinator.tick(3L, VillagerResidentViews.capture(3L, guard), Set.of(), true).submitted());
        assertEquals(1, coordinator.tick(
            2L + VillagerGuardPatrolCoordinator.RETRY_COOLDOWN_TICKS,
            VillagerResidentViews.capture(102L, guard), Set.of(), true
        ).submitted());
    }
}
