package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.world.*;
import ai.epic.villagers.storage.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises {@link VillagerBushOpening} through the real {@link VillagerForestWorkCoordinator} and Core's test
 * services: a base sealed in natural leaves has its nearest side leaf broken with approach before the felling, a broken
 * leaf lets the felling through at once, a failed break makes the base wait, and leaves a player placed or an open side
 * leave the felling as before. {@link VillagerForestWorkCoordinatorTest} is the fixture: one acacia at 20,64,0 and one
 * forester. Live 2026-11-30 on the test server: 11 jungle bushes refused Anna's fellings with no_interaction_standpoint. */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerBushOpeningTest {
    static final BlockCoordinate BASE = new BlockCoordinate(20, 64, 0);
    static final String NATURAL = "minecraft:oak_leaves[distance=1,persistent=false,waterlogged=false]";
    static final String PLACED = "minecraft:oak_leaves[distance=1,persistent=true,waterlogged=false]";
    final VillagerForestWorkCoordinatorTest fixture = new VillagerForestWorkCoordinatorTest();
    final Map<BlockCoordinate, String> data = new HashMap<>();

    private void sealWith(String leaf) {
        for (int[] side : new int[][] {{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
            data.put(new BlockCoordinate(BASE.x() + side[0], BASE.y(), BASE.z() + side[1]), leaf);
            // A cross of leaves above, as at 811,70,581.
            data.put(new BlockCoordinate(BASE.x() + side[0], BASE.y() + 1, BASE.z() + side[1]), leaf);
        }
        data.put(new BlockCoordinate(BASE.x(), BASE.y() + 1, BASE.z()), leaf);
    }

    private void setup(VillagerDatabase db) {
        fixture.setup(db);
        fixture.forests.bushReads((world, x, y, z) -> Optional.of(data.getOrDefault(new BlockCoordinate(x, y, z), "minecraft:air")));
    }

    private List<WorldActionRequest> leafBreaks() {
        return fixture.core.worldActions.submissions.stream()
            .filter(request -> request.kind() == WorldActionKind.BREAK_BLOCK && request.expectedBlockKey().endsWith("_leaves")).toList();
    }

    @Test void aSealedBaseHasItsNearestSideOpenedLeafByLeafThenIsFelled(VillagerDatabase db) {
        sealWith(NATURAL);
        setup(db);
        fixture.surveyThenRun();

        assertTrue(fixture.core.worldActions.trees.submissions.isEmpty(), "no felling while the log is sealed");
        var leaf = leafBreaks().getFirst();
        assertTrue(leaf.approach(), "Core walks the forester to a stance that sees the leaf");
        assertEquals("minecraft:oak_leaves", leaf.expectedBlockKey());
        assertEquals(64, (int) Math.floor(leaf.target().y()));
        assertEquals(1, Math.abs((int) Math.floor(leaf.target().x()) - BASE.x()) + Math.abs((int) Math.floor(leaf.target().z()) - BASE.z()));
        assertTrue(fixture.forests.activeActorIds().contains(fixture.forester.actorId()), "the forester is driven here meanwhile");

        int x = (int) Math.floor(leaf.target().x());
        int z = (int) Math.floor(leaf.target().z());
        data.put(new BlockCoordinate(x, 64, z), "minecraft:air");
        fixture.core.worldActions.complete();
        fixture.tick(101, Set.of(), Set.of(), Set.of());
        assertTrue(fixture.core.worldActions.trees.submissions.isEmpty(), "the leaf above the gap still blocks sight and head room");
        var above = leafBreaks().getLast();
        assertEquals(new BlockCoordinate(x, 65, z), new BlockCoordinate((int) Math.floor(above.target().x()),
            (int) Math.floor(above.target().y()), (int) Math.floor(above.target().z())), "the same side, one up");

        data.put(new BlockCoordinate(x, 65, z), "minecraft:air");
        fixture.core.worldActions.complete();
        fixture.tick(102, Set.of(), Set.of(), Set.of());
        assertEquals(1, fixture.core.worldActions.trees.submissions.size(), "the opened bush is felled on its next turn");
        assertEquals(BASE, fixture.core.worldActions.trees.submissions.getFirst().base());
    }

    @Test void aLeafThatIsNotBrokenMakesTheBaseWait(VillagerDatabase db) {
        sealWith(NATURAL);
        setup(db);
        fixture.surveyThenRun();
        assertEquals(1, leafBreaks().size());

        fixture.core.worldActions.fail("no_interaction_standpoint");
        fixture.tick(101, Set.of(), Set.of(), Set.of());
        fixture.tick(102, Set.of(), Set.of(), Set.of());
        assertEquals(1, leafBreaks().size(), "the base waits: no second break at once");
        assertTrue(fixture.core.worldActions.trees.submissions.isEmpty());
    }

    @Test void aRefusedLeafBreakMakesTheBaseWait(VillagerDatabase db) {
        sealWith(NATURAL);
        setup(db);
        fixture.core.worldActions.refusal = ApiResult.failure(ai.epic.core.api.ApiOutcome.CONFLICT, "player_placed_block", "fixture");
        fixture.surveyThenRun();
        fixture.tick(101, Set.of(), Set.of(), Set.of());
        assertTrue(fixture.core.worldActions.trees.submissions.isEmpty());
        assertEquals(1, fixture.core.worldActions.submissions.size(), "asked once, then the base waits");
    }

    @Test void leavesAPlayerPlacedOrAnOpenSideLeaveTheFellingAsBefore(VillagerDatabase db) {
        sealWith(PLACED);
        setup(db);
        fixture.surveyThenRun();
        assertTrue(leafBreaks().isEmpty(), "a leaf a player placed is never broken here");
        assertEquals(1, fixture.core.worldActions.trees.submissions.size());
    }

    @Test void anOpenSideIsNotSealed() {
        var opening = new VillagerBushOpening(fixture.core.worldActions,
            () -> java.time.Instant.EPOCH, java.util.logging.Logger.getLogger("test"));
        sealWith(NATURAL);
        data.put(new BlockCoordinate(BASE.x() + 1, BASE.y(), BASE.z()), "minecraft:air");
        data.put(new BlockCoordinate(BASE.x() + 1, BASE.y() + 1, BASE.z()), "minecraft:air");
        opening.blocks((world, x, y, z) -> Optional.of(data.getOrDefault(new BlockCoordinate(x, y, z), "minecraft:air")));
        assertTrue(opening.sealingLeaf(null, BASE, 30, 0).isEmpty(), "an open side needs no opening");
        data.put(new BlockCoordinate(BASE.x() + 1, BASE.y(), BASE.z()), "minecraft:stone");
        data.put(new BlockCoordinate(BASE.x() + 1, BASE.y() + 1, BASE.z()), NATURAL);
        assertEquals(new BlockCoordinate(20, 64, -1), opening.sealingLeaf(null, BASE, 30, 0).orElseThrow(),
            "a side with stone in it is not opened: the next nearest is");
        sealWith(NATURAL);
        assertEquals(new BlockCoordinate(21, 64, 0), opening.sealingLeaf(null, BASE, 30, 0).orElseThrow(), "the side nearest the forester");
        data.put(new BlockCoordinate(BASE.x(), BASE.y() + 1, BASE.z()), "minecraft:jungle_log[axis=y]");
        assertTrue(opening.sealingLeaf(null, BASE, 30, 0).isEmpty(), "a log above is a tree, not a bush");
    }
}
