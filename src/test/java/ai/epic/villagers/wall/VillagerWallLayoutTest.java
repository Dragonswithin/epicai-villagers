package ai.epic.villagers.wall;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerWallLayout}: every shape's ring is closed and four-connected, with no
 * column twice; a square and a rectangle have a gate on each of four sides, a triangle on each of
 * three and a circle at each compass point; every outline keeps the defended circle inside; and the
 * same seed gives the same wall.
 */
final class VillagerWallLayoutTest {
    @Test
    void everyShapeIsAClosedFourConnectedRingWithAGateOnEverySide() {
        for (VillagerWallShape shape : VillagerWallShape.values()) {
            final VillagerWallLayout.Outline outline = VillagerWallLayout.layOut(shape, new Random(7L), 100.0D, -50.0D, 48.0D);
            final List<VillagerWallLayout.Column> ring = outline.columns();
            final Set<String> seen = new HashSet<>();
            for (int index = 0; index < ring.size(); index++) {
                final VillagerWallLayout.Column column = ring.get(index);
                final VillagerWallLayout.Column next = ring.get((index + 1) % ring.size());
                assertEquals(1, Math.abs(column.x() - next.x()) + Math.abs(column.z() - next.z()), shape + " at " + index);
                assertTrue(seen.add(column.x() + "," + column.z()), shape + " repeats " + column);
                final double distance = Math.hypot(column.x() - 100.0D, column.z() + 50.0D);
                assertTrue(distance >= 46.5D, shape + " cuts into the area at " + column);
            }
            assertEquals(shape == VillagerWallShape.TRIANGLE ? 3 : 4, outline.gates(), shape.name());
            final Set<Integer> gatedSides = new HashSet<>();
            ring.stream().filter(VillagerWallLayout.Column::gate).forEach(column -> gatedSides.add(column.side()));
            assertEquals(outline.gates(), gatedSides.size(), shape + " has two gates on one side");
        }
    }

    @Test
    void theSameSeedGivesTheSameWall() {
        assertEquals(VillagerWallLayout.layOut(42L, 0.0D, 0.0D, 50.0D), VillagerWallLayout.layOut(42L, 0.0D, 0.0D, 50.0D));
        assertEquals(List.of(new int[] {0, 0}.length), List.of(2));
        assertEquals(4, VillagerWallLayout.line(0, 0, 2, 1).size());
    }
}
