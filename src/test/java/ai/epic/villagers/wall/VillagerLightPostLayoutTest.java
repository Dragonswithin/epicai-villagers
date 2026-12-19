package ai.epic.villagers.wall;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerLightPostLayout}: candidates stand on an eight-block grid inside the
 * wall's margin; a post stands only on dry natural ground with no trunk, three fences and the light.
 */
final class VillagerLightPostLayoutTest {
    @Test
    void placesTheGridInsideTheWall() {
        final List<int[]> candidates = VillagerLightPostLayout.candidates(100, 200, 20.0D);
        assertTrue(candidates.stream().allMatch(cell -> Math.hypot(cell[0] - 100, cell[1] - 200) <= 16.0D));
        assertTrue(candidates.stream().allMatch(cell -> (cell[0] - 100) % 8 == 0 && (cell[1] - 200) % 8 == 0));
        assertEquals(13, candidates.size(), "the center and the twelve grid points within 16 blocks");
    }

    @Test
    void standsOnlyOnOpenNaturalGround() {
        final List<VillagerWallCells.Cell> cells = VillagerLightPostLayout.posts(List.of(
            new VillagerLightPostLayout.Ground(0, 0, 63, "minecraft:grass_block", true, false),
            new VillagerLightPostLayout.Ground(8, 0, 63, "minecraft:dirt_path", true, false),
            new VillagerLightPostLayout.Ground(16, 0, 63, "minecraft:grass_block", false, false),
            new VillagerLightPostLayout.Ground(24, 0, 63, "minecraft:dirt", true, true),
            new VillagerLightPostLayout.Ground(32, 0, 63, "minecraft:oak_planks", true, false)
        ), VillagerWallPalette.TAIGA, 10);
        assertEquals(List.of(
            new VillagerWallCells.Cell(0, 64, 0, "minecraft:spruce_fence", 10, false),
            new VillagerWallCells.Cell(0, 65, 0, "minecraft:spruce_fence", 10, false),
            new VillagerWallCells.Cell(0, 66, 0, "minecraft:spruce_fence", 10, false),
            new VillagerWallCells.Cell(0, 67, 0, "minecraft:lantern", 10, false)
        ), cells);
    }
}
