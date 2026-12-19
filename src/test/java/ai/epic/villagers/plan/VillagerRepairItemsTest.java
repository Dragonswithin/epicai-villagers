package ai.epic.villagers.plan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerRepairItems}: blocks map to their item or standing form, a path to
 * dirt and fire to none; a double slab and named counts take that many items; states a player does not choose are
 * dropped; and a door's lower half and a bed's foot are two-cell placements.
 */
final class VillagerRepairItemsTest {
    @Test
    void mapsBlocksToItemsCountsAndStates() {
        assertEquals(Optional.of(new ItemKey("minecraft:oak_planks")), VillagerRepairItems.item("minecraft:oak_planks"));
        assertEquals(Optional.of(new ItemKey("minecraft:torch")), VillagerRepairItems.item("minecraft:wall_torch[facing=east]"));
        assertEquals(Optional.of(new ItemKey("minecraft:spruce_sign")), VillagerRepairItems.item("minecraft:spruce_wall_sign[facing=north,waterlogged=false]"));
        assertEquals(Optional.of(new ItemKey("minecraft:dirt")), VillagerRepairItems.item("minecraft:dirt_path"));
        assertEquals("minecraft:dirt", VillagerRepairItems.placedState("minecraft:dirt_path"));
        assertEquals(Optional.empty(), VillagerRepairItems.item("minecraft:fire[age=0]"));
        assertEquals(2, VillagerRepairItems.count("minecraft:oak_slab[type=double,waterlogged=false]"));
        assertEquals(3, VillagerRepairItems.count("minecraft:candle[candles=3,lit=false,waterlogged=false]"));
        assertEquals(1, VillagerRepairItems.count("minecraft:oak_stairs[facing=east,half=bottom,shape=straight,waterlogged=false]"));
        assertEquals("minecraft:oak_door[facing=north,half=lower,hinge=left]",
            VillagerRepairItems.placedState("minecraft:oak_door[facing=north,half=lower,hinge=left,open=true,powered=false]"));
        assertEquals("minecraft:lantern[hanging=true]", VillagerRepairItems.placedState("minecraft:lantern[hanging=true,waterlogged=false]"));
        assertEquals("minecraft:cobblestone", VillagerRepairItems.placedState("minecraft:cobblestone"));
        assertTrue(VillagerRepairItems.twoCell("minecraft:oak_door[facing=north,half=lower,hinge=left,open=false,powered=false]"));
        assertTrue(VillagerRepairItems.twoCell("minecraft:red_bed[facing=east,occupied=false,part=foot]"));
        assertFalse(VillagerRepairItems.twoCell("minecraft:oak_stairs[facing=east,half=bottom,shape=straight,waterlogged=false]"));
    }
}
