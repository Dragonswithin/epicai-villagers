package ai.epic.villagers.mining;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerMineBlocks}: soil, stone and ores sort as dug, open or never dug;
 * ores need vanilla's pickaxe tiers and leave their raw drops; and the best carried pickaxe sets the
 * tier.
 */
final class VillagerMineBlocksTest {
    @Test
    void sortsBlocksAndNamesTheirDropsAndTiers() {
        assertEquals(VillagerMineBlocks.Kind.SOIL, VillagerMineBlocks.kind("minecraft:grass_block"));
        assertEquals(Optional.of(new ItemKey("minecraft:dirt")), VillagerMineBlocks.drop("minecraft:grass_block"));
        assertEquals(VillagerMineBlocks.Kind.STONE, VillagerMineBlocks.kind("minecraft:deepslate"));
        assertEquals(Optional.of(new ItemKey("minecraft:cobbled_deepslate")), VillagerMineBlocks.drop("minecraft:deepslate"));
        assertEquals(VillagerMineBlocks.Kind.ORE, VillagerMineBlocks.kind("minecraft:deepslate_copper_ore"));
        assertEquals(Optional.of(new ItemKey("minecraft:raw_copper")), VillagerMineBlocks.drop("minecraft:copper_ore"));
        assertEquals(1, VillagerMineBlocks.tier("minecraft:coal_ore"));
        assertEquals(2, VillagerMineBlocks.tier("minecraft:iron_ore"));
        assertEquals(3, VillagerMineBlocks.tier("minecraft:diamond_ore"));
        assertEquals(VillagerMineBlocks.Kind.OPEN, VillagerMineBlocks.kind("minecraft:cave_air"));
        assertEquals(VillagerMineBlocks.Kind.STOP, VillagerMineBlocks.kind("minecraft:chest"));
        assertEquals(VillagerMineBlocks.Kind.STOP, VillagerMineBlocks.kind("minecraft:bedrock"));
        assertTrue(VillagerMineBlocks.fluid("minecraft:lava"));
        assertTrue(VillagerMineBlocks.oreDrops().contains(new ItemKey("minecraft:emerald")));
        assertTrue(VillagerMineBlocks.drops().contains(new ItemKey("minecraft:cobblestone")));
    }

    @Test
    void theBestPickaxeCarriedSetsTheTier() {
        assertEquals(0, VillagerMineBlocks.pickaxeTier(Map.of(new ItemKey("minecraft:stone_axe"), 1)));
        assertEquals(1, VillagerMineBlocks.pickaxeTier(Map.of(new ItemKey("minecraft:wooden_pickaxe"), 1)));
        final int copper = VillagerMineBlocks.pickaxeTier(Map.of(new ItemKey("minecraft:copper_pickaxe"), 1));
        assertEquals(VillagerMineBlocks.tier("minecraft:iron_ore"), copper);
        assertTrue(copper < VillagerMineBlocks.tier("minecraft:gold_ore"));
        assertEquals(3, VillagerMineBlocks.pickaxeTier(Map.of(
            new ItemKey("minecraft:stone_pickaxe"), 1, new ItemKey("minecraft:iron_pickaxe"), 1)));
    }
}
