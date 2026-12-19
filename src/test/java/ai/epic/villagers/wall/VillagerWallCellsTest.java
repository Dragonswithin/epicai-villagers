package ai.epic.villagers.wall;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerWallCells}: a wall column is its fill, two base blocks, the top and
 * its light, bottom up; a gate faces across the wall with a cleared opening under the top; and a
 * skipped column has no cells.
 */
final class VillagerWallCellsTest {
    private static final VillagerWallPalette PALETTE = VillagerWallPalette.PLAINS;

    @Test
    void laysColumnsOutBottomUp() {
        final VillagerWallPlan plan = new VillagerWallPlan(VillagerWallShape.values()[0], PALETTE, List.of(
            new VillagerWallPlan.Column(0, 0, 64, VillagerWallPlan.Kind.WALL, true, 1),
            new VillagerWallPlan.Column(1, 0, 64, VillagerWallPlan.Kind.GATE, false, 0),
            new VillagerWallPlan.Column(2, 0, 64, VillagerWallPlan.Kind.SKIPPED, false, 0)
        ));
        final List<VillagerWallCells.Cell> cells = VillagerWallCells.cells(plan);
        assertEquals(List.of(
            new VillagerWallCells.Cell(0, 63, 0, PALETTE.base(), 0, false),
            new VillagerWallCells.Cell(0, 64, 0, PALETTE.base(), 0, false),
            new VillagerWallCells.Cell(0, 65, 0, PALETTE.base(), 0, false),
            new VillagerWallCells.Cell(0, 66, 0, PALETTE.top(), 0, false),
            new VillagerWallCells.Cell(0, 67, 0, PALETTE.light(), 0, false),
            new VillagerWallCells.Cell(1, 64, 0, PALETTE.gate() + "[facing=north]", 1, false),
            new VillagerWallCells.Cell(1, 65, 0, VillagerWallCells.OPENING, 1, true),
            new VillagerWallCells.Cell(1, 66, 0, PALETTE.top(), 1, false)
        ), cells);
        assertTrue(cells.stream().noneMatch(cell -> cell.column() == 2), "a skipped column below a cliff");
    }

    @Test
    void aGateFacesAcrossTheWall() {
        final List<VillagerWallPlan.Column> alongZ = List.of(
            new VillagerWallPlan.Column(0, 0, 64, VillagerWallPlan.Kind.WALL, false, 0),
            new VillagerWallPlan.Column(0, 1, 64, VillagerWallPlan.Kind.GATE, false, 0),
            new VillagerWallPlan.Column(0, 2, 64, VillagerWallPlan.Kind.WALL, false, 0)
        );
        assertEquals("east", VillagerWallCells.gateFacing(alongZ, 1));
    }
}
