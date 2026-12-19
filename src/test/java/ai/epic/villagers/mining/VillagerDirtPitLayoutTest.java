package ai.epic.villagers.mining;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerDirtPitLayout}: a pit is 25, 20 and 15 cells from the top down, in
 * digging order, each layer leaving one more row standing as a step; a block is in a pit from below
 * its floor to above its rim; and open country's blocks are told from what a person makes.
 */
final class VillagerDirtPitLayoutTest {
    @Test
    void aPitIsDugLayerByLayerWithASteppedSide() {
        final List<VillagerDirtPitLayout.Cell> cells = VillagerDirtPitLayout.cells(100, 64, 200);
        assertEquals(60, cells.size());
        assertEquals(60, VillagerDirtPitLayout.size());
        assertEquals(new VillagerDirtPitLayout.Cell(100, 64, 200, 0), cells.getFirst());
        assertEquals(new VillagerDirtPitLayout.Cell(101, 64, 200, 0), cells.get(1), "along x first");
        assertEquals(new VillagerDirtPitLayout.Cell(100, 64, 201, 0), cells.get(5), "then the next row of z");
        assertEquals(new VillagerDirtPitLayout.Cell(100, 63, 201, 1), cells.get(25), "the second layer leaves the first row as a step");
        assertEquals(new VillagerDirtPitLayout.Cell(100, 62, 202, 2), cells.get(45), "the third leaves two");
        assertEquals(new VillagerDirtPitLayout.Cell(104, 62, 204, 2), cells.getLast());
        assertTrue(cells.stream().noneMatch(cell -> cell.z() - 200 < cell.layer()), "every step row stands");
        assertEquals(0, VillagerDirtPitLayout.layerOf(24));
        assertEquals(1, VillagerDirtPitLayout.layerOf(25));
        assertEquals(2, VillagerDirtPitLayout.layerOf(59));
        assertEquals(VillagerDirtPitLayout.DEPTH, VillagerDirtPitLayout.layerOf(60));
    }

    @Test
    void aPitsSquareHoldsItsCellsAndNothingBesideIt() {
        assertTrue(VillagerDirtPitLayout.contains(100, 64, 200, 104, 62, 204));
        assertTrue(VillagerDirtPitLayout.contains(100, 64, 200, 100, 66, 200), "above the rim too");
        assertFalse(VillagerDirtPitLayout.contains(100, 64, 200, 105, 64, 200));
        assertFalse(VillagerDirtPitLayout.contains(100, 64, 200, 100, 60, 200));
    }

    @Test
    void openCountryIsToldFromWhatAPersonMakes() {
        for (String dug : List.of("minecraft:dirt", "minecraft:grass_block", "minecraft:podzol")) {
            assertTrue(VillagerDirtPitLayout.dirt(dug), dug);
            assertTrue(VillagerDirtPitLayout.natural(dug), dug);
        }
        assertFalse(VillagerDirtPitLayout.dirt("minecraft:stone"));
        for (String wild : List.of("minecraft:air", "minecraft:stone", "minecraft:oak_leaves", "minecraft:spruce_log",
            "minecraft:short_grass", "minecraft:iron_ore", "minecraft:red_tulip", "minecraft:brown_terracotta",
            // Every biome's wild growth and ground cover (the test server, 2026-11-14: Sandwall's site refused for dry grass).
            "minecraft:short_dry_grass", "minecraft:tall_dry_grass", "minecraft:dead_bush", "minecraft:cactus", "minecraft:cactus_flower",
            "minecraft:firefly_bush", "minecraft:bush", "minecraft:leaf_litter", "minecraft:wildflowers", "minecraft:pink_petals",
            "minecraft:sweet_berry_bush", "minecraft:moss_carpet", "minecraft:pale_moss_carpet", "minecraft:mangrove_roots",
            "minecraft:bamboo", "minecraft:azalea", "minecraft:ice", "minecraft:powder_snow", "minecraft:mushroom_stem",
            "minecraft:orange_terracotta", "minecraft:white_terracotta", "minecraft:light_gray_terracotta", "minecraft:oak_sapling")) {
            assertTrue(VillagerDirtPitLayout.natural(wild), wild);
        }
        for (String made : List.of("minecraft:oak_planks", "minecraft:cobblestone", "minecraft:glass", "minecraft:torch",
            "minecraft:oak_fence", "minecraft:chest", "minecraft:wheat", "minecraft:farmland", "minecraft:dirt_path",
            "minecraft:water", "minecraft:rail", "minecraft:white_glazed_terracotta")) {
            assertFalse(VillagerDirtPitLayout.natural(made), made);
        }
    }
}
