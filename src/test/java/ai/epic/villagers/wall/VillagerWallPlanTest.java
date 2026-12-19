package ai.epic.villagers.wall;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerWallPlan#encloses}: inside, on and outside a square ring of columns. */
final class VillagerWallPlanTest {
    @Test
    void enclosesWhatTheRingSurroundsAndItsOwnColumns() {
        final List<VillagerWallPlan.Column> ring = new ArrayList<>();
        for (int x = 0; x < 10; x++) {
            ring.add(column(x, 0));
        }
        for (int z = 0; z < 10; z++) {
            ring.add(column(10, z));
        }
        for (int x = 10; x > 0; x--) {
            ring.add(column(x, 10));
        }
        for (int z = 10; z > 0; z--) {
            ring.add(column(0, z));
        }
        final VillagerWallPlan plan = new VillagerWallPlan(VillagerWallShape.values()[0], VillagerWallPalette.PLAINS, ring);

        assertTrue(plan.encloses(5, 5));
        assertTrue(plan.encloses(10, 4), "a wall column counts as inside");
        assertFalse(plan.encloses(15, 5));
        assertFalse(plan.encloses(-3, 12));
    }

    private static VillagerWallPlan.Column column(final int x, final int z) {
        return new VillagerWallPlan.Column(x, z, 64, VillagerWallPlan.Kind.WALL, false, 0);
    }
}
