package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.capability.DefencePost;
import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerGuardPosts}: in an alarmed village with a gather building every
 * on-duty guard is posted inside its doorway with the door held and walked to its post cell once,
 * from the pass after it is posted;
 * a civilian, a guard still in bed and a village without the alarm get none; the posts and
 * the walks end with the alarm; and with a ready ladder the first guards, leaving one for the
 * door, are posted on the roof with the archers' crossbow band, given back when the post ends;
 * and guards called up later fill the open roof role and the door without moving a posted guard;
 * on Hard every guard goes to the roof, and the roof post covers the door from the edge above it.
 */
final class VillagerGuardPostsTest {
    @Test
    void postsOnDutyGuardsAtTheDoorWhileAlarmedAndReleasesThemAfter() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 10, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final VillagerResidentView inBed = VillagerResidentViews.view(
            world, 12, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, guard, inBed, baker);
        final VillagerGatherBuildings buildings = new VillagerGatherBuildings(core.survey, Logger.getLogger("test"));
        final SurveyedBuilding hall = VillagerGatherBuildingsTest.building(0, 1, 12, 2.0D, true, true);
        buildings.tick(1L, capture);
        core.survey.complete(core.survey.last(), List.of(hall), 0);
        buildings.tick(2L, capture);
        final VillagerGuardPosts doors = new VillagerGuardPosts(
            core.navigation, core.actors, core.outcomes(), buildings, village -> Optional.empty(), Logger.getLogger("test")
        );
        final Set<ActorId> bedHeld = Set.of(inBed.actorId());

        assertTrue(doors.tick(3L, capture, Set.of(), Map.of(), bedHeld).isEmpty());
        assertEquals(Set.of(guard.actorId()), doors.tick(4L, capture, Set.of("village-a"), Map.of(), bedHeld));
        assertTrue(core.navigation.submissions.isEmpty());
        doors.tick(4L, capture, Set.of("village-a"), Map.of(), bedHeld);
        final DefencePost post = doors.post(guard.actorId()).orElseThrow();
        assertEquals(hall.doorways().getFirst().postStances(), post.stances());
        assertEquals(List.of(hall.doorways().getFirst().door()), post.heldDoors());
        assertTrue(doors.post(inBed.actorId()).isEmpty());
        assertTrue(doors.post(baker.actorId()).isEmpty());
        assertEquals(1, core.navigation.submissions.size());
        assertEquals(post.stances().getFirst().x(), core.navigation.submissions.getFirst().target().x());

        assertTrue(doors.tick(5L, capture, Set.of("village-a"), Map.of(), Set.of()).contains(inBed.actorId()));
        doors.tick(5L, capture, Set.of("village-a"), Map.of(), Set.of());
        assertEquals(2, core.navigation.submissions.size());

        doors.tick(6L, capture, Set.of(), Map.of(), Set.of());
        assertTrue(doors.activeActorIds().isEmpty());
        assertEquals(2, core.navigation.cancelled.size());
    }

    @Test
    void withAReadyLadderTheFirstGuardsGoToTheRoofWithTheCrossbowBandAndOneStaysAtTheDoor() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final List<VillagerResidentView> guards = java.util.stream.IntStream.of(10, 12, 14)
            .mapToObj(bed -> VillagerResidentViews.view(
                world, bed, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.ACTIVE, true
            ))
            .toList();
        guards.forEach(view -> core.actors.register(view.snapshot()));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, guards.toArray(VillagerResidentView[]::new));
        final VillagerGatherBuildings buildings = new VillagerGatherBuildings(core.survey, Logger.getLogger("test"));
        final ai.epic.core.api.world.LadderColumn ladder = VillagerLadderPrepTest.column(List.of(true, true), false);
        buildings.tick(1L, capture);
        core.survey.complete(core.survey.last(), List.of(VillagerLadderPrepTest.building(ladder)), 0);
        buildings.tick(2L, capture);
        final VillagerGuardPosts posts = new VillagerGuardPosts(
            core.navigation, core.actors, core.outcomes(), buildings, village -> Optional.of(ladder), Logger.getLogger("test")
        );

        assertEquals(3, posts.tick(3L, capture, Set.of("village-a"), Map.of(), Set.of()).size());
        final List<DefencePost> assigned = guards.stream()
            .map(view -> posts.post(view.actorId()).orElseThrow())
            .toList();
        assertEquals(2, assigned.stream().filter(post -> post.heldDoors().isEmpty()).count());
        assertEquals(1, assigned.stream().filter(post -> !post.heldDoors().isEmpty()).count());
        final DefencePost roof = assigned.stream().filter(post -> post.heldDoors().isEmpty()).findFirst().orElseThrow();
        assertEquals(ladder.topOut(), roof.stances().getFirst());
        posts.tick(4L, capture, Set.of("village-a"), Map.of(), Set.of());
        assertEquals(3, core.navigation.submissions.stream()
            .map(walk -> walk.target().x() + "," + walk.target().y() + "," + walk.target().z()).distinct().count(),
            "each guard walks to its own cell, the two archers too");
        assertEquals(2, core.actors.weaponChoices.values().stream()
            .filter(choice -> choice.rangedMinimumBlocks() == VillagerGuardPosts.ARCHER_BAND_MINIMUM_BLOCKS)
            .count());

        posts.tick(5L, capture, Set.of(), Map.of(), Set.of());
        assertTrue(core.actors.weaponChoices.values().stream()
            .noneMatch(choice -> choice.rangedMinimumBlocks() == VillagerGuardPosts.ARCHER_BAND_MINIMUM_BLOCKS));
    }

    @Test
    void onHardEveryGuardGoesToTheRoofAndNoneHoldsTheDoor() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        world.difficulty = org.bukkit.Difficulty.HARD;
        final List<VillagerResidentView> guards = java.util.stream.IntStream.of(10, 12, 14)
            .mapToObj(bed -> VillagerResidentViews.view(
                world, bed, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.ACTIVE, true
            ))
            .toList();
        guards.forEach(view -> core.actors.register(view.snapshot()));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, guards.toArray(VillagerResidentView[]::new));
        final VillagerGatherBuildings buildings = new VillagerGatherBuildings(core.survey, Logger.getLogger("test"));
        final ai.epic.core.api.world.LadderColumn ladder = VillagerLadderPrepTest.column(List.of(true, true), false);
        buildings.tick(1L, capture);
        core.survey.complete(core.survey.last(), List.of(VillagerLadderPrepTest.building(ladder)), 0);
        buildings.tick(2L, capture);
        final VillagerGuardPosts posts = new VillagerGuardPosts(
            core.navigation, core.actors, core.outcomes(), buildings, village -> Optional.of(ladder), Logger.getLogger("test")
        );

        assertEquals(3, posts.tick(3L, capture, Set.of("village-a"), Map.of(), Set.of()).size());
        assertTrue(guards.stream().allMatch(view -> posts.post(view.actorId()).orElseThrow().heldDoors().isEmpty()));
    }

    @Test
    void onHardOnlyAGuardThatCanShootGoesToTheRoofAndASwordsmanKeepsHunting() {
        // Live 2026-11-15, Stonefield: both day guards, with wooden swords, stood on the roof while a zombie killed Lina below.
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        world.difficulty = org.bukkit.Difficulty.HARD;
        final List<VillagerResidentView> guards = java.util.stream.IntStream.of(10, 12, 14)
            .mapToObj(bed -> VillagerResidentViews.view(
                world, bed, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
            ))
            .toList();
        guards.forEach(view -> core.actors.register(view.snapshot()));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, guards.toArray(VillagerResidentView[]::new));
        final VillagerGatherBuildings buildings = new VillagerGatherBuildings(core.survey, Logger.getLogger("test"));
        final ai.epic.core.api.world.LadderColumn ladder = VillagerLadderPrepTest.column(List.of(true, true), false);
        buildings.tick(1L, capture);
        core.survey.complete(core.survey.last(), List.of(VillagerLadderPrepTest.building(ladder)), 0);
        buildings.tick(2L, capture);
        final Logger logger = Logger.getLogger("guard-posts-hard");
        logger.setUseParentHandlers(false);
        final List<String> lines = new java.util.ArrayList<>();
        logger.addHandler(new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                lines.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        final VillagerGuardPosts posts = new VillagerGuardPosts(
            core.navigation, core.actors, core.outcomes(), buildings, village -> Optional.of(ladder), logger
        );
        final ai.epic.core.api.actor.ActorId archer = guards.get(1).actorId();
        posts.shoots(archer::equals);

        posts.tick(3L, capture, Set.of("village-a"), Map.of(), Set.of(guards.get(2).actorId()));
        assertTrue(posts.post(archer).isPresent(), "the one with a crossbow holds the roof");
        assertTrue(posts.post(guards.get(0).actorId()).isEmpty(), "a swordsman is posted nowhere and keeps hunting");
        assertTrue(posts.post(guards.get(2).actorId()).isEmpty());
        // Live 2026-11-15, 22:44: three guards with no bow were said to wait in bed while they killed eight monsters.
        final String name0 = guards.get(0).resident().identityName();
        final String name2 = guards.get(2).resident().identityName();
        assertTrue(lines.stream().anyMatch(line -> line.contains("hunting, no bow and arrows=[" + name0 + "]")
            && line.contains("waiting in bed=[" + name2 + "]")), lines.toString());
    }

    @Test
    void onHardTheRoofPostCoversTheDoorFromTheEdgeAboveIt() {
        final SurveyedBuilding hall = VillagerGatherBuildingsTest.building(0, 1, 12, 2.0D, true, true);
        final ai.epic.core.api.WorldPosition overDoor = VillagerCoreApiFixture.position(0.5D, 69, 0.5D);
        final ai.epic.core.api.WorldPosition farEdge = VillagerCoreApiFixture.position(4.5D, 69, 4.5D);
        final SurveyedBuilding edged = new SurveyedBuilding(
            hall.doorways(), hall.interiorStances(), hall.stances(),
            List.of(new ai.epic.core.api.world.RoofStance(farEdge, true), hall.roofStances().getFirst(),
                new ai.epic.core.api.world.RoofStance(overDoor, true)),
            hall.minimum(), hall.maximum(), hall.centerDistance(), List.of()
        );
        final ai.epic.core.api.world.LadderColumn ladder = VillagerLadderPrepTest.column(List.of(true, true), false);

        final DefencePost hard = VillagerGuardPosts.roofPost(ladder, edged, true);
        assertEquals(List.of(ladder.topOut(), overDoor, hall.roofStances().getFirst().stance()), hard.stances());
        assertEquals(List.of(ladder.topOut(), hall.roofStances().getFirst().stance()),
            VillagerGuardPosts.roofPost(ladder, edged, false).stances(), "otherwise no stance beside a drop");
    }

    @Test
    void guardsCalledUpLaterFillOpenRolesWithoutMovingPostedGuards() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final List<VillagerResidentView> guards = java.util.stream.IntStream.of(10, 12, 14, 16, 18)
            .mapToObj(bed -> VillagerResidentViews.view(
                world, bed, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.ACTIVE, true
            ))
            .toList();
        guards.forEach(view -> core.actors.register(view.snapshot()));
        final VillagerResidentCapture firstTwo = VillagerResidentViews.capture(1L, guards.get(3), guards.get(4));
        final VillagerResidentCapture all = VillagerResidentViews.capture(1L, guards.toArray(VillagerResidentView[]::new));
        final VillagerGatherBuildings buildings = new VillagerGatherBuildings(core.survey, Logger.getLogger("test"));
        final ai.epic.core.api.world.LadderColumn ladder = VillagerLadderPrepTest.column(List.of(true, true), false);
        buildings.tick(1L, all);
        core.survey.complete(core.survey.last(), List.of(VillagerLadderPrepTest.building(ladder)), 0);
        buildings.tick(2L, all);
        final VillagerGuardPosts posts = new VillagerGuardPosts(
            core.navigation, core.actors, core.outcomes(), buildings, village -> Optional.of(ladder), Logger.getLogger("test")
        );

        posts.tick(3L, firstTwo, Set.of("village-a"), Map.of(), Set.of());
        final Map<ai.epic.core.api.actor.ActorId, DefencePost> before = Map.of(
            guards.get(3).actorId(), posts.post(guards.get(3).actorId()).orElseThrow(),
            guards.get(4).actorId(), posts.post(guards.get(4).actorId()).orElseThrow()
        );
        assertEquals(1, before.values().stream().filter(post -> post.heldDoors().isEmpty()).count());

        final Set<ai.epic.core.api.actor.ActorId> joined = posts.tick(4L, all, Set.of("village-a"), Map.of(), Set.of());
        assertEquals(Set.of(guards.get(0).actorId(), guards.get(1).actorId(), guards.get(2).actorId()), joined);
        before.forEach((actorId, post) -> assertEquals(post, posts.post(actorId).orElseThrow()));
        assertEquals(2, guards.stream().map(view -> posts.post(view.actorId()).orElseThrow())
            .filter(post -> post.heldDoors().isEmpty()).count());
    }
}
