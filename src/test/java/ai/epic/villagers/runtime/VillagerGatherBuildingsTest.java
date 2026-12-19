package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.world.BuildingSurveyId;
import ai.epic.core.api.world.RoofStance;
import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.core.api.world.SurveyedDoorway;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.List;
import java.util.Optional;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerGatherBuildings}: the choice keeps buildings with a hand-openable
 * door and a roof; among those with room for every resident it prefers one with a buildable ladder
 * column, then the fewest doors, then the most room, then the nearest, and where none has room for
 * all it takes the roomiest; one near the center beats every one far out; an earlier choice the new survey did not see is kept only while sections are
 * unread; and a village is surveyed once, polled until done, re-surveyed after the period and
 * retried after a failure or refusal.
 */
final class VillagerGatherBuildingsTest {
    @Test
    void choosesTheFewestDoorsThenTheMostRoomThenTheNearestOrElseTheRoomiest() {
        final SurveyedBuilding twoDoors = building(0, 2, 40, 5.0D, true, true);
        final SurveyedBuilding small = building(20, 1, 6, 1.0D, true, true);
        final SurveyedBuilding roomy = building(40, 1, 30, 9.0D, true, true);
        final SurveyedBuilding roomyNear = building(60, 1, 30, 3.0D, true, true);
        final SurveyedBuilding noRoof = building(80, 1, 50, 1.0D, true, false);
        final SurveyedBuilding latched = building(100, 1, 50, 1.0D, false, true);

        assertEquals(Optional.of(roomyNear), VillagerGatherBuildings.choose(
            List.of(twoDoors, small, roomy, roomyNear, noRoof, latched), 8, 0, Optional.empty()
        ));
        assertEquals(Optional.of(twoDoors), VillagerGatherBuildings.choose(
            List.of(twoDoors, small, noRoof), 8, 0, Optional.empty()
        ));
        assertEquals(Optional.of(small), VillagerGatherBuildings.choose(List.of(small, noRoof, latched), 8, 0, Optional.empty()));
        assertEquals(Optional.of(twoDoors), VillagerGatherBuildings.choose(
            List.of(small, roomy, twoDoors, noRoof), 45, 0, Optional.empty()
        ));
        assertEquals(Optional.empty(), VillagerGatherBuildings.choose(List.of(noRoof, latched), 8, 0, Optional.empty()));

        final SurveyedBuilding climbable = VillagerLadderPrepTest.building(VillagerLadderPrepTest.column(List.of(false, false), false));
        assertEquals(Optional.of(climbable), VillagerGatherBuildings.choose(List.of(roomy, climbable), 8, 0, Optional.empty()));
        assertEquals(Optional.of(roomy), VillagerGatherBuildings.choose(List.of(roomy, climbable), 20, 0, Optional.empty()));

        final SurveyedBuilding farHall = building(120, 1, 50, 72.0D, true, true);
        assertEquals(Optional.of(twoDoors), VillagerGatherBuildings.choose(List.of(farHall, twoDoors), 8, 0, Optional.empty()),
            "a building near the center wins over a better one far out");
        assertEquals(Optional.of(small), VillagerGatherBuildings.choose(List.of(farHall, small), 8, 0, Optional.empty()),
            "even one without room for everyone");

        assertEquals(Optional.of(roomy), VillagerGatherBuildings.choose(List.of(small), 4, 3, Optional.of(roomy)));
        assertEquals(Optional.of(small), VillagerGatherBuildings.choose(List.of(small), 4, 0, Optional.of(roomy)));
    }

    @Test
    void aSurveyWithUnreadSectionsKeepsEarlierHousesItDidNotSee() {
        final SurveyedBuilding hall = building(0, 1, 12, 2.0D, true, true);
        final SurveyedBuilding house = building(20, 1, 4, 9.0D, true, true);
        final ai.epic.core.api.world.BuildingSurveyId id = new ai.epic.core.api.world.BuildingSurveyId(java.util.UUID.randomUUID());
        final List<SurveyedBuilding> partial = VillagerGatherBuildings.merged(List.of(hall, house),
            new ai.epic.core.api.world.BuildingSurvey(id, ai.epic.core.api.world.BuildingSurveyState.COMPLETE, "complete",
                List.of(hall), 3, java.time.Instant.EPOCH));
        assertEquals(List.of(hall, house), partial, "the house may lie in an unread section");
        final List<SurveyedBuilding> whole = VillagerGatherBuildings.merged(List.of(hall, house),
            new ai.epic.core.api.world.BuildingSurvey(id, ai.epic.core.api.world.BuildingSurveyState.COMPLETE, "complete",
                List.of(hall), 0, java.time.Instant.EPOCH));
        assertEquals(List.of(hall), whole, "a survey that read everything is believed");
    }

    @Test
    void surveysAVillageThenPollsItAndSurveysAgainAfterThePeriodOrAFailure() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, baker);
        final VillagerGatherBuildings buildings = new VillagerGatherBuildings(core.survey, Logger.getLogger("test"));

        core.survey.refuseNext = true;
        buildings.tick(1L, capture);
        assertTrue(core.survey.requests.isEmpty());
        buildings.tick(2L, capture);
        assertTrue(core.survey.requests.isEmpty());
        buildings.tick(1L + VillagerGatherBuildings.RETRY_TICKS, capture);
        assertEquals(1, core.survey.requests.size());
        assertEquals(baker.actorId(), core.survey.requests.getFirst().sizedFor());
        assertEquals(8.0D, core.survey.requests.getFirst().center().x());
        assertEquals(VillagerGatherBuildings.SURVEY_RADIUS_BLOCKS, core.survey.requests.getFirst().radius());

        final long started = 1L + VillagerGatherBuildings.RETRY_TICKS;
        final BuildingSurveyId first = core.survey.last();
        buildings.tick(started + 1L, capture);
        assertFalse(buildings.has("village-a"));
        final SurveyedBuilding hall = building(0, 1, 12, 2.0D, true, true);
        core.survey.complete(first, List.of(hall), 0);
        buildings.tick(started + 2L, capture);
        assertEquals(Optional.of(hall), buildings.building("village-a"));
        assertEquals(1, core.survey.requests.size());

        buildings.tick(started + 2L + VillagerGatherBuildings.SURVEY_PERIOD_TICKS, capture);
        assertEquals(2, core.survey.requests.size());
        core.survey.fail(core.survey.last());
        final long failed = started + 3L + VillagerGatherBuildings.SURVEY_PERIOD_TICKS;
        buildings.tick(failed, capture);
        assertEquals(Optional.of(hall), buildings.building("village-a"));
        buildings.tick(failed + VillagerGatherBuildings.RETRY_TICKS, capture);
        assertEquals(3, core.survey.requests.size());
    }

    /** A building at {@code x} with the given doors, room, distance, door kind and roof. */
    static SurveyedBuilding building(
        final int x,
        final int doors,
        final int interior,
        final double centerDistance,
        final boolean handOpenable,
        final boolean roof
    ) {
        final List<SurveyedDoorway> doorways = java.util.stream.IntStream.range(0, doors)
            .mapToObj(door -> new SurveyedDoorway(
                position(x + door, 64, 0), position(x + door + 0.5D, 64, 1.5D), position(x + door + 0.5D, 64, -0.5D),
                "minecraft:oak_door", handOpenable, List.of(position(x + door + 0.5D, 64, 1.5D))
            ))
            .toList();
        return new SurveyedBuilding(
            doorways, interior,
            List.of(position(x + 1.5D, 64, 2.5D), position(x + 2.5D, 64, 3.5D)),
            roof ? List.of(new RoofStance(position(x + 1.5D, 69, 2.5D), false)) : List.of(),
            position(x, 63, 0), position(x + 5, 69, 5), centerDistance, List.of()
        );
    }

    private static WorldPosition position(final double x, final double y, final double z) {
        return VillagerCoreApiFixture.position(x, y, z);
    }

    @Test
    void aPointNearTheMeetingWellIsAGatheringPlace() {
        final ai.epic.villagers.VillagerWorldFixture world = new ai.epic.villagers.VillagerWorldFixture();
        final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
            (kind, observed, x, y, z) -> new org.bukkit.Location(observed, x + 0.5D, y, z + 0.5D));
        catalog.observe("village-a", world.world(), java.util.List.of(new VillagerFeatureSighting(
            ai.epic.villagers.api.VillagerVillageFeatureKind.MEETING_WELL, world.worldId(), 0, 64, 0)), 0L);
        final VillagerGatherBuildings buildings = new VillagerGatherBuildings(new ai.epic.villagers.VillagerCoreApiFixture().survey,
            java.util.logging.Logger.getLogger("test"));
        org.junit.jupiter.api.Assertions.assertTrue(buildings.atGatheringPlace(catalog, "village-a", world.location(5.0D, 64.0D, 0.5D)));
        org.junit.jupiter.api.Assertions.assertFalse(buildings.atGatheringPlace(catalog, "village-a", world.location(20.0D, 64.0D, 0.5D)),
            "beyond the well's eight blocks, with no gather building chosen");
    }
}
