package ai.epic.villagers.plan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerPlanBlocks}: built blocks are recorded and ground, plants and air are
 * not; a bed's head is found; a block is gone when air, a fluid or fire holds its cell; and every
 * block but a door's upper half and a bed's head is placed by a repair itself.
 */
final class VillagerPlanBlocksTest {
    @Test
    void recordsBuiltBlocksOnly() {
        assertTrue(VillagerPlanBlocks.recorded("minecraft:oak_planks"));
        assertFalse(VillagerPlanBlocks.recorded("minecraft:straw_bed[facing=north,part=foot,occupied=false]"));
        assertFalse(VillagerPlanBlocks.bedHead("minecraft:straw_bed[facing=north,part=head,occupied=false]"));
        assertTrue(VillagerPlanBlocks.recorded("minecraft:dirt_path"));
        assertTrue(VillagerPlanBlocks.recorded("minecraft:cobblestone"));
        assertFalse(VillagerPlanBlocks.recorded("minecraft:grass_block[snowy=false]"));
        // Live 2026-11-29 on the test server and the test server: a bush and leaf litter in the wall line were not cleared.
        assertFalse(VillagerPlanBlocks.recorded("minecraft:bush"));
        assertFalse(VillagerPlanBlocks.recorded("minecraft:leaf_litter[facing=north,segment_amount=2]"));
        assertFalse(VillagerPlanBlocks.recorded("minecraft:wheat[age=7]"));
        assertFalse(VillagerPlanBlocks.recorded("minecraft:oak_leaves[distance=1,persistent=false,waterlogged=false]"));
        assertFalse(VillagerPlanBlocks.recorded("minecraft:air"));
        assertEquals("minecraft:oak_stairs", VillagerPlanBlocks.key("minecraft:oak_stairs[facing=east,half=bottom]"));
    }

    @Test
    void findsBedsGoneBlocksAndPlainPlacements() {
        assertTrue(VillagerPlanBlocks.bedHead("minecraft:white_bed[facing=north,occupied=false,part=head]"));
        assertFalse(VillagerPlanBlocks.bedHead("minecraft:white_bed[facing=north,occupied=false,part=foot]"));
        assertTrue(VillagerPlanBlocks.gone("minecraft:water[level=0]"));
        assertFalse(VillagerPlanBlocks.gone("minecraft:oak_planks"));
        assertTrue(VillagerPlanBlocks.placeableNow("minecraft:oak_planks"));
        assertTrue(VillagerPlanBlocks.placeableNow("minecraft:oak_fence[east=true,north=false,south=false,waterlogged=false,west=true]"));
        assertTrue(VillagerPlanBlocks.placeableNow("minecraft:oak_stairs[facing=east,half=bottom,shape=straight,waterlogged=false]"));
        assertTrue(VillagerPlanBlocks.placeableNow("minecraft:oak_door[facing=north,half=lower,hinge=left,open=false,powered=false]"));
        assertFalse(VillagerPlanBlocks.placeableNow("minecraft:oak_door[facing=north,half=upper,hinge=left,open=false,powered=false]"));
        assertFalse(VillagerPlanBlocks.placeableNow("minecraft:white_bed[facing=north,occupied=false,part=head]"));
    }
}
