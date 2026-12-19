package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.world.*;
import ai.epic.villagers.storage.*;
import java.util.*;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises {@link VillagerTreeApproach} through the real {@link VillagerForestWorkCoordinator} and Core's test
 * navigation: a chosen root in an unloaded chunk is walked to with one goal instead of being asked of Core,
 * the walking forester is reported as driven, an arrival is followed by the felling, and a failed walk makes
 * the root wait. {@link VillagerForestWorkCoordinatorTest} is the fixture: its acacia at 20,64,0 stands in
 * chunk 1,0 while the forester and the village are in chunk 0,0. */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerTreeApproachTest {
    static final BlockCoordinate ACACIA = new BlockCoordinate(20, 64, 0);
    final VillagerForestWorkCoordinatorTest fixture = new VillagerForestWorkCoordinatorTest();

    @Test void anUnloadedRootIsWalkedToAndItsFellingIsAskedOnArrival(VillagerDatabase db) {
        fixture.setup(db);
        fixture.world.unloadedChunks.add("1,0"); // The acacia at x=20 stands in chunk 1,0; the forester and the village are in 0,0.
        fixture.surveyThenRun();
        var trees = fixture.core.worldActions.trees;
        assertTrue(trees.submissions.isEmpty(), "Core refuses target_not_loaded: nothing is asked of it from afar");
        assertEquals(1, fixture.core.navigation.submissions.size());
        var walk = fixture.core.navigation.submissions.getFirst();
        assertEquals(fixture.forester.actorId(), walk.actorId());
        assertEquals(20.5D, walk.target().x());
        assertEquals(64.0D, walk.target().y());
        assertEquals(0.5D, walk.target().z());
        assertEquals(VillagerTreeApproach.NEAR_BASE, walk.arrival());
        assertEquals(List.of(fixture.forester.actorId()), fixture.claims, "a stroll ends before the walk, as before a felling");
        assertTrue(fixture.forests.activeActorIds().contains(fixture.forester.actorId()), "driven by forest work while it walks");
        assertEquals(1, fixture.tick(105, Set.of(), Set.of(), Set.of()).activeSessions());

        fixture.run(110, 140);
        assertTrue(fixture.forests.activeActorIds().contains(fixture.forester.actorId()));
        assertEquals(1, fixture.core.navigation.submissions.size(), "one durable goal, never a walk each pass");
        assertTrue(trees.submissions.isEmpty());

        fixture.world.unloadedChunks.clear(); // The forester near, Core holds the chunk loaded.
        fixture.core.navigation.arrive(fixture.core.navigation.requestsFor(fixture.forester.actorId()).getFirst());
        fixture.tick(150, Set.of(), Set.of(), Set.of());
        assertEquals(1, trees.submissions.size(), "admitted on the pass that sees the arrival, not at the next idle turn");
        assertEquals(ACACIA, trees.submissions.getFirst().base());
        assertEquals(1, fixture.core.navigation.submissions.size());
    }

    @Test void aFailedWalkMakesThatRootWaitLikeARefusedFelling(VillagerDatabase db) {
        fixture.setup(db);
        fixture.world.unloadedChunks.add("1,0");
        fixture.surveyThenRun();
        fixture.core.navigation.fail(fixture.core.navigation.requestsFor(fixture.forester.actorId()).getFirst());
        fixture.run(110, 100 + VillagerTreeDeferrals.FIRST_TICKS - 10);
        assertEquals(1, fixture.core.navigation.submissions.size(), "the root whose walk failed is not walked to again while it waits");
        assertFalse(fixture.forests.activeActorIds().contains(fixture.forester.actorId()));
        assertTrue(fixture.core.worldActions.trees.submissions.isEmpty());

        fixture.run(100 + VillagerTreeDeferrals.FIRST_TICKS, 100 + VillagerTreeDeferrals.FIRST_TICKS + VillagerForestWorkCoordinator.IDLE_RETRY_TICKS);
        assertEquals(2, fixture.core.navigation.submissions.size(), "its first wait over, the walk is tried once more");
    }

    @Test void aWalkThatFailsBesideATrunkWhoseGroundIsNowLoadedIsFelledAsAfterAnArrival(VillagerDatabase db) {
        // Live 2026-11-30 on the test server: the goal is the trunk's own cell, so Core ends the walk goal_column_holds_no_stance
        // once it has read that column; all four of Petra's walks ended so and each tree was left to wait.
        fixture.setup(db);
        fixture.world.unloadedChunks.add("1,0");
        fixture.surveyThenRun();
        fixture.world.unloadedChunks.remove("1,0");
        fixture.core.navigation.fail(fixture.core.navigation.requestsFor(fixture.forester.actorId()).getFirst());
        fixture.run(110, 100 + VillagerForestWorkCoordinator.IDLE_RETRY_TICKS + 20);
        assertFalse(fixture.core.worldActions.trees.submissions.isEmpty(), "the felling is asked, the tree does not wait");
    }

    @Test void anArrivalThatLeavesTheBaseUnloadedMakesThatRootWaitToo(VillagerDatabase db) {
        fixture.setup(db);
        fixture.world.unloadedChunks.add("1,0");
        fixture.surveyThenRun();
        fixture.core.navigation.arrive(fixture.core.navigation.requestsFor(fixture.forester.actorId()).getFirst());
        fixture.run(110, 100 + VillagerTreeDeferrals.FIRST_TICKS - 10);
        assertTrue(fixture.core.worldActions.trees.submissions.isEmpty(), "Core would only refuse target_not_loaded again");
        assertEquals(1, fixture.core.navigation.submissions.size(), "and the forester is not sent on the same walk every turn");
    }

    @Test void aWalkCutShortForAnotherOwnerIsCancelledAndDoesNotCountAgainstTheRoot(VillagerDatabase db) {
        fixture.setup(db);
        fixture.world.unloadedChunks.add("1,0");
        fixture.surveyThenRun();
        var walk = fixture.core.navigation.requestsFor(fixture.forester.actorId()).getFirst();
        fixture.tick(110, Set.of(fixture.forester.actorId()), Set.of(), Set.of());
        assertEquals(List.of(walk), fixture.core.navigation.cancelled);
        assertFalse(fixture.forests.activeActorIds().contains(fixture.forester.actorId()));

        fixture.run(120, 100 + VillagerForestWorkCoordinator.IDLE_RETRY_TICKS);
        assertEquals(2, fixture.core.navigation.submissions.size(), "free again, the forester sets out for the same root at its next turn");
    }
}
