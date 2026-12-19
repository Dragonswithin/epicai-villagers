package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerRallyPoints}: an alarmed village with a gather building points
 * every resident, guards included, at the building's stances in turn while it has room; a village
 * without one or not alarmed gets none; points are sent once, again after the resend span, and
 * cleared when the alarm is down; a building with room for fewer than the village takes
 * civilians first and those whose homes are nearest; and outside an alarm, or beyond the building's
 * room, each resident is pointed at the stand point beside its own bed, a refused home point
 * waiting the resend span rather than the next pass; a resident hiding at home stays there while a
 * threat stands near its way to the building, and one whose home a threat has got into runs for
 * the building, alarm or not.
 */
final class VillagerRallyPointsTest {
    @Test
    void pointsEveryResidentAtAStanceWhileAlarmedAndClearsThemAfter() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.SLEEPING, false
        );
        final VillagerResidentView farmer = VillagerResidentViews.view(
            world, 6, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.SLEEPING, false
        );
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 8, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        for (VillagerResidentView view : List.of(baker, farmer, guard)) {
            core.actors.register(view.snapshot());
        }
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, baker, farmer, guard);
        final VillagerGatherBuildings buildings = new VillagerGatherBuildings(core.survey, Logger.getLogger("test"));
        final VillagerRallyPoints rally = new VillagerRallyPoints(core.actors, buildings, (kind, standWorld, x, y, z) -> null, Logger.getLogger("test"));

        assertEquals(0, rally.tick(1L, capture, Set.of("village-a"), village -> List.of()));
        assertTrue(rally.stance(baker.actorId()).isEmpty());

        final SurveyedBuilding hall = VillagerGatherBuildingsTest.building(0, 1, 12, 2.0D, true, true);
        buildings.tick(2L, capture);
        core.survey.complete(core.survey.last(), List.of(hall), 0);
        buildings.tick(3L, capture);

        assertEquals(0, rally.tick(4L, capture, Set.of(), village -> List.of()));
        assertEquals(3, rally.tick(5L, capture, Set.of("village-a"), village -> List.of()));
        assertEquals(3, core.actors.rallyPoints.size());
        final List<WorldPosition> stances = hall.stances();
        assertTrue(stances.contains(core.actors.rallyPoints.get(baker.actorId())));
        assertTrue(stances.contains(core.actors.rallyPoints.get(guard.actorId())));
        assertEquals(2, Set.copyOf(core.actors.rallyPoints.values()).size());
        assertEquals(core.actors.rallyPoints.get(farmer.actorId()), rally.stance(farmer.actorId()).orElseThrow());

        assertEquals(0, rally.tick(6L, capture, Set.of("village-a"), village -> List.of()));
        assertEquals(3, rally.tick(5L + VillagerRallyPoints.RESEND_TICKS, capture, Set.of("village-a"), village -> List.of()));

        assertEquals(3, rally.tick(5L + VillagerRallyPoints.RESEND_TICKS + 1L, capture, Set.of(), village -> List.of()));
        assertTrue(core.actors.rallyPoints.isEmpty());
        assertFalse(rally.stance(baker.actorId()).isPresent());
    }

    @Test
    void aBuildingWithLessRoomTakesCiviliansFirstThenTheNearestHomes() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.SLEEPING, false
        );
        final VillagerResidentView farmer = VillagerResidentViews.view(
            world, 6, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.SLEEPING, false
        );
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 3, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final VillagerResidentView weaver = VillagerResidentViews.view(
            world, 30, "weaver", VillagerScheduleKind.STANDARD, VillagerDailyPhase.SLEEPING, false
        );
        for (VillagerResidentView view : List.of(baker, farmer, guard, weaver)) {
            core.actors.register(view.snapshot());
        }
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, baker, farmer, guard, weaver);
        final VillagerGatherBuildings buildings = new VillagerGatherBuildings(core.survey, Logger.getLogger("test"));
        final VillagerRallyPoints rally = new VillagerRallyPoints(core.actors, buildings, (kind, standWorld, x, y, z) -> null, Logger.getLogger("test"));
        buildings.tick(1L, capture);
        core.survey.complete(core.survey.last(), List.of(VillagerGatherBuildingsTest.building(0, 1, 2, 2.0D, true, true)), 0);
        buildings.tick(2L, capture);

        assertEquals(2, rally.tick(3L, capture, Set.of("village-a"), village -> List.of()));
        assertEquals(Set.of(baker.actorId(), farmer.actorId()), core.actors.rallyPoints.keySet());
        assertTrue(rally.stance(guard.actorId()).isEmpty());
        assertTrue(rally.stance(weaver.actorId()).isEmpty());
    }

    @Test
    void outsideAnAlarmAndBeyondTheBuildingsRoomResidentsArePointedHome() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentView weaver = VillagerResidentViews.view(
            world, 30, "weaver", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentView stranger = VillagerResidentViews.view(
            world, 50, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        core.actors.register(baker.snapshot());
        core.actors.register(weaver.snapshot());
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, baker, weaver, stranger);
        final VillagerGatherBuildings buildings = new VillagerGatherBuildings(core.survey, Logger.getLogger("test"));
        final int[] resolved = {0};
        final VillagerRallyPoints rally = new VillagerRallyPoints(core.actors, buildings, (kind, standWorld, x, y, z) -> {
            resolved[0]++;
            return world.location(x + 0.5D, y, z + 1.5D);
        }, Logger.getLogger("test"));

        assertEquals(2, rally.tick(1L, capture, Set.of(), village -> List.of()));
        assertEquals(4.5D, core.actors.rallyPoints.get(baker.actorId()).x(), 1.0E-9D);
        assertEquals(30.5D, core.actors.rallyPoints.get(weaver.actorId()).x(), 1.0E-9D);
        assertTrue(rally.stance(baker.actorId()).isEmpty());
        assertEquals(0, rally.tick(2L, capture, Set.of(), village -> List.of()));
        assertEquals(3, resolved[0]);

        buildings.tick(3L, capture);
        core.survey.complete(core.survey.last(), List.of(VillagerGatherBuildingsTest.building(0, 1, 1, 2.0D, true, true)), 0);
        buildings.tick(4L, capture);
        assertEquals(1, rally.tick(5L, capture, Set.of("village-a"), village -> List.of()));
        assertEquals(rally.stance(baker.actorId()).orElseThrow(), core.actors.rallyPoints.get(baker.actorId()));
        assertEquals(30.5D, core.actors.rallyPoints.get(weaver.actorId()).x(), 1.0E-9D);

        assertEquals(1, rally.tick(6L, capture, Set.of(), village -> List.of()));
        assertEquals(4.5D, core.actors.rallyPoints.get(baker.actorId()).x(), 1.0E-9D);
        assertEquals(3, resolved[0]);
    }

    @Test
    void aResidentHidingAtHomeStaysWhileItsWayIsBlockedAndRunsWhenAThreatGetsIn() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 20, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        core.actors.register(baker.snapshot());
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, baker);
        final VillagerGatherBuildings buildings = new VillagerGatherBuildings(core.survey, Logger.getLogger("test"));
        buildings.tick(1L, capture);
        core.survey.complete(core.survey.last(), List.of(VillagerGatherBuildingsTest.building(0, 1, 12, 2.0D, true, true)), 0);
        buildings.tick(2L, capture);
        final VillagerRallyPoints rally = new VillagerRallyPoints(
            core.actors, buildings, (kind, standWorld, x, y, z) -> world.location(x + 0.5D, y, z + 1.5D), Logger.getLogger("test")
        );
        final VillagerDefenceAllocator.Threat onTheWay = new VillagerDefenceAllocator.Threat(UUID.randomUUID(), 10.0D, 64.0D, 0.5D, 1);
        final VillagerDefenceAllocator.Threat inside = new VillagerDefenceAllocator.Threat(UUID.randomUUID(), 20.5D, 64.0D, 1.0D, 1);

        rally.tick(3L, capture, Set.of("village-a"), village -> List.of(onTheWay));
        assertTrue(rally.stance(baker.actorId()).isEmpty());
        assertEquals(20.5D, core.actors.rallyPoints.get(baker.actorId()).x(), 1.0E-9D);

        rally.tick(4L, capture, Set.of("village-a"), village -> List.of());
        assertTrue(rally.stance(baker.actorId()).isPresent());

        rally.tick(5L, capture, Set.of(), village -> List.of(inside));
        assertTrue(rally.stance(baker.actorId()).isPresent());
        assertEquals(rally.stance(baker.actorId()).orElseThrow(), core.actors.rallyPoints.get(baker.actorId()));
        rally.tick(6L, capture, Set.of(), village -> List.of());
        assertTrue(rally.stance(baker.actorId()).isEmpty());
    }
}
