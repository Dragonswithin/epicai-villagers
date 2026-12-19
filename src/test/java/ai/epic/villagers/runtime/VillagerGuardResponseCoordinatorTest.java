package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ReflexEpisodeKind;
import ai.epic.villagers.FakePerception;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerGuardResponseCoordinator}: the nearest free on-duty guard is
 * sent at a fleeing resident's threat once, and at the mob a cornered civilian fights, but not at
 * a player the village has not turned against; a dispatch is forgotten once its fight ends, and one
 * whose fight never starts holds that guard off that threat for a while; the threats guards see are split among them in one pass; and a fighter collides only
 * while its fight is open, whatever other episode overlaps it.
 */
final class VillagerGuardResponseCoordinatorTest {
    @Test
    void sendsTheNearestFreeOnDutyGuardAtTheThreatOnce() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentView near = VillagerResidentViews.view(
            world, 10, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final VillagerResidentView far = VillagerResidentViews.view(
            world, 30, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final VillagerResidentView offDuty = VillagerResidentViews.view(
            world, 6, "guard", VillagerScheduleKind.NIGHT_GUARD, VillagerDailyPhase.SLEEPING, false
        );
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, baker, near, far, offDuty);
        final VillagerGuardResponseCoordinator coordinator =
            new VillagerGuardResponseCoordinator(core.control, core.actors, watch(core), (threat, village) -> true);
        final UUID zombie = UUID.randomUUID();
        final Map<ActorId, List<VillagerReflexEpisodes.Episode>> fleeing = Map.of(
            baker.actorId(), List.of(episode(ReflexEpisodeKind.THREAT_FLIGHT, zombie))
        );

        assertEquals(1, coordinator.tick(1L, capture, fleeing, Set.of(near.actorId())).dispatched());
        assertEquals(Map.of(far.actorId(), zombie), core.control.engagements);
        core.control.engagements.clear();

        final VillagerGuardResponseCoordinator fresh =
            new VillagerGuardResponseCoordinator(core.control, core.actors, watch(core), (threat, village) -> true);
        assertEquals(1, fresh.tick(2L, capture, fleeing, Set.of()).dispatched());
        assertEquals(Map.of(near.actorId(), zombie), core.control.engagements);
        assertEquals(Set.of(near.actorId()), fresh.dispatchedGuards());
        assertEquals(0, fresh.tick(3L, capture, fleeing, Set.of()).dispatched());
        assertEquals(1, core.control.engagements.size());
    }

    @Test
    void forgetsADispatchOnceItsFightEndsAndBacksOffOneThatNeverStarted() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 10, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, baker, guard);
        final VillagerGuardResponseCoordinator coordinator =
            new VillagerGuardResponseCoordinator(core.control, core.actors, watch(core), (threat, village) -> true);
        final UUID zombie = UUID.randomUUID();
        final Map<ActorId, List<VillagerReflexEpisodes.Episode>> fleeing = Map.of(
            baker.actorId(), List.of(episode(ReflexEpisodeKind.THREAT_FLIGHT, zombie))
        );

        assertEquals(1, coordinator.tick(1L, capture, fleeing, Set.of()).dispatched());
        final Map<ActorId, List<VillagerReflexEpisodes.Episode>> fighting = Map.of(
            baker.actorId(), List.of(episode(ReflexEpisodeKind.THREAT_FLIGHT, zombie)),
            guard.actorId(), List.of(episode(ReflexEpisodeKind.GUARD_ENGAGEMENT, zombie))
        );
        assertEquals(0, coordinator.tick(11L, capture, fighting, Set.of()).dispatched());
        assertEquals(1, coordinator.tick(21L, capture, fleeing, Set.of()).dispatched());

        final long refused = 21L + VillagerGuardResponseCoordinator.ENGAGE_GRACE_TICKS;
        assertEquals(0, coordinator.tick(refused, capture, fleeing, Set.of()).dispatched());
        assertTrue(coordinator.dispatchedGuards().isEmpty());
        assertEquals(0, coordinator.tick(refused + 10L, capture, fleeing, Set.of()).dispatched());
        assertEquals(1, coordinator.tick(
            refused + VillagerGuardResponseCoordinator.REFUSED_BACKOFF_TICKS, capture, fleeing, Set.of()
        ).dispatched());
    }

    @Test
    void sendsAGuardAtTheMobACorneredCivilianFights() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 10, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final UUID husk = UUID.randomUUID();
        final VillagerGuardResponseCoordinator coordinator =
            new VillagerGuardResponseCoordinator(core.control, core.actors, watch(core), (threat, village) -> true);

        final VillagerGuardResponseCoordinator.ResponseSummary summary = coordinator.tick(
            1L, VillagerResidentViews.capture(1L, baker, guard),
            Map.of(baker.actorId(), List.of(episode(ReflexEpisodeKind.GUARD_ENGAGEMENT, husk))), Set.of()
        );
        assertEquals(1, summary.dispatched());
        assertEquals(Map.of(guard.actorId(), husk), core.control.engagements);
    }

    @Test
    void sendsNoGuardAtAFledPlayerTheVillageHasNotTurnedAgainst() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 10, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final UUID player = UUID.randomUUID();
        final VillagerGuardResponseCoordinator coordinator = new VillagerGuardResponseCoordinator(
            core.control, core.actors, watch(core), (threat, village) -> !threat.equals(player)
        );
        final Map<ActorId, List<VillagerReflexEpisodes.Episode>> fleeing = Map.of(
            baker.actorId(), List.of(episode(ReflexEpisodeKind.THREAT_FLIGHT, player))
        );

        final VillagerGuardResponseCoordinator.ResponseSummary summary =
            coordinator.tick(1L, VillagerResidentViews.capture(1L, baker, guard), fleeing, Set.of());
        assertEquals(0, summary.dispatched());
        assertTrue(summary.villages().isEmpty());
        assertTrue(core.control.engagements.isEmpty());
    }

    @Test
    void aFighterCollidesOnlyWhileItsEngagementIsOpen() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 10, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        core.actors.register(guard.snapshot());
        final VillagerGuardResponseCoordinator coordinator =
            new VillagerGuardResponseCoordinator(core.control, core.actors, watch(core), (threat, village) -> true);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, guard);

        final VillagerReflexEpisodes.Episode fight = episode(ReflexEpisodeKind.GUARD_ENGAGEMENT, UUID.randomUUID());
        coordinator.tick(1L, capture, Map.of(guard.actorId(), List.of(fight)), Set.of());
        assertTrue(core.actors.conducts.get(guard.actorId()).collidable());
        final VillagerReflexEpisodes.Episode burning = new VillagerReflexEpisodes.Episode(
            ReflexEpisodeKind.HARM_EGRESS, Optional.of("alight"), 2L
        );
        coordinator.tick(2L, capture, Map.of(guard.actorId(), List.of(fight, burning)), Set.of());
        assertTrue(core.actors.conducts.get(guard.actorId()).collidable());

        coordinator.tick(3L, capture, Map.of(guard.actorId(), List.of(burning)), Set.of());
        assertFalse(core.actors.conducts.get(guard.actorId()).collidable());
    }

    @Test
    void splitsTheThreatsGuardsSeeAmongThemInOnePass() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView west = VillagerResidentViews.view(
            world, 0, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final VillagerResidentView east = VillagerResidentViews.view(
            world, 20, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.ACTIVE, true
        );
        final UUID westZombie = UUID.randomUUID();
        final UUID eastZombie = UUID.randomUUID();
        core.perception.scenes.put(west.actorId(), List.of(
            FakePerception.entity(westZombie, "minecraft:zombie", true, 2.0D, 0.0D),
            FakePerception.entity(eastZombie, "minecraft:husk", true, 22.0D, 0.0D)
        ));
        final VillagerThreatWatch watch = watch(core);
        final VillagerGuardResponseCoordinator coordinator =
            new VillagerGuardResponseCoordinator(core.control, core.actors, watch, (threat, village) -> true);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, west, east);

        watch.tick(1L, capture);
        final VillagerGuardResponseCoordinator.ResponseSummary summary = coordinator.tick(1L, capture, Map.of(), Set.of());

        assertEquals(2, summary.dispatched());
        assertEquals(0, summary.uncovered());
        assertEquals(Map.of("village-a", new VillagerGuardResponseCoordinator.Cover(2, 0)), summary.villages());
        assertEquals(Map.of(west.actorId(), westZombie, east.actorId(), eastZombie), core.control.engagements);
        assertEquals(0, coordinator.tick(2L, capture, Map.of(), Set.of()).dispatched());
    }

    private static VillagerThreatWatch watch(final VillagerCoreApiFixture core) {
        return new VillagerThreatWatch(core.perception, (player, village) -> false);
    }

    private static VillagerReflexEpisodes.Episode episode(final ReflexEpisodeKind kind, final UUID threat) {
        return new VillagerReflexEpisodes.Episode(kind, Optional.of(threat.toString()), 1L);
    }
}
