package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.navigation.NavigationFailureReason;
import ai.epic.core.api.navigation.NavigationState;
import ai.epic.core.api.navigation.StartExit;
import ai.epic.core.api.state.ActorPose;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link VillagerTrappedBodies}: a crawling body whose walks fail twice in the trapping ways is held from every owner
 * for a minute, then let try, and held twice as long when it fails again from the same place; a failure for a goal with no
 * stance, a body standing whose walks Core did not judge, a body crawling at one check only, or failures from different
 * places trap nobody; a walk that arrives, or a body that stands up or moves, frees it. A body standing whose walks Core
 * found no way off for (API 2.121) is trapped too, held from errands but left to the exits; a failure Core certified a way
 * off for frees either. How long a body is held is told tick by tick.
 */
final class VillagerTrappedBodiesTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView raymond = VillagerResidentViews.view(
        this.world, 4, "carpenter", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
    private final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.raymond);
    private final Map<ActorId, ActorPose> poses = new HashMap<>();
    private final VillagerTrappedBodies trapped = new VillagerTrappedBodies(
        actorId -> Optional.ofNullable(this.poses.get(actorId)), Logger.getLogger("test"));

    @Test
    void aCrawlingBodyThatCannotWalkIsHeldThenLetTryLessAndLessOften() {
        // Live 2026-11-13: Raymond crawled on a potted dead bush under a slab and failed twelve walks.
        this.poses.put(this.raymond.actorId(), ActorPose.CRAWLING);
        this.fail(NavigationFailureReason.PLANNING_LIMIT, "frontier_unresolved");
        this.trapped.tick(1L, this.capture);
        assertTrue(this.trapped.heldActorIds(1L).isEmpty(), "one failure is no trap");
        this.fail(NavigationFailureReason.NO_ROUTE, "no_route");
        this.trapped.tick(1L + VillagerTrappedBodies.CHECK_PERIOD_TICKS, this.capture);
        final long trappedAt = 1L + VillagerTrappedBodies.CHECK_PERIOD_TICKS;
        assertEquals(Set.of(this.raymond.actorId()), this.trapped.heldActorIds(trappedAt));
        assertEquals(Set.of(this.raymond.actorId()), this.trapped.trappedActorIds());

        // The wait over, it is let try; failing again where it was, it waits twice as long.
        final long tryAt = trappedAt + VillagerTrappedBodies.FIRST_WAIT_TICKS;
        assertTrue(this.trapped.heldActorIds(tryAt).isEmpty(), "let try");
        this.fail(NavigationFailureReason.INCOMPLETE_WORLD_DATA, "incomplete_world_data");
        this.trapped.tick(tryAt, this.capture);
        assertTrue(this.trapped.heldActorIds(tryAt + 2L * VillagerTrappedBodies.FIRST_WAIT_TICKS - 1L).contains(this.raymond.actorId()));
        assertTrue(this.trapped.heldActorIds(tryAt + 2L * VillagerTrappedBodies.FIRST_WAIT_TICKS).isEmpty());

        // Freed by hand, it stands up: free at the next check.
        this.poses.put(this.raymond.actorId(), ActorPose.STANDING);
        this.trapped.tick(tryAt + VillagerTrappedBodies.CHECK_PERIOD_TICKS, this.capture);
        assertTrue(this.trapped.trappedActorIds().isEmpty());
    }

    @Test
    void aBadGoalOrAStandingBodyTrapsNobodyAndAnArrivalFreesOne() {
        this.poses.put(this.raymond.actorId(), ActorPose.CRAWLING);
        this.fail(NavigationFailureReason.NO_ROUTE, VillagerTrappedBodies.BAD_GOAL);
        this.fail(NavigationFailureReason.NO_ROUTE, VillagerTrappedBodies.BAD_GOAL);
        this.trapped.tick(1L, this.capture);
        assertTrue(this.trapped.trappedActorIds().isEmpty(), "a goal with no stance is the target's fault");

        this.poses.put(this.raymond.actorId(), ActorPose.STANDING);
        this.fail(NavigationFailureReason.NO_ROUTE, "no_route");
        this.fail(NavigationFailureReason.NO_ROUTE, "no_route");
        this.trapped.tick(1L + VillagerTrappedBodies.CHECK_PERIOD_TICKS, this.capture);
        assertTrue(this.trapped.trappedActorIds().isEmpty(), "standing, its walks fail for other reasons");

        this.poses.put(this.raymond.actorId(), ActorPose.CRAWLING);
        this.trapped.tick(1L + 2L * VillagerTrappedBodies.CHECK_PERIOD_TICKS, this.capture);
        assertTrue(this.trapped.trappedActorIds().isEmpty(), "crawling at one check is not yet a trap: a body put down under a low roof crawls a moment");
        this.trapped.tick(1L + 3L * VillagerTrappedBodies.CHECK_PERIOD_TICKS, this.capture);
        assertEquals(Set.of(this.raymond.actorId()), this.trapped.trappedActorIds());
        this.trapped.onEvent(this.event(new CoreEventDetail.NavigationEnded(NavigationState.ARRIVED, Optional.empty(), Optional.empty(),
            Optional.empty(), Optional.empty()), "navigation_arrived"));
        assertTrue(this.trapped.trappedActorIds().isEmpty(), "a walk that arrives frees it");
    }

    @Test
    void tellsHowMuchLongerABodyIsHeld() {
        final ActorId raymond = this.raymond.actorId();
        this.poses.put(raymond, ActorPose.CRAWLING);
        this.fail(NavigationFailureReason.NO_ROUTE, "no_route");
        this.fail(NavigationFailureReason.NO_ROUTE, "no_route");
        this.trapped.tick(1L, this.capture);
        assertEquals(OptionalLong.empty(), this.trapped.heldFor(raymond, 1L), "not trapped yet");
        final long trappedAt = 1L + VillagerTrappedBodies.CHECK_PERIOD_TICKS;
        this.trapped.tick(trappedAt, this.capture);
        assertEquals(OptionalLong.of(VillagerTrappedBodies.FIRST_WAIT_TICKS), this.trapped.heldFor(raymond, trappedAt));
        final long last = trappedAt + VillagerTrappedBodies.FIRST_WAIT_TICKS - 1L;
        assertEquals(OptionalLong.of(1L), this.trapped.heldFor(raymond, last));
        assertTrue(this.trapped.heldActorIds(last).contains(raymond));
        assertEquals(OptionalLong.empty(), this.trapped.heldFor(raymond, last + 1L), "let try again, as heldActorIds says");
        assertTrue(this.trapped.heldActorIds(last + 1L).isEmpty());
        assertEquals(OptionalLong.empty(), this.trapped.heldFor(ActorId.random(), trappedAt));
    }

    @Test
    void failuresFromDifferentPlacesAreNoTrap() {
        // Villagers-scout and core-scout, 2026-11-14: Annette's two failures came from different places, a retreat between.
        this.poses.put(this.raymond.actorId(), ActorPose.CRAWLING);
        this.fail(NavigationFailureReason.PLANNING_LIMIT, "spell_exhausted");
        this.trapped.tick(1L, this.capture);
        final VillagerResidentView moved = new VillagerResidentView(this.raymond.resident(), this.raymond.snapshot(), this.raymond.world(),
            this.world.location(30.5D, 64.0D, 0.5D), VillagerDailyPhase.ACTIVE, false, this.raymond.villageKey(), this.raymond.villageCenter());
        final VillagerResidentCapture elsewhere = VillagerResidentViews.capture(2L, moved);
        this.fail(NavigationFailureReason.NO_ROUTE, "no_route");
        this.trapped.tick(1L + VillagerTrappedBodies.CHECK_PERIOD_TICKS, elsewhere);
        this.trapped.tick(1L + 2L * VillagerTrappedBodies.CHECK_PERIOD_TICKS, elsewhere);
        assertTrue(this.trapped.trappedActorIds().isEmpty(), "one failure from each place");
    }

    @Test
    void aStandingBodyCoreFindsNoWayOffIsHeldFromErrandsButLeftToTheExits() {
        // Core 2.121 (core-scout, 2026-11-14): Emma stood in a cauldron, and only the log's start connections said so.
        this.poses.put(this.raymond.actorId(), ActorPose.STANDING);
        this.fail(NavigationFailureReason.NO_ROUTE, "no_route", StartExit.NONE);
        this.fail(NavigationFailureReason.NO_ROUTE, "no_route", StartExit.UNKNOWN);
        this.trapped.tick(1L, this.capture);
        assertTrue(this.trapped.heldActorIds(1L).isEmpty(), "one failure with no way off is no trap");
        this.fail(NavigationFailureReason.PLANNING_LIMIT, "frontier_unresolved", StartExit.NONE);
        final long trappedAt = 1L + VillagerTrappedBodies.CHECK_PERIOD_TICKS;
        this.trapped.tick(trappedAt, this.capture);
        assertEquals(Set.of(this.raymond.actorId()), this.trapped.heldActorIds(trappedAt));
        assertTrue(this.trapped.heldFromExitsActorIds(trappedAt).isEmpty(), "a hole, leaf or perch exit may still walk it out");
        assertTrue(this.trapped.trappedActorIds().isEmpty(), "the exits are asked for it");

        // Standing, it stays trapped; moved half a block, it is free.
        this.trapped.tick(trappedAt + VillagerTrappedBodies.CHECK_PERIOD_TICKS, this.capture);
        assertEquals(Set.of(this.raymond.actorId()), this.trapped.heldActorIds(trappedAt + VillagerTrappedBodies.CHECK_PERIOD_TICKS));
        final VillagerResidentView moved = new VillagerResidentView(this.raymond.resident(), this.raymond.snapshot(), this.raymond.world(),
            this.world.location(30.5D, 64.0D, 0.5D), VillagerDailyPhase.ACTIVE, false, this.raymond.villageKey(), this.raymond.villageCenter());
        this.trapped.tick(trappedAt + 2L * VillagerTrappedBodies.CHECK_PERIOD_TICKS, VillagerResidentViews.capture(2L, moved));
        assertTrue(this.trapped.heldActorIds(trappedAt + 2L * VillagerTrappedBodies.CHECK_PERIOD_TICKS).isEmpty());
    }

    @Test
    void aFailureCoreCertifiedAWayOffForFreesATrapAndClearsTheCount() {
        this.poses.put(this.raymond.actorId(), ActorPose.CRAWLING);
        this.fail(NavigationFailureReason.NO_ROUTE, "no_route");
        this.fail(NavigationFailureReason.NO_ROUTE, "no_route");
        this.trapped.tick(1L, this.capture);
        this.trapped.tick(1L + VillagerTrappedBodies.CHECK_PERIOD_TICKS, this.capture);
        assertEquals(Set.of(this.raymond.actorId()), this.trapped.trappedActorIds());
        assertEquals(Set.of(this.raymond.actorId()), this.trapped.heldFromExitsActorIds(1L + VillagerTrappedBodies.CHECK_PERIOD_TICKS));

        this.fail(NavigationFailureReason.NO_ROUTE, "no_route", StartExit.CERTIFIED);
        assertTrue(this.trapped.trappedActorIds().isEmpty(), "Core found a way off where it stood");
        this.fail(NavigationFailureReason.NO_ROUTE, "no_route");
        this.trapped.tick(1L + 2L * VillagerTrappedBodies.CHECK_PERIOD_TICKS, this.capture);
        assertTrue(this.trapped.trappedActorIds().isEmpty(), "the count began again: one failure since");
    }

    private void fail(final NavigationFailureReason reason, final String detail) {
        this.trapped.onEvent(this.event(new CoreEventDetail.NavigationEnded(NavigationState.FAILED, Optional.of(reason), Optional.of(detail),
            Optional.empty(), Optional.empty()),
            "navigation_failed_" + reason.name().toLowerCase(java.util.Locale.ROOT)));
    }

    private void fail(final NavigationFailureReason reason, final String detail, final StartExit exit) {
        this.trapped.onEvent(this.event(new CoreEventDetail.NavigationEnded(NavigationState.FAILED, Optional.of(reason), Optional.of(detail),
            Optional.of(40L), Optional.of(exit)), "navigation_failed_" + reason.name().toLowerCase(java.util.Locale.ROOT)));
    }

    private CoreEvent event(final CoreEventDetail detail, final String code) {
        return new CoreEvent(1L, CoreEventKind.NAVIGATION, Optional.of(this.raymond.actorId()), Optional.empty(), code, 1L, Instant.now(),
            Optional.of(detail), UUID.randomUUID());
    }
}
