package ai.epic.villagers.farm;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerFarmLayout}: plots alternate small and large, every cell is laid out
 * once in frame, water, farmland order, every farmland cell is within four blocks of water, and the
 * frame block follows the village type; a berry row is nine bush cells; and a plot at water has one
 * mouth in the middle of the edge its water lies off, a dug channel of six behind it that running
 * water reaches, every farmland cell within four blocks of that channel, and the mouth last.
 */
final class VillagerFarmLayoutTest {
    @Test
    void singleFrameMembershipMatchesEveryRecordedLayoutIncludingInletMouths() {
        for (var size : VillagerFarmLayout.Size.values()) {
            final var cells = VillagerFarmLayout.cells(-13, -7, size);
            for (var cell : cells) {
                assertEquals(cell.role() == VillagerFarmLayout.Role.FRAME,
                    VillagerFarmLayout.isFrame(size, cell.x() + 13, cell.z() + 7));
            }
            assertEquals(false, VillagerFarmLayout.isFrame(size, -1, 0));
            assertEquals(false, VillagerFarmLayout.isFrame(size, size.width(), 0));
            assertEquals(false, VillagerFarmLayout.isFrame(size, 0, size.depth()));
        }
    }

    @Test
    void alternatesSizes() {
        assertEquals(VillagerFarmLayout.Size.SMALL, VillagerFarmLayout.size(0));
        assertEquals(VillagerFarmLayout.Size.LARGE, VillagerFarmLayout.size(1));
        assertEquals(VillagerFarmLayout.Size.SMALL, VillagerFarmLayout.size(2));
    }

    @Test
    void laysEveryCellOutOnceFrameFirstWithFarmlandNearWater() {
        for (VillagerFarmLayout.Size size : List.of(VillagerFarmLayout.Size.SMALL, VillagerFarmLayout.Size.LARGE)) {
            final List<VillagerFarmLayout.Cell> cells = VillagerFarmLayout.cells(10, -20, size);
            assertEquals(size.width() * size.depth(), cells.stream().map(cell -> cell.x() + "," + cell.z()).distinct().count());
            assertEquals(2 * (size.width() + size.depth()) - 4,
                cells.stream().filter(cell -> cell.role() == VillagerFarmLayout.Role.FRAME).count());
            int lastRole = 0;
            for (VillagerFarmLayout.Cell cell : cells) {
                assertEquals(true, cell.role().ordinal() >= lastRole);
                lastRole = cell.role().ordinal();
            }
            final List<VillagerFarmLayout.Cell> water = cells.stream().filter(cell -> cell.role() == VillagerFarmLayout.Role.WATER).toList();
            cells.stream().filter(cell -> cell.role() == VillagerFarmLayout.Role.SOIL).forEach(soil -> assertEquals(true,
                water.stream().anyMatch(source -> Math.abs(source.x() - soil.x()) <= 4 && Math.abs(source.z() - soil.z()) <= 4)));
        }
    }

    @Test
    void laysAPlotAtWaterOutWithItsMouthTowardsTheWaterAndLast() {
        for (VillagerFarmLayout.Size size : VillagerFarmLayout.Size.values()) {
            if (!size.inlet()) {
                continue;
            }
            final List<VillagerFarmLayout.Cell> cells = VillagerFarmLayout.cells(10, -20, size);
            assertEquals(81, cells.stream().map(cell -> cell.x() + "," + cell.z()).distinct().count());
            assertEquals(31, cells.stream().filter(cell -> cell.role() == VillagerFarmLayout.Role.FRAME).count());
            assertEquals(0, cells.stream().filter(cell -> cell.role() == VillagerFarmLayout.Role.WATER).count(), "nothing is poured");
            final VillagerFarmLayout.Cell mouth = cells.getLast();
            assertEquals(VillagerFarmLayout.Role.MOUTH, mouth.role());
            final int[] water = VillagerFarmLayout.waterBeside(10, -20, size);
            assertEquals(1, Math.abs(water[0] - mouth.x()) + Math.abs(water[1] - mouth.z()), "the water lies right beside the mouth");
            assertEquals(true, water[0] < 10 || water[0] > 18 || water[1] < -20 || water[1] > -12, "and outside the plot");
            final List<VillagerFarmLayout.Cell> channel = cells.stream().filter(cell -> cell.role() == VillagerFarmLayout.Role.FLOW).toList();
            assertEquals(VillagerFarmLayout.FLOW_CELLS, channel.size());
            // Running water reaches seven blocks from its source: every channel cell lies within that of the water.
            channel.forEach(cell -> assertEquals(true, Math.abs(cell.x() - water[0]) + Math.abs(cell.z() - water[1]) <= 7));
            assertEquals(43, cells.stream().filter(cell -> cell.role() == VillagerFarmLayout.Role.SOIL).count());
            cells.stream().filter(cell -> cell.role() == VillagerFarmLayout.Role.SOIL).forEach(soil -> assertEquals(true,
                channel.stream().anyMatch(wet -> Math.abs(wet.x() - soil.x()) <= 4 && Math.abs(wet.z() - soil.z()) <= 4)));
        }
        assertEquals(VillagerFarmLayout.Role.MOUTH, VillagerFarmLayout.cells(0, 0, VillagerFarmLayout.Size.INLET_NORTH).stream()
            .filter(cell -> cell.x() == 4 && cell.z() == 0).findFirst().orElseThrow().role());
        assertEquals(VillagerFarmLayout.Role.MOUTH, VillagerFarmLayout.cells(0, 0, VillagerFarmLayout.Size.INLET_EAST).stream()
            .filter(cell -> cell.x() == 8 && cell.z() == 4).findFirst().orElseThrow().role());
    }

    @Test
    void laysABerryRowOutAsBushesOnly() {
        final List<VillagerFarmLayout.Cell> row = VillagerFarmLayout.cells(0, 5, VillagerFarmLayout.Size.ROW);
        assertEquals(9, row.size());
        assertEquals(true, row.stream().allMatch(cell -> cell.role() == VillagerFarmLayout.Role.BUSH && cell.z() == 5));
    }

    @Test
    void matchesTheFrameToTheVillageType() {
        assertEquals("minecraft:sandstone", VillagerFarmLayout.frameBlock("minecraft:desert"));
        assertEquals("minecraft:acacia_log", VillagerFarmLayout.frameBlock("minecraft:savanna"));
        assertEquals("minecraft:spruce_log", VillagerFarmLayout.frameBlock("minecraft:snowy_taiga"));
        assertEquals("minecraft:oak_log", VillagerFarmLayout.frameBlock("minecraft:plains"));
        assertEquals("minecraft:oak_log", VillagerFarmLayout.frameBlock(null));
    }
}
