package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.wall.VillagerWallLayout;
import ai.epic.villagers.wall.VillagerWallPalette;
import ai.epic.villagers.wall.VillagerWallPlan;
import ai.epic.villagers.wall.VillagerWallShape;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Exercises the room {@link VillagerWallPlans} leaves inside a wall ("If the wall is running into a house
 * the wall is in the wrong place. The wall was to go around the full village including all the roads and out buildings
 * leaving plently of room inside the town wall"). Live on the test server Firholt's wall line crossed a house roof at
 * 650,69,-1037. Pure: the circle's radius and the crossing test, with every shape's outline checked to hold the pieces.
 */
final class VillagerWallPlansRoomTest {
    @Test
    void theWallsCircleGrowsUntilEveryRecordedPieceLiesWellInsideIt() {
        final List<int[]> pieces = List.of(new int[] {-5, -5, 5, 5}, new int[] {30, -4, 40, 4});
        assertEquals(30.0D, VillagerWallPlans.enclosing(0, 0, 30.0D, List.of()), "no pieces: the defended radius");
        final double radius = VillagerWallPlans.enclosing(0, 0, 30.0D, pieces);
        assertEquals(Math.hypot(41, 5) + VillagerWallPlans.ROOM_BLOCKS, radius, 1e-9, "the far house's far corner, and room");
        for (int seed = 0; seed < 40; seed++) {
            final var outline = VillagerWallLayout.layOut(seed, 0, 0, radius);
            final var plan = new VillagerWallPlan(outline.shape(), VillagerWallPalette.PLAINS, outline.columns().stream()
                .map(column -> new VillagerWallPlan.Column(column.x(), column.z(), 64, VillagerWallPlan.Kind.WALL, false, 0)).toList());
            assertFalse(VillagerWallPlans.crosses(plan, pieces), "seed " + seed + " " + outline.shape());
        }
    }

    @Test
    void aKeptPlanWithAColumnOnAHouseOrRoadIsFoundAndASkippedColumnIsNot() {
        final List<int[]> house = List.<int[]>of(new int[] {648, -1040, 652, -1034});
        final var through = new VillagerWallPlan(VillagerWallShape.SQUARE, VillagerWallPalette.PLAINS, List.of(
            new VillagerWallPlan.Column(650, -1037, 69, VillagerWallPlan.Kind.WALL, false, 0)));
        assertTrue(VillagerWallPlans.crosses(through, house), "Firholt's line over the roof");
        final var skipped = new VillagerWallPlan(VillagerWallShape.SQUARE, VillagerWallPalette.PLAINS, List.of(
            new VillagerWallPlan.Column(650, -1037, 69, VillagerWallPlan.Kind.SKIPPED, false, 0)));
        assertFalse(VillagerWallPlans.crosses(skipped, house));
    }
}
