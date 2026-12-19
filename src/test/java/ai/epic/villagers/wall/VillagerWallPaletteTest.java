package ai.epic.villagers.wall;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerWallPalette}'s wood rule ("Any wood on hand"): a fence, fence gate
 * or planks of another wood is the same piece, while stone, lights and different pieces are not; a need lists the
 * piece in every wood, the palette's first; and a crafter is asked for the palette's wood while the village holds
 * it, otherwise for the wood whose logs and planks it holds most of.
 */
final class VillagerWallPaletteTest {
    @Test
    void aWoodenPieceOfAnotherWoodIsTheSamePieceAndNothingElseIs() {
        assertTrue(VillagerWallPalette.sameWoodenPiece("minecraft:oak_fence", "minecraft:acacia_fence"));
        assertTrue(VillagerWallPalette.sameWoodenPiece("minecraft:oak_fence", "minecraft:oak_fence"));
        assertTrue(VillagerWallPalette.sameWoodenPiece("minecraft:oak_fence_gate", "minecraft:dark_oak_fence_gate"));
        assertTrue(VillagerWallPalette.sameWoodenPiece("minecraft:spruce_planks", "minecraft:jungle_planks"));
        assertFalse(VillagerWallPalette.sameWoodenPiece("minecraft:oak_fence", "minecraft:oak_fence_gate"), "a gate is no fence");
        assertFalse(VillagerWallPalette.sameWoodenPiece("minecraft:oak_fence", "minecraft:nether_brick_fence"), "no wood a crafter works");
        assertFalse(VillagerWallPalette.sameWoodenPiece("minecraft:cobblestone", "minecraft:cobblestone"), "stone is only ever itself");
        assertFalse(VillagerWallPalette.sameWoodenPiece("minecraft:sandstone_wall", "minecraft:cobblestone_wall"));
        assertFalse(VillagerWallPalette.sameWoodenPiece("minecraft:torch", "minecraft:lantern"));
        assertFalse(VillagerWallPalette.sameWoodenPiece("minecraft:oak_fence", "minecraft:air"));
    }

    @Test
    void aNeedListsThePieceInEveryWoodThePalettesFirstAndStoneAlone() {
        final List<String> fences = VillagerWallPalette.inAnyWood("minecraft:spruce_fence");
        assertEquals("minecraft:spruce_fence", fences.getFirst());
        assertEquals(List.of("minecraft:spruce_fence", "minecraft:oak_fence", "minecraft:birch_fence", "minecraft:jungle_fence",
            "minecraft:acacia_fence", "minecraft:dark_oak_fence", "minecraft:mangrove_fence", "minecraft:cherry_fence",
            "minecraft:pale_oak_fence"), fences);
        assertTrue(VillagerWallPalette.inAnyWood("minecraft:birch_fence_gate").contains("minecraft:acacia_fence_gate"));
        assertEquals(List.of("minecraft:cobblestone"), VillagerWallPalette.inAnyWood("minecraft:cobblestone"));
        assertEquals(List.of("minecraft:sandstone_wall"), VillagerWallPalette.inAnyWood("minecraft:sandstone_wall"));
        assertEquals(List.of("minecraft:torch"), VillagerWallPalette.inAnyWood("minecraft:torch"));
    }

    @Test
    void aCrafterIsAskedForTheWoodTheVillageHolds() {
        // Live 2026-11-30 on the test server: Stonefield's oak fence orders were dropped beside chests of acacia and jungle logs.
        assertEquals("minecraft:acacia_fence", VillagerWallPalette.woodToAsk("minecraft:oak_fence",
            Map.of("minecraft:acacia_log", 9, "minecraft:jungle_log", 4, "minecraft:jungle_planks", 3, "minecraft:cobblestone", 64)),
            "the wood whose logs and planks it holds most of");
        assertEquals("minecraft:jungle_fence_gate", VillagerWallPalette.woodToAsk("minecraft:oak_fence_gate",
            Map.of("minecraft:acacia_log", 5, "minecraft:jungle_log", 4, "minecraft:jungle_planks", 3)), "logs and planks count together");
        assertEquals("minecraft:oak_fence", VillagerWallPalette.woodToAsk("minecraft:oak_fence",
            Map.of("minecraft:acacia_log", 9, "minecraft:oak_planks", 1)), "the palette's own wood while the village holds any of it");
        assertEquals("minecraft:oak_fence", VillagerWallPalette.woodToAsk("minecraft:oak_fence", Map.of("minecraft:cobblestone", 64)),
            "and when it holds no wood at all");
        assertEquals("minecraft:spruce_fence", VillagerWallPalette.woodToAsk("minecraft:oak_fence",
            Map.of("minecraft:birch_log", 2, "minecraft:spruce_log", 2)), "the commonest wood first among equals");
        assertEquals("minecraft:cobblestone", VillagerWallPalette.woodToAsk("minecraft:cobblestone", Map.of("minecraft:acacia_log", 9)),
            "stone is asked for as it is");
    }
}
