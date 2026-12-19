package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.plan.VillagerVillagePlan;
import ai.epic.villagers.runtime.VillagerGroundRepairLoads.Point;
import ai.epic.villagers.wall.VillagerWallPalette;
import ai.epic.villagers.wall.VillagerWallPlan;
import ai.epic.villagers.wall.VillagerWallShape;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerGroundSupports}: the ground under a pen's whole footprint and the approach before its
 * gate, under each wall column that is built on (its fill included, a skipped column not) and under the lower half
 * of a door a tracked piece records carries something; other cells, an untracked house's door and another village
 * do not; and a replaced plan is read again.
 */
final class VillagerGroundSupportsTest {
    private static final String LOWER = "minecraft:oak_door[facing=east,half=lower,hinge=left,open=false,powered=false]";
    private static final String UPPER = "minecraft:oak_door[facing=east,half=upper,hinge=left,open=false,powered=false]";
    private final UUID world = UUID.randomUUID();

    private VillagerVillagePlan.Piece door(final int x, final boolean tracked) {
        return new VillagerVillagePlan.Piece(x, 64, 0, x, 65, 0, List.of(LOWER, UPPER), new int[] {0, 1}, tracked,
            tracked ? "" : "its bed was replaced");
    }

    @Test
    void namesTheGroundUnderAPenAWallColumnAndAHouseDoor() {
        final VillagerVillagePlan[] plan = {new VillagerVillagePlan("village-a", this.world, List.of(this.door(0, true), this.door(5, false)))};
        final var wall = new VillagerWallPlan(VillagerWallShape.SQUARE, VillagerWallPalette.PLAINS, List.of(
            new VillagerWallPlan.Column(20, 0, 65, VillagerWallPlan.Kind.WALL, false, 0),
            new VillagerWallPlan.Column(21, 0, 65, VillagerWallPlan.Kind.WALL, false, 2),
            new VillagerWallPlan.Column(22, 0, 65, VillagerWallPlan.Kind.SKIPPED, false, 0),
            new VillagerWallPlan.Column(23, 0, 65, VillagerWallPlan.Kind.GATE, false, 0)));
        final var pen = new VillagerAnimalPenStore.Plan(UUID.randomUUID(), "village-a", this.world, "minecraft:sheep",
            new VillagerAnimalPenLayout.Site(40, 83, 40), "minecraft:oak_fence", "minecraft:oak_fence_gate", false, Optional.empty());
        final var supports = new VillagerGroundSupports(
            key -> key.equals("village-a") ? Optional.of(plan[0]) : Optional.empty(),
            key -> key.equals("village-a") ? Optional.of(wall) : Optional.empty(),
            key -> key.equals("village-a") ? List.of(pen) : List.of());
        final var carries = supports.of("village-a");

        assertTrue(carries.test(new Point(0, 63, 0)), "under a recorded door's lower half");
        assertFalse(carries.test(new Point(0, 64, 0)), "the door's own cell is the plan's, not ground");
        assertFalse(carries.test(new Point(5, 63, 0)), "a house the village no longer keeps up");
        assertTrue(carries.test(new Point(20, 64, 0)), "under a wall column's lowest block");
        assertTrue(carries.test(new Point(21, 62, 0)), "under the fill below a wall column");
        assertFalse(carries.test(new Point(21, 64, 0)), "the fill itself is the wall's");
        assertFalse(carries.test(new Point(22, 64, 0)), "a skipped column is not built on");
        assertTrue(carries.test(new Point(23, 64, 0)), "under a gate");
        assertTrue(carries.test(new Point(40, 82, 40)), "under a pen's fence");
        assertTrue(carries.test(new Point(43, 82, 43)), "under its inside, which the pen's own support check also reads");
        assertTrue(carries.test(new Point(43, 82, 39)), "the approach before its gate");
        assertFalse(carries.test(new Point(47, 82, 40)), "beside the pen");
        assertFalse(carries.test(new Point(40, 81, 40)), "deeper than the pen's ground");
        assertFalse(supports.of("village-b").test(new Point(0, 63, 0)), "another village's plans");

        plan[0] = new VillagerVillagePlan("village-a", this.world, List.of(this.door(0, false), this.door(5, true)));
        final var again = supports.of("village-a");
        assertFalse(again.test(new Point(0, 63, 0)), "a replaced plan is read again");
        assertTrue(again.test(new Point(5, 63, 0)));
    }
}
