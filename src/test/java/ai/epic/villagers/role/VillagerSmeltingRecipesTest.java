package ai.epic.villagers.role;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerSmeltingRecipes}: glass comes from sand, smooth sandstone from
 * sandstone and charcoal from any log;
 * a coal smelts eight items and a log or plank one and a half, coal chosen first; and a smelter
 * with too little of every fuel has none.
 */
final class VillagerSmeltingRecipesTest {
    private static final ItemKey COAL = new ItemKey("minecraft:coal");
    private static final ItemKey OAK_LOG = new ItemKey("minecraft:oak_log");

    @Test
    void namesTheInputOfEachOutput() {
        assertEquals(List.of(new ItemKey("minecraft:sand"), new ItemKey("minecraft:red_sand")),
            VillagerSmeltingRecipes.recipe(new ItemKey("minecraft:glass")).orElseThrow().input());
        assertTrue(VillagerSmeltingRecipes.recipe(new ItemKey("minecraft:charcoal")).orElseThrow().input().contains(OAK_LOG));
        assertTrue(VillagerSmeltingRecipes.recipe(new ItemKey("minecraft:oak_planks")).isEmpty());
        assertEquals(List.of(new ItemKey("minecraft:clay")), VillagerSmeltingRecipes.recipe(new ItemKey("minecraft:terracotta")).orElseThrow().input());
        assertEquals(List.of(new ItemKey("minecraft:sandstone")),
            VillagerSmeltingRecipes.recipe(new ItemKey("minecraft:smooth_sandstone")).orElseThrow().input());
        // A fisherman's catch is cooked like meat (Minds, as director, 2026-11-14).
        assertEquals(List.of(new ItemKey("minecraft:cod")), VillagerSmeltingRecipes.recipe(new ItemKey("minecraft:cooked_cod")).orElseThrow().input());
        assertTrue(VillagerSmeltingRecipes.cookedFoods().contains(new ItemKey("minecraft:cooked_salmon")));
    }

    @Test
    void burnsCoalFirstAndCountsWoodAtOneAndAHalf() {
        assertEquals(2, VillagerSmeltingRecipes.needed(COAL, 9));
        assertEquals(6, VillagerSmeltingRecipes.needed(OAK_LOG, 9));
        assertEquals(new VillagerSmeltingRecipes.Fuel(COAL, 1), VillagerSmeltingRecipes.fuel(8, Map.of(COAL, 1, OAK_LOG, 9)).orElseThrow());
        assertEquals(new VillagerSmeltingRecipes.Fuel(OAK_LOG, 6), VillagerSmeltingRecipes.fuel(9, Map.of(COAL, 1, OAK_LOG, 9)).orElseThrow());
        assertTrue(VillagerSmeltingRecipes.fuel(9, Map.of(COAL, 1, OAK_LOG, 5)).isEmpty());
    }
}
