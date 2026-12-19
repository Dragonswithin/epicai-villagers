package ai.epic.villagers.runtime;

import ai.epic.core.api.world.BlockCoordinate;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises {@link VillagerTreeGrowthClearance}, the maintainer's "Wider no-plant margin" of 2026-12-01: a replant outside the
 * village is refused within {@link VillagerTreeGrowthClearance#MARGIN} blocks of a recorded use on either axis, checked
 * for every cell of a two-by-two root, and allowed beyond it; no Core read is made.
 */
final class VillagerTreeGrowthClearanceTest {
    final UUID world = UUID.randomUUID();
    final VillagerTreeGrowthClearance clearance = new VillagerTreeGrowthClearance();
    final List<VillagerTreeReplantPolicy.Box> pen = List.of(new VillagerTreeReplantPolicy.Box(10, 0, 14, 4));

    VillagerTreeBasePolicy.Key tree(int x, int z, boolean giant) {
        var at = new BlockCoordinate(x, 64, z);
        var cells = giant ? Set.of(at, new BlockCoordinate(x + 1, 64, z), new BlockCoordinate(x, 64, z + 1),
            new BlockCoordinate(x + 1, 64, z + 1)) : Set.of(at);
        return new VillagerTreeBasePolicy.Key(world, "minecraft:overworld", new VillagerTreeBaseSurvey.Root(
            giant ? "minecraft:spruce_log" : "minecraft:oak_log", cells,
            giant ? VillagerTreeBaseSurvey.Shape.TWO_BY_TWO : VillagerTreeBaseSurvey.Shape.SINGLE));
    }

    boolean clear(VillagerTreeBasePolicy.Key tree) {
        return clearance.clear(tree, VillagerTreeBasePolicy.replant(tree, cell -> true), pen).orElseThrow();
    }

    @Test void aReplantWithinTheMarginOfAUseIsRefusedAndOneBeyondItIsAllowed() {
        assertFalse(clear(tree(10 - VillagerTreeGrowthClearance.MARGIN, 2, false)), "four blocks west of the pen");
        assertFalse(clear(tree(12, 4 + VillagerTreeGrowthClearance.MARGIN, false)), "four blocks south of the pen");
        assertTrue(clear(tree(10 - VillagerTreeGrowthClearance.MARGIN - 1, 2, false)), "five blocks west");
        assertTrue(clear(tree(30, 30, false)));
    }

    @Test void everyCellOfATwoByTwoRootIsJudged() {
        // The chosen corner is five blocks off; its neighbour cell is four.
        assertTrue(clear(tree(10 - VillagerTreeGrowthClearance.MARGIN - 1, 2, false)));
        assertFalse(clear(tree(10 - VillagerTreeGrowthClearance.MARGIN - 1, 2, true)));
    }

    @Test void aVillageWithAWallKeepsTheMarginFromItsColumnsThroughThePolicy() {
        var wall = new ai.epic.villagers.wall.VillagerWallPlan(ai.epic.villagers.wall.VillagerWallShape.SQUARE,
            ai.epic.villagers.wall.VillagerWallPalette.PLAINS, List.of(
                new ai.epic.villagers.wall.VillagerWallPlan.Column(-10, -10, 64, ai.epic.villagers.wall.VillagerWallPlan.Kind.WALL, false, 0),
                new ai.epic.villagers.wall.VillagerWallPlan.Column(10, -10, 64, ai.epic.villagers.wall.VillagerWallPlan.Kind.WALL, false, 0),
                new ai.epic.villagers.wall.VillagerWallPlan.Column(10, 10, 64, ai.epic.villagers.wall.VillagerWallPlan.Kind.WALL, false, 0),
                new ai.epic.villagers.wall.VillagerWallPlan.Column(-10, 10, 64, ai.epic.villagers.wall.VillagerWallPlan.Kind.WALL, false, 0)));
        var area = new VillagerTreeReplantPolicy.Area(world, "minecraft:overworld", List.of(), List.of(wall), true);
        var near = tree(13, 10, false);
        var far = tree(30, 30, false);
        assertEquals(VillagerTreeReplantPolicy.Decision.GROWTH_BLOCKS_USE, VillagerTreeReplantPolicy.check(near,
            VillagerTreeBasePolicy.replant(near, cell -> true), Optional.of(area), clearance));
        assertEquals(VillagerTreeReplantPolicy.Decision.ALLOW, VillagerTreeReplantPolicy.check(far,
            VillagerTreeBasePolicy.replant(far, cell -> true), Optional.of(area), clearance));
    }
}
