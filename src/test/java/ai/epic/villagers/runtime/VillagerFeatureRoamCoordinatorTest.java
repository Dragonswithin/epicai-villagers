package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.navigation.GoalSequence;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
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
 * Unit tests for {@link VillagerFeatureRoamCoordinator} driven through the Core API double:
 * itineraries as one dwelling goal sequence, the final pause, cancellation, reservations, and
 * the deadline that stops during reflex episodes; the level rule read from the ground a walker stands on, so a roof
 * over it refuses nothing while a pit on the way does, each passed-over stop said once; no stroll to the stop the
 * resident stands on; and, through this owner, which alone runs it, {@link VillagerLevelWalkBack}: the walk back of an
 * idle resident standing off its village's level, its goals, its wait after a failed walk and the cut-off's back-off.
 */
final class VillagerFeatureRoamCoordinatorTest {
    @Test
    void diligenceCanLeaveIdleTurnsForWorkWithoutChangingNeutralRoamOrBusyVetoes() {
        final var core=new VillagerCoreApiFixture();final var world=new VillagerWorldFixture();
        final var view=VillagerResidentViews.view(world,4,"baker",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
        final var work=new VillagerFeatureRoamCoordinator(core.navigation,core.outcomes(),catalog(world,0,10));
        final double[] diligence={1.0D};final int[] draws={0};
        work.diligence(identity->diligence[0],()->{ draws[0]++;return 0; });
        assertEquals(0,work.tick(1,VillagerResidentViews.capture(1,view),Set.of(),Set.of(),true).submitted());
        assertTrue(core.navigation.submissions.isEmpty());assertEquals(1,draws[0]);
        diligence[0]=0.5D;
        assertEquals(0,work.tick(101,VillagerResidentViews.capture(101,view),Set.of(view.actorId()),Set.of(),true).submitted());
        assertEquals(1,work.tick(102,VillagerResidentViews.capture(102,view),Set.of(),Set.of(),true).submitted());
        assertEquals(1,draws[0],"neutral preserves admission without consuming a new random draw");
    }

    @Test
    void walksOneItineraryPausesAtTheLastStopAndCancelsWhenTheDayEnds() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerVillageFeatureCatalog catalog = catalog(world, 0, 10);
        final VillagerFeatureRoamCoordinator coordinator =
            new VillagerFeatureRoamCoordinator(core.navigation, core.outcomes(), catalog);
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 8, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final VillagerResidentCapture capture = VillagerResidentViews.capture(100L, baker, guard);

        final VillagerFeatureRoamCoordinator.RoamSummary first = coordinator.tick(100L, capture, Set.of(), Set.of(), true);

        assertEquals(1, first.roamers());
        assertEquals(1, first.submitted());
        assertEquals(Set.of(baker.actorId()), coordinator.activeActorIds());
        final NavigationRequestId request = core.navigation.requestsFor(baker.actorId()).getFirst();
        final GoalSequence itinerary = core.navigation.requests.get(request).goalSequence().orElseThrow();
        assertFalse(itinerary.cyclic());
        assertEquals(2, itinerary.goals().size());
        assertEquals(VillagerFeatureRoamCoordinator.FEATURE_DWELL_TICKS, itinerary.dwellTicks());

        core.navigation.arrive(request);
        final VillagerFeatureRoamCoordinator.RoamSummary arrived = coordinator.tick(200L, capture, Set.of(), Set.of(), true);
        assertEquals(1, arrived.arrived());
        assertEquals(0, arrived.completed());

        final VillagerFeatureRoamCoordinator.RoamSummary dwelled = coordinator.tick(
            200L + VillagerFeatureRoamCoordinator.FEATURE_DWELL_TICKS, capture, Set.of(), Set.of(), true
        );
        assertEquals(1, dwelled.completed());
        assertTrue(coordinator.activeActorIds().isEmpty());

        final VillagerFeatureRoamCoordinator.RoamSummary next = coordinator.tick(400L, capture, Set.of(), Set.of(), true);
        assertEquals(1, next.submitted());
        final NavigationRequestId second = core.navigation.requestsFor(baker.actorId()).getLast();

        final VillagerResidentCapture evening = VillagerResidentViews.capture(
            500L, VillagerResidentViews.withPhase(baker, VillagerDailyPhase.RETURNING_HOME, false), guard
        );
        final VillagerFeatureRoamCoordinator.RoamSummary cancelled = coordinator.tick(500L, evening, Set.of(), Set.of(), true);
        assertEquals(1, cancelled.cancelled());
        assertEquals(List.of(second), core.navigation.cancelled);
        assertEquals(0, cancelled.submitted());
    }

    @Test
    void busyActorsAndIncompleteCapturesAreLeftAlone() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerFeatureRoamCoordinator coordinator =
            new VillagerFeatureRoamCoordinator(core.navigation, core.outcomes(), catalog(world, 0));
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );

        assertEquals(0, coordinator.tick(1L, VillagerResidentViews.capture(1L, baker), Set.of(baker.actorId()), Set.of(), true).submitted());
        assertTrue(coordinator.tick(2L, VillagerResidentCapture.incomplete(2L), Set.of(), Set.of(), true).skipped());
        assertEquals(0, coordinator.tick(3L, VillagerResidentViews.capture(3L, baker), Set.of(), Set.of(), false).submitted());
        assertTrue(core.navigation.submissions.isEmpty());
    }

    @Test
    void noStrollIsAskedWhileCoresPlannerHasRequestsWaiting() {
        // Live 2026-12-03 on the test server: strolls shared Core's four saturated planner workers with work walks.
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerFeatureRoamCoordinator coordinator =
            new VillagerFeatureRoamCoordinator(core.navigation, core.outcomes(), catalog(world, 0));
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        core.navigation.health = health(12);
        assertEquals(0, coordinator.tick(1L, VillagerResidentViews.capture(1L, baker), Set.of(), Set.of(), true).submitted());
        assertTrue(core.navigation.submissions.isEmpty());
        core.navigation.health = health(0);
        assertEquals(1, coordinator.tick(2L, VillagerResidentViews.capture(2L, baker), Set.of(), Set.of(), true).submitted());
    }

    private static ai.epic.core.api.navigation.RoutingHealthSnapshot health(final int queued) {
        return new ai.epic.core.api.navigation.RoutingHealthSnapshot(4, 4, "test", queued, java.time.Duration.ZERO, 0L, 0.0D,
            20.0D, 10.0D, 1.0D, 1.0D, 1.0D, java.time.Instant.EPOCH);
    }

    @Test
    void aSingleFreeFeatureIsVisitedAsOneGoalAndReservedFromOthers() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerFeatureRoamCoordinator coordinator =
            new VillagerFeatureRoamCoordinator(core.navigation, core.outcomes(), catalog(world, 0));
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentView potter = VillagerResidentViews.view(
            world, 6, "potter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, baker, potter);

        assertEquals(1, coordinator.tick(1L, capture, Set.of(), Set.of(), true).submitted());
        final NavigationRequest visit = core.navigation.submissions.getFirst();
        assertTrue(visit.goalSequence().isEmpty());

        assertEquals(0, coordinator.tick(2L, capture, Set.of(), Set.of(), true).submitted());
        assertEquals(1, core.navigation.submissions.size());
    }

    @Test
    void theDeadlineStopsWhileCoreSuspendsTheItineraryForAReflex() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerFeatureRoamCoordinator coordinator =
            new VillagerFeatureRoamCoordinator(core.navigation, core.outcomes(), catalog(world, 0));
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final long deadline = VillagerFeatureRoamCoordinator.ROAM_TIMEOUT_TICKS;
        coordinator.tick(0L, VillagerResidentViews.capture(0L, baker), Set.of(), Set.of(), true);

        coordinator.tick(500L, VillagerResidentViews.capture(500L, baker), Set.of(), Set.of(baker.actorId()), false);
        assertEquals(0, coordinator.tick(
            deadline, VillagerResidentViews.capture(deadline, baker), Set.of(), Set.of(), false
        ).cancelled());

        final VillagerFeatureRoamCoordinator.RoamSummary late = coordinator.tick(
            deadline + 500L, VillagerResidentViews.capture(deadline + 500L, baker), Set.of(), Set.of(), false
        );
        assertEquals(1, late.cancelled());
        assertTrue(coordinator.activeActorIds().isEmpty());
    }

    @Test
    void preemptionCancelsTheActiveVisitAndReportsNoVisitKind() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerFeatureRoamCoordinator coordinator =
            new VillagerFeatureRoamCoordinator(core.navigation, core.outcomes(), catalog(world, 0));
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );

        assertTrue(!coordinator.preempt(baker.actorId(), 1L));
        coordinator.tick(1L, VillagerResidentViews.capture(1L, baker), Set.of(), Set.of(), true);
        assertEquals(VillagerVillageFeatureKind.MEETING_WELL, coordinator.activeVisitKind(baker.actorId()).orElseThrow());

        assertTrue(coordinator.preempt(baker.actorId(), 2L));

        assertEquals(1, core.navigation.cancelled.size());
        assertTrue(coordinator.activeVisitKind(baker.actorId()).isEmpty());
        assertTrue(coordinator.activeActorIds().isEmpty());
        assertEquals(0, coordinator.tick(3L, VillagerResidentViews.capture(3L, baker), Set.of(), Set.of(), true).submitted());
        assertEquals(1, coordinator.tick(
            2L + VillagerFeatureRoamCoordinator.SUCCESSOR_RETRY_COOLDOWN_TICKS,
            VillagerResidentViews.capture(12L, baker), Set.of(), Set.of(), true
        ).submitted());
    }

    /** A village whose first feature is a meeting well and the rest are storage, along x. */
    @Test
    void aStrollKeepsToTheVillagesLevelAndNeverGoesDownToTheLake() {
        // Minds, as director, 2026-11-15: a stroll took Stonewatch's guard Georgia thirteen blocks down into its lake.
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final java.util.Map<Integer, Integer> resolves = new java.util.HashMap<>();
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog((kind, observedWorld, x, y, z) -> {
            resolves.merge(x, 1, Integer::sum);
            return new Location(observedWorld, x + 0.5D, y, z + 0.5D);
        });
        // A bell at the village's level, and a barrel by the lake twelve below it.
        catalog.observe("village-a", world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, world.worldId(), 12, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION, world.worldId(), 14, 52, 6)), 0L);
        final java.util.Map<String, Integer> tops = new java.util.HashMap<>();
        final java.util.Set<String> lake = new java.util.HashSet<>();
        for (int x = 12; x <= 16; x++) {
            for (int z = 4; z <= 8; z++) {
                tops.put(x + "," + z, 51);
                lake.add(x + "," + z);
            }
        }
        final VillagerFeatureRoamCoordinator coordinator = new VillagerFeatureRoamCoordinator(core.navigation, core.outcomes(), catalog);
        coordinator.levelWay(new VillagerLevelWay(new VillagerQuarrySites.Ground() {
            @Override
            public java.util.Optional<Integer> surface(final org.bukkit.World w, final int x, final int z) {
                return java.util.Optional.of(tops.getOrDefault(x + "," + z, 63));
            }

            @Override
            public java.util.Optional<String> key(final org.bukkit.World w, final int x, final int y, final int z) {
                return java.util.Optional.of(y <= tops.getOrDefault(x + "," + z, 63)
                    ? lake.contains(x + "," + z) ? "minecraft:water" : "minecraft:grass_block" : "minecraft:air");
            }
        }));
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 10, "guard", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        resolves.clear();
        coordinator.tick(100L, VillagerResidentViews.capture(100L, guard), Set.of(), Set.of(), true);
        assertEquals(java.util.Map.of(12, 1, 14, 1), resolves,
            "one fresh validation per focus while the itinerary rejects the lake and chooses the bell");
        final NavigationRequestId stroll = core.navigation.requestsFor(guard.actorId()).getFirst();
        assertEquals(12.5D, core.navigation.requests.get(stroll).target().x(), 0.01D, "the bell only, never the barrel by the lake");
        assertTrue(core.navigation.requests.get(stroll).goalSequence().isEmpty(), "one stop: the lake is no stop");

        final VillagerResidentView below = new VillagerResidentView(guard.resident(), guard.snapshot(), guard.world(),
            new Location(world.world(), 11.5D, 64.0D - VillagerLevelWay.OFF_LEVEL_BLOCKS - 1, 0.5D), guard.phase(), false, guard.villageKey(),
            guard.villageCenter());
        coordinator.tick(200L, VillagerResidentViews.capture(200L, below), Set.of(), Set.of(), true);
        assertTrue(coordinator.activeActorIds().isEmpty(), "seven below the village: the stroll ends at once");
        assertEquals(List.of(stroll), core.navigation.cancelled);
        coordinator.tick(300L, VillagerResidentViews.capture(300L, below), Set.of(), Set.of(), true);
        assertEquals(1, core.navigation.requestsFor(guard.actorId()).size(), "and none starts while it stands off the level");
    }

    @Test
    void aResidentUnderAHighRoofStrollsAndAWayIntoAPitIsStillNoStop() {
        // Live 2026-11-29 on the test server: the ground was read as the sky's highest block, so from under any roof five above the
        // village's height every stop was refused; the baker Gillian was in her house 82% of her waking time.
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
            (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D));
        // A bell east of the house, and a chest north of it across a trench.
        catalog.observe("village-a", world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, world.worldId(), 20, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, world.worldId(), 10, 64, 20)), 0L);
        final VillagerFeatureRoamCoordinator coordinator = new VillagerFeatureRoamCoordinator(core.navigation, core.outcomes(), catalog);
        final List<String> said = new java.util.ArrayList<>();
        coordinator.logger(listening(said));
        coordinator.levelWay(new VillagerLevelWay(new VillagerQuarrySites.Ground() {
            /** A roof six above the floor over the house, x 8 to 13 and z -2 to 2; its east wall stands in column 14. */
            private boolean roofed(final int x, final int z) {
                return x >= 8 && x <= 14 && z >= -2 && z <= 2;
            }

            /** A trench twenty-four deep across every way north. */
            private int top(final int x, final int z) {
                return z >= 8 && z <= 12 ? 39 : 63;
            }

            @Override
            public java.util.Optional<Integer> surface(final org.bukkit.World w, final int x, final int z) {
                return java.util.Optional.of(this.roofed(x, z) ? 70 : this.top(x, z));
            }

            @Override
            public java.util.Optional<String> key(final org.bukkit.World w, final int x, final int y, final int z) {
                if (this.roofed(x, z) && (y == 70 || x == 14 && y > 63 && y < 70)) {
                    return java.util.Optional.of("minecraft:oak_planks");
                }
                return java.util.Optional.of(y <= this.top(x, z) ? "minecraft:grass_block" : "minecraft:air");
            }
        }));
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 10, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);

        assertEquals(1, coordinator.tick(100L, VillagerResidentViews.capture(100L, baker), Set.of(), Set.of(), true).submitted(),
            "under a roof seven above the village's height, through its wall: the ground it walks on is at the level");
        final NavigationRequestId stroll = core.navigation.requestsFor(baker.actorId()).getFirst();
        assertEquals(20.5D, core.navigation.requests.get(stroll).target().x(), 0.01D, "the bell");
        assertTrue(core.navigation.requests.get(stroll).goalSequence().isEmpty(), "one stop: the chest across the trench is none");
        assertEquals(1L, said.stream().filter(line -> line.contains("'s stroll passes over STORAGE 10,64,20: the way crosses a drop")).count(),
            String.valueOf(said));

        coordinator.preempt(baker.actorId(), 200L);
        final long again = 200L + VillagerFeatureRoamCoordinator.SUCCESSOR_RETRY_COOLDOWN_TICKS;
        coordinator.tick(again, VillagerResidentViews.capture(again, baker), Set.of(), Set.of(), true);
        assertEquals(2, core.navigation.requestsFor(baker.actorId()).size());
        assertEquals(1L, said.stream().filter(line -> line.contains("'s stroll passes over")).count(), "the same refusal is said once: " + said);
    }

    @Test
    void noStrollGoesToTheStopTheResidentStandsOn() {
        // Live 2026-11-29 on the test server: "Gillian strolls by [HOMESTEAD 811,71,561]" 72 times, 5.9 seconds apart, while she stood
        // on that very stop; 197 of the window's 389 strolls went nowhere so.
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerFeatureRoamCoordinator alone = new VillagerFeatureRoamCoordinator(core.navigation, core.outcomes(), catalog(world, 4));
        final List<String> said = new java.util.ArrayList<>();
        alone.logger(listening(said));
        for (long tick = 1L; tick <= 1L + 3L * VillagerFeatureRoamCoordinator.RETRY_COOLDOWN_TICKS; tick += VillagerFeatureRoamCoordinator.RETRY_COOLDOWN_TICKS) {
            assertEquals(0, alone.tick(tick, VillagerResidentViews.capture(tick, baker), Set.of(), Set.of(), true).submitted());
        }
        assertTrue(core.navigation.submissions.isEmpty(), "its village's only stop is where it stands: no walk is asked");
        assertEquals(List.of("Resident4 takes no stroll: the only stop free for it is the one it stands on."), said, "and that is said once");

        final VillagerFeatureRoamCoordinator two = new VillagerFeatureRoamCoordinator(core.navigation, core.outcomes(), catalog(world, 4, 10));
        two.logger(listening(said));
        assertEquals(1, two.tick(1L, VillagerResidentViews.capture(1L, baker), Set.of(), Set.of(), true).submitted());
        final NavigationRequest visit = core.navigation.submissions.getFirst();
        assertTrue(visit.goalSequence().isEmpty(), "the stop it stands on is no stop of the stroll, first or last");
        assertEquals(10.5D, visit.target().x(), 0.01D);
        assertEquals(1L, said.stream().filter(line -> line.contains(" strolls by ")).count(), String.valueOf(said));
    }

    @Test
    void anIdleResidentOffItsVillagesLevelIsWalkedBackToItsHomeDoorAndADrivenOneIsLeftAlone() {
        // Live 2026-11-29 on the test server: after an errand the forester Lila stood sixteen below her village for four minutes,
        // "driven by no owner"; no stroll or outing starts off the level. "Stroll and leisure".
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerFeatureRoamCoordinator coordinator = new VillagerFeatureRoamCoordinator(core.navigation, core.outcomes(), catalog(world, 0));
        final List<String> said = new java.util.ArrayList<>();
        coordinator.logger(listening(said));
        coordinator.cutOff(new VillagerCutOff(listening(said)));
        coordinator.levelWay(new VillagerLevelWay(flat()));
        coordinator.homeDoors(view -> java.util.Optional.of(new Location(world.world(), 6.5D, 64.0D, 2.5D)));
        final VillagerResidentView forester = VillagerResidentViews.view(
            world, 6, "forester", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView below = new VillagerResidentView(forester.resident(), forester.snapshot(), forester.world(),
            new Location(world.world(), 30.5D, 48.0D, 0.5D), forester.phase(), false, forester.villageKey(), forester.villageCenter());
        final long idle = VillagerLevelWalkBack.IDLE_TICKS;

        coordinator.tick(0L, VillagerResidentViews.capture(0L, below), Set.of(), Set.of(), true);
        coordinator.tick(idle - 10L, VillagerResidentViews.capture(idle - 10L, below), Set.of(), Set.of(), true);
        assertTrue(core.navigation.submissions.isEmpty(), "it has not stood idle there long enough");
        coordinator.tick(idle, VillagerResidentViews.capture(idle, below), Set.of(below.actorId()), Set.of(), true);
        coordinator.tick(idle + 10L, VillagerResidentViews.capture(idle + 10L, below), Set.of(), Set.of(), true);
        assertTrue(core.navigation.submissions.isEmpty(), "another owner drove it: it is left alone, and its idle while starts anew");
        coordinator.tick(2L * idle + 10L, VillagerResidentViews.capture(2L * idle + 10L, below), Set.of(), Set.of(), false);
        assertTrue(core.navigation.submissions.isEmpty(), "and no walk is asked in a pass that admits none");
        // Named by an owner the pass's busy set leaves out, as a miner between two quarry steps is: left alone too.
        coordinator.drivenByOwners(Set.of(below.actorId()));
        coordinator.tick(2L * idle + 20L, VillagerResidentViews.capture(2L * idle + 20L, below), Set.of(), Set.of(), true);
        coordinator.drivenByOwners(Set.of());
        coordinator.tick(2L * idle + 30L, VillagerResidentViews.capture(2L * idle + 30L, below), Set.of(), Set.of(), true);
        coordinator.tick(3L * idle + 20L, VillagerResidentViews.capture(3L * idle + 20L, below), Set.of(), Set.of(), true);
        assertTrue(core.navigation.submissions.isEmpty(), "an owner named it as driven: its idle while starts anew again");

        final long asked = 3L * idle + 30L;
        coordinator.tick(asked, VillagerResidentViews.capture(asked, below), Set.of(), Set.of(), true);
        assertEquals(1, core.navigation.submissions.size());
        final NavigationRequest back = core.navigation.submissions.getFirst();
        assertEquals(6.5D, back.target().x(), 0.01D, "to the cell outside its own home door");
        assertEquals(2.5D, back.target().z(), 0.01D);
        assertTrue(back.goalSequence().isEmpty(), "one durable goal");
        assertEquals(Set.of(below.actorId()), coordinator.activeActorIds(), "reported as the stroll owner's while it walks");
        assertEquals(1L, said.stream().filter(line -> line.contains("walks back to its home door at 6,64,2")).count(), String.valueOf(said));

        // A walk back that finds no way is not asked again at once, and the cut-off rule backs the next one off.
        core.navigation.failForWorldData(core.navigation.requestsFor(below.actorId()).getFirst());
        coordinator.tick(asked + 10L, VillagerResidentViews.capture(asked + 10L, below), Set.of(), Set.of(), true);
        assertTrue(coordinator.activeActorIds().isEmpty());
        coordinator.tick(asked + idle, VillagerResidentViews.capture(asked + idle, below), Set.of(), Set.of(), true);
        assertEquals(1, core.navigation.submissions.size(), "not before it has stood idle a while again");
        final long second = asked + 10L + idle;
        coordinator.tick(second, VillagerResidentViews.capture(second, below), Set.of(), Set.of(), true);
        assertEquals(2, core.navigation.submissions.size());
        core.navigation.failForWorldData(core.navigation.requestsFor(below.actorId()).getLast());
        coordinator.tick(second + 10L, VillagerResidentViews.capture(second + 10L, below), Set.of(), Set.of(), true);
        assertEquals(1L, said.stream().filter(line -> line.contains("is cut off at 30,48,0 from its free time at 6,64,2")).count(), String.valueOf(said));
        coordinator.tick(second + 10L + idle, VillagerResidentViews.capture(second + 10L + idle, below), Set.of(), Set.of(), true);
        assertEquals(2, core.navigation.submissions.size(), "cut off: the walk back waits out the cut-off's minute");
        final long third = second + 10L + VillagerCutOff.FIRST_WAIT_TICKS;
        coordinator.tick(third, VillagerResidentViews.capture(third, below), Set.of(), Set.of(), true);
        assertEquals(3, core.navigation.submissions.size());

        // Arrived on the level, it is free for a stroll again, and another owner's claim cancels a walk back in Core.
        core.navigation.arrive(core.navigation.requestsFor(below.actorId()).getLast());
        coordinator.tick(third + 10L, VillagerResidentViews.capture(third + 10L, forester), Set.of(), Set.of(), true);
        assertEquals(4, core.navigation.submissions.size(), "back at its door, it strolls");
        assertEquals(0.5D, core.navigation.submissions.getLast().target().x(), 0.01D);
    }

    @Test
    void aWalkBackGoesToTheMeetingPlaceWithNoHomeDoorOnTheLevelAndNowhereIsSaidOnce() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerFeatureRoamCoordinator coordinator = new VillagerFeatureRoamCoordinator(core.navigation, core.outcomes(), catalog(world, 0));
        final List<String> said = new java.util.ArrayList<>();
        coordinator.logger(listening(said));
        coordinator.levelWay(new VillagerLevelWay(flat()));
        // Its own home lies five below the village's height, as Oren's does on the test server (and Faye's more): within the six at
        // which a stroll ends, yet no way starts from more than four off, and no walk to its own door brings it to the level.
        coordinator.homeDoors(view -> java.util.Optional.of(new Location(world.world(), 26.5D, 59.0D, 2.5D)));
        final VillagerResidentView mason = VillagerResidentViews.view(
            world, 6, "stone_mason", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView below = new VillagerResidentView(mason.resident(), mason.snapshot(), mason.world(),
            new Location(world.world(), 26.5D, 59.0D, 3.5D), mason.phase(), false, mason.villageKey(), mason.villageCenter());
        final long idle = VillagerLevelWalkBack.IDLE_TICKS;
        coordinator.tick(0L, VillagerResidentViews.capture(0L, below), Set.of(), Set.of(), true);
        assertTrue(core.navigation.submissions.isEmpty(), "no stroll starts from five below");
        assertTrue(said.isEmpty(), "and no stop is said to be passed over for where the resident itself stands: " + said);
        coordinator.tick(idle, VillagerResidentViews.capture(idle, below), Set.of(), Set.of(), true);
        assertEquals(0.5D, core.navigation.submissions.getFirst().target().x(), 0.01D, "the bell, at the village's level");
        assertTrue(said.stream().anyMatch(line -> line.contains("walks back to the village's meeting place at 0,64,0")), String.valueOf(said));
        assertTrue(coordinator.preempt(below.actorId(), idle + 1L), "another owner's claim ends the walk back");
        assertEquals(1, core.navigation.cancelled.size());
        assertTrue(coordinator.activeActorIds().isEmpty());

        final VillagerFeatureRoamCoordinator bare = new VillagerFeatureRoamCoordinator(core.navigation, core.outcomes(), catalog(world));
        bare.logger(listening(said));
        bare.levelWay(new VillagerLevelWay(flat()));
        // A door at the level's edge that it already stands beside, a little lower, is no goal either: it is there.
        bare.homeDoors(view -> java.util.Optional.of(new Location(world.world(), 26.5D, 60.0D, 2.5D)));
        said.clear();
        for (long tick = 0L; tick <= 3L * idle; tick += idle) {
            bare.tick(tick, VillagerResidentViews.capture(tick, below), Set.of(), Set.of(), true);
        }
        assertEquals(1, core.navigation.submissions.size(), "no home door and no meeting place on the level: it stays");
        assertEquals(1L, said.stream().filter(line -> line.contains("is not walked back")).count(), "said once: " + said);
    }

    /** Level ground everywhere: grass up to y 63, feet at 64. */
    private static VillagerQuarrySites.Ground flat() {
        return new VillagerQuarrySites.Ground() {
            @Override
            public java.util.Optional<Integer> surface(final org.bukkit.World w, final int x, final int z) {
                return java.util.Optional.of(63);
            }

            @Override
            public java.util.Optional<String> key(final org.bukkit.World w, final int x, final int y, final int z) {
                return java.util.Optional.of(y <= 63 ? "minecraft:grass_block" : "minecraft:air");
            }
        };
    }

    /** @return a logger that keeps each line it is given */
    private static java.util.logging.Logger listening(final List<String> said) {
        final java.util.logging.Logger logger = java.util.logging.Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                said.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        return logger;
    }

    private static VillagerVillageFeatureCatalog catalog(final VillagerWorldFixture world, final int... xs) {
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
            (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D)
        );
        final java.util.ArrayList<VillagerFeatureSighting> sightings = new java.util.ArrayList<>();
        for (int index = 0; index < xs.length; index++) {
            sightings.add(new VillagerFeatureSighting(
                index == 0 ? VillagerVillageFeatureKind.MEETING_WELL : VillagerVillageFeatureKind.STORAGE,
                world.worldId(), xs[index], 64, 0
            ));
        }
        catalog.observe("village-a", world.world(), sightings, 0L);
        return catalog;
    }
}
