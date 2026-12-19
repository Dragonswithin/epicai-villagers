package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.world.*;
import ai.epic.villagers.storage.*;
import java.util.*;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises {@link VillagerTreeDeferrals} through the real {@link VillagerForestWorkCoordinator}, Core's test
 * services and the durable task store: the wait of a refused base that lengthens with each refusal, its
 * restoration from the saved no-mutation fellings at a restart, and its end when the captured shape changes.
 * {@link VillagerForestWorkCoordinatorTest} is the fixture: one acacia at 20,64,0 and one forester. */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerTreeDeferralsTest {
    static final BlockCoordinate ACACIA = new BlockCoordinate(20, 64, 0);
    static final BlockCoordinate OAK = new BlockCoordinate(12, 64, 0);
    final VillagerForestWorkCoordinatorTest fixture = new VillagerForestWorkCoordinatorTest();

    /** Core's answer for a base no body can stand beside: accepted, then failed at once with no cell cut. */
    private void refuseAtOnce(Set<BlockCoordinate> unstandable) {
        var trees = fixture.core.worldActions.trees;
        trees.admission = request -> {
            if (unstandable.contains(request.base())) {
                trees.statuses.put(request.requestId(), new TreeFellingStatus(request.requestId(), request.actorId(),
                    TreeFellingState.FAILED, 0, OptionalInt.empty(), 0, "no_interaction_standpoint", fixture.now));
                trees.receipts.put(request.requestId(), new TreeFellingReceipt(request, request.requestId(),
                    fixture.forester.snapshot().providerKey(), "a".repeat(64), "", TreeFellingState.FAILED,
                    OptionalInt.empty(), List.of(), true, fixture.now));
            } else {
                fixture.status(request, TreeFellingState.PREPARING);
            }
            return ApiResult.accepted(request.requestId());
        };
    }

    /** A one-log oak in the forester's own, loaded chunk. */
    private void addOak(long tick) {
        fixture.blocks.put(OAK, "minecraft:oak_log");
        fixture.blocks.put(new BlockCoordinate(12, 63, 0), "minecraft:dirt");
        fixture.hints.add(new VillagerTree(fixture.world.worldId(), 12, 64, 0, VillagerTreeKind.OAK, 1, 12, 0));
        fixture.forests.observe("village-a", fixture.world.world(), fixture.forester.villageCenter(), tick);
    }

    private long asked(BlockCoordinate base) {
        return fixture.core.worldActions.trees.submissions.stream().filter(request -> request.base().equals(base)).count();
    }

    @Test void aBaseRefusedTwiceWaitsAGameDayWhileTheOtherRootIsTried(VillagerDatabase db) {
        fixture.setup(db);
        addOak(0);
        refuseAtOnce(Set.of(ACACIA, OAK));
        fixture.surveyThenRun();
        var trees = fixture.core.worldActions.trees;
        // Live 2026-11-29 on the test server: with a flat 2,400-tick wait a forester asked the same four bases 99, 89, 59 and 48 times in a day.
        long secondWaitEnds = 100 + VillagerTreeDeferrals.FIRST_TICKS + VillagerTreeDeferrals.GAME_DAY_TICKS;
        fixture.run(110, secondWaitEnds - 10);
        var first = trees.submissions.get(0).base();
        var other = trees.submissions.get(1).base();
        assertEquals(Set.of(ACACIA, OAK), Set.of(first, other));
        assertEquals(List.of(first, other, first, other), trees.submissions.stream().map(TreeFellingRequest::base).toList(),
            "each base is asked a second time after its first wait, the other in between, and then waits a game day");

        fixture.run(secondWaitEnds, secondWaitEnds);
        assertEquals(3, asked(first), "a wait, not a ban: the base is asked again when its game day is over");
    }

    @Test void aRestartKeepsTheSavedRefusalSoThatBaseIsNotAskedFirstAndTheLoopDoesNotBeginAgain(VillagerDatabase db) {
        fixture.setup(db);
        refuseAtOnce(Set.of(ACACIA));
        fixture.surveyThenRun();
        assertEquals(1, asked(ACACIA));
        assertEquals(VillagerTreeFellingTasks.State.NO_MUTATION, new VillagerTreeFellingTasks(db).all().getFirst().state());
        fixture.forests.stop();

        fixture.setup(db); // The restart: server ticks begin again and nothing of the wait was kept in memory.
        addOak(0);
        refuseAtOnce(Set.of(ACACIA, OAK));
        fixture.surveyThenRun();
        var trees = fixture.core.worldActions.trees;
        assertEquals(OAK, trees.submissions.getLast().base(), "the other root is tried first");
        fixture.run(110, VillagerTreeDeferrals.FIRST_TICKS - 10);
        assertEquals(1, asked(ACACIA), "the saved no-mutation row keeps its base waiting from the start");

        fixture.run(VillagerTreeDeferrals.FIRST_TICKS, 20_000);
        assertEquals(2, asked(ACACIA), "the next refusal is the second: a game day, not 2,400 ticks again");
        assertEquals(2, asked(OAK));
    }

    @Test void aCompletedFellingForgetsTheRefusalsBeforeItAtTheNextStart(VillagerDatabase db) {
        fixture.setup(db);
        refuseAtOnce(Set.of(ACACIA));
        fixture.surveyThenRun();
        fixture.run(110, 100 + VillagerTreeDeferrals.FIRST_TICKS);
        assertEquals(2, asked(ACACIA));
        fixture.forests.stop();

        fixture.now = fixture.now.plusSeconds(3_600); // An hour on, the saved game-day wait has run down to the first wait.
        fixture.setup(db);
        refuseAtOnce(Set.of()); // Core can stand by the tree now.
        fixture.surveyThenRun();
        long gate = VillagerTreeDeferrals.FIRST_TICKS + VillagerForestWorkCoordinator.IDLE_RETRY_TICKS;
        fixture.run(110, gate);
        assertEquals(3, asked(ACACIA));
        fixture.completeCut(fixture.core.worldActions.trees.submissions.getLast(), List.of());
        assertEquals(1, fixture.tick(gate + 10, Set.of(), Set.of(), Set.of()).completed());
        fixture.forests.stop();

        fixture.now = fixture.now.plusSeconds(60);
        fixture.setup(db); // What stands at that base now is another tree: nothing keeps it waiting.
        refuseAtOnce(Set.of(ACACIA));
        fixture.surveyThenRun();
        assertEquals(4, asked(ACACIA));
    }

    @Test void aCompletedFellingForgetsTheRefusalBeforeItOnTheSameStart(VillagerDatabase db) {
        fixture.setup(db);
        refuseAtOnce(Set.of(ACACIA));
        fixture.surveyThenRun();
        refuseAtOnce(Set.of());
        long second = 100 + VillagerTreeDeferrals.FIRST_TICKS;
        fixture.run(110, second);
        assertEquals(2, asked(ACACIA));
        fixture.completeCut(fixture.core.worldActions.trees.submissions.getLast(), List.of());
        assertEquals(1, fixture.tick(second + 10, Set.of(), Set.of(), Set.of()).completed());

        refuseAtOnce(Set.of(ACACIA)); // The fixture's logs still stand: surveyed again, they are the tree that grew there.
        fixture.forests.observe("village-a", fixture.world.world(), fixture.forester.villageCenter(), second + 10);
        fixture.run(second + 20, second + 2 * VillagerForestWorkCoordinator.IDLE_RETRY_TICKS + VillagerTreeDeferrals.FIRST_TICKS + VillagerForestWorkCoordinator.IDLE_RETRY_TICKS);
        assertEquals(4, asked(ACACIA), "refused again, it is asked once more after the first wait, not after a game day");
    }

    @Test void aTwiceRefusedBaseIsAskedAgainOnceItsCapturedShapeChanges(VillagerDatabase db) {
        fixture.setup(db);
        refuseAtOnce(Set.of(ACACIA));
        fixture.surveyThenRun();
        fixture.run(110, 6_000);
        assertEquals(2, asked(ACACIA));

        fixture.blocks.put(new BlockCoordinate(20, 85, 0), "minecraft:acacia_log"); // The tree grew: another shape than the one refused.
        fixture.forests.observe("village-a", fixture.world.world(), fixture.forester.villageCenter(), 6_000);
        fixture.run(6_010, 7_300);
        assertEquals(3, asked(ACACIA));
        fixture.run(7_310, 20_000);
        assertEquals(3, asked(ACACIA), "refused in the new shape too, it waits again and longer");
    }
}
