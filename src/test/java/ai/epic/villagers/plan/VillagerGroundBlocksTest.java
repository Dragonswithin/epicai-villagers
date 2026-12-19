package ai.epic.villagers.plan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerGroundBlocks}: grown and worked ground is mended as dirt, any other
 * block as itself (stone as stone, not cobblestone), and a block no item places as nothing; and only
 * full natural ground shuts the side of a cell.
 */
final class VillagerGroundBlocksTest {
    @Test
    void groundThatGrowsFromDirtIsMendedAsDirtAndTheRestAsItself() {
        assertEquals(Optional.of("minecraft:dirt"), VillagerGroundBlocks.mendAs("minecraft:grass_block[snowy=false]"));
        assertEquals(Optional.of("minecraft:dirt"), VillagerGroundBlocks.mendAs("minecraft:dirt_path"));
        assertEquals(Optional.of("minecraft:dirt"), VillagerGroundBlocks.mendAs("minecraft:farmland[moisture=7]"));
        assertEquals(Optional.of("minecraft:dirt"), VillagerGroundBlocks.mendAs("minecraft:podzol[snowy=false]"));
        assertEquals(Optional.of("minecraft:stone"), VillagerGroundBlocks.mendAs("minecraft:stone"), "what stood there; cobblestone only stands in where nobody smelts");
        assertEquals(Optional.empty(), VillagerGroundBlocks.mendAs("minecraft:oak_log[axis=y]"), "what a person builds with is not mended");
        assertEquals(Optional.empty(), VillagerGroundBlocks.mendAs("minecraft:stone_bricks"));
        assertEquals(Optional.of("minecraft:gravel"), VillagerGroundBlocks.mendAs("minecraft:gravel"));
        assertEquals(Optional.of("minecraft:cobblestone"), VillagerGroundBlocks.standIn("minecraft:stone"));
        assertEquals(Optional.empty(), VillagerGroundBlocks.standIn("minecraft:dirt"));
        assertTrue(VillagerGroundBlocks.isStandIn("minecraft:cobblestone"));
        assertEquals(Optional.empty(), VillagerGroundBlocks.mendAs("minecraft:fire[age=3]"));
        assertTrue(VillagerGroundBlocks.asDirt("minecraft:farmland[moisture=0]"));
        assertFalse(VillagerGroundBlocks.asDirt("minecraft:dirt"));
    }

    @Test
    void onlyFullNaturalGroundShutsTheSideOfACell() {
        for (String full : new String[] {"minecraft:dirt", "minecraft:grass_block[snowy=false]", "minecraft:stone",
            "minecraft:cobblestone", "minecraft:sand", "minecraft:deepslate[axis=y]"}) {
            assertTrue(VillagerGroundBlocks.fullGround(full), full);
        }
        for (String open : new String[] {"minecraft:air", "minecraft:water[level=0]", "minecraft:dirt_path", "minecraft:farmland[moisture=7]",
            "minecraft:mud", "minecraft:oak_planks", "minecraft:oak_fence[east=false,north=false,south=false,waterlogged=false,west=false]",
            "minecraft:short_grass"}) {
            assertFalse(VillagerGroundBlocks.fullGround(open), open);
        }
    }
}
