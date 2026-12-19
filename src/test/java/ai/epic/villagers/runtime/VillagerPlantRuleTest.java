package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import java.util.List;
import java.util.Optional;
import java.util.function.BiPredicate;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link VillagerPlantRule}: a sapling on natural soil, a seed on farmland, air above, inside the height band and
 * the village's range, never on a path or a place the village keeps clear; and whose item it is.
 */
final class VillagerPlantRuleTest {
    private static final ItemKey OAK_SAPLING = new ItemKey("minecraft:oak_sapling");
    private static final ItemKey WHEAT_SEEDS = new ItemKey("minecraft:wheat_seeds");
    private static final BiPredicate<Integer, Integer> NOTHING = (x, z) -> false;

    @Test
    void aSaplingOnNaturalSoilAndASeedOnFarmlandWithAirAbove() {
        assertTrue(place(OAK_SAPLING, pointed(20, 63, 0, "minecraft:grass_block", "minecraft:air"), NOTHING).isEmpty());
        assertEquals(VillagerPlantRule.PLACE_UNSUITABLE, code(OAK_SAPLING, pointed(20, 63, 0, "minecraft:dirt_path", "minecraft:air"), NOTHING),
            "never on a path");
        // Minds, as director, 2026-11-15: what a planting replaces in the game is no obstacle; a flower someone planted is.
        assertTrue(place(OAK_SAPLING, pointed(20, 63, 0, "minecraft:grass_block", "minecraft:short_grass"), NOTHING).isEmpty(),
            "short grass gives way as it does to a player's planting");
        assertTrue(place(OAK_SAPLING, pointed(20, 63, 0, "minecraft:grass_block", "minecraft:snow"), NOTHING).isEmpty());
        final VillagerRequestPolicy.Refusal flower = place(OAK_SAPLING, pointed(20, 63, 0, "minecraft:grass_block", "minecraft:poppy"),
            NOTHING).orElseThrow();
        assertEquals(VillagerPlantRule.PLACE_UNSUITABLE, flower.code());
        assertTrue(flower.message().contains("minecraft:poppy") && flower.message().contains("never a crop, a sapling or a flower"),
            "its words say why: " + flower.message());
        assertTrue(place(WHEAT_SEEDS, pointed(20, 63, 0, "minecraft:farmland", "minecraft:air"), NOTHING).isEmpty());
        assertEquals(VillagerPlantRule.PLACE_UNSUITABLE, code(WHEAT_SEEDS, pointed(20, 63, 0, "minecraft:grass_block", "minecraft:air"), NOTHING));
        assertEquals(VillagerPlantRule.NOT_PLANTABLE, code(new ItemKey("minecraft:stone"), pointed(20, 63, 0, "minecraft:dirt", "minecraft:air"),
            NOTHING));
        assertEquals(VillagerPlantRule.NO_PLACE, VillagerPlantRule.place(OAK_SAPLING, Optional.empty(), 8.0D, 64.0D, 0.0D, NOTHING)
            .orElseThrow().code());
    }

    @Test
    void itKeepsToTheBandTheRangeAndWhatTheVillageKeepsClear() {
        assertEquals(VillagerPlantRule.PLACE_OUT_OF_REACH, code(OAK_SAPLING, pointed(20, 80, 0, "minecraft:dirt", "minecraft:air"), NOTHING));
        assertEquals(VillagerPlantRule.PLACE_OUT_OF_REACH, code(OAK_SAPLING, pointed(120, 63, 0, "minecraft:dirt", "minecraft:air"), NOTHING));
        assertEquals(VillagerPlantRule.PLACE_KEPT_CLEAR, code(OAK_SAPLING, pointed(20, 63, 0, "minecraft:dirt", "minecraft:air"),
            (x, z) -> x == 20 && z == 0));
    }

    @Test
    void theItemIsThePlayersOwnOnlyWhenItGivesExactlyOne() {
        assertTrue(VillagerPlantRule.playersOwn(OAK_SAPLING, List.of(new ExchangeLine(OAK_SAPLING, 1))));
        assertFalse(VillagerPlantRule.playersOwn(OAK_SAPLING, List.of(new ExchangeLine(OAK_SAPLING, 2))));
        assertFalse(VillagerPlantRule.playersOwn(OAK_SAPLING, List.of(new ExchangeLine(new ItemKey("minecraft:emerald"), 1))));
    }

    private static Optional<VillagerRequestPolicy.Refusal> place(final ItemKey item, final VillagerPlantRule.Pointed at,
        final BiPredicate<Integer, Integer> keptClear) {
        return VillagerPlantRule.place(item, Optional.of(at), 8.0D, 64.0D, 0.0D, keptClear);
    }

    private static String code(final ItemKey item, final VillagerPlantRule.Pointed at, final BiPredicate<Integer, Integer> keptClear) {
        return place(item, at, keptClear).orElseThrow().code();
    }

    private static VillagerPlantRule.Pointed pointed(final int x, final int y, final int z, final String block, final String above) {
        return new VillagerPlantRule.Pointed(x, y, z, block, above);
    }
}
