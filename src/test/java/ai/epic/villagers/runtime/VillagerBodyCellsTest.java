package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Tests {@link VillagerBodyCells}: crops, flowers, saplings and carpets are passed through and solid ground is not, and
 * a body's feet are lifted out of a partial floor it stands on and nowhere else.
 */
final class VillagerBodyCellsTest {
    @Test
    void cropsAndLowPlantsArePassedThroughAndGroundIsNot() {
        for (String block : new String[] {"minecraft:air", "minecraft:wheat", "minecraft:carrots", "minecraft:wildflowers",
            "minecraft:oak_sapling", "minecraft:red_carpet", "minecraft:short_grass"}) {
            assertTrue(VillagerBodyCells.passable(block), block);
        }
        for (String block : new String[] {"minecraft:farmland", "minecraft:dirt", "minecraft:oak_door", "minecraft:water",
            "minecraft:oak_leaves"}) {
            assertFalse(VillagerBodyCells.passable(block), block);
        }
    }

    @Test
    void feetAreLiftedOnlyOutOfAPartialFloor() {
        assertEquals(128, VillagerBodyCells.feetY(127, "minecraft:farmland"));
        assertEquals(65, VillagerBodyCells.feetY(64, "minecraft:dirt_path"));
        assertEquals(65, VillagerBodyCells.feetY(64, "minecraft:oak_slab"));
        assertEquals(64, VillagerBodyCells.feetY(64, "minecraft:air"));
        assertEquals(64, VillagerBodyCells.feetY(64, "minecraft:wheat"));
        assertEquals(64, VillagerBodyCells.feetY(64, "minecraft:oak_door"), "a doorway is the body's own cell");
    }
}
