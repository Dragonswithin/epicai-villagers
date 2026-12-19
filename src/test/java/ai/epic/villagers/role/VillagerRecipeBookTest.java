package ai.epic.villagers.role;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerRecipeBook}: a wood's stairs, doors and fences take its own planks
 * and make vanilla's counts at a table; sticks and beds take any planks, a bed its own wool; torches
 * and pressure plates fit the crafter's own grid; smelted items have no recipe here; and a guard's
 * bow, arrows, crossbow, shield and armour make vanilla's counts from vanilla's inputs. String is four from one wool
 * of any colour and shears two iron ingots, both in the crafter's own grid.
 */
final class VillagerRecipeBookTest {
    @Test
    void knowsVanillaBuildingRecipes() {
        final VillagerRecipeBook.Recipe stairs = VillagerRecipeBook.recipe(new ItemKey("minecraft:spruce_stairs")).orElseThrow();
        assertEquals(4, stairs.yield());
        assertTrue(stairs.table());
        assertEquals(6, stairs.ingredients().getFirst().count());
        assertEquals(new ItemKey("minecraft:spruce_planks"), stairs.ingredients().getFirst().accepted().getFirst());
        assertEquals(3, VillagerRecipeBook.recipe(new ItemKey("minecraft:oak_door")).orElseThrow().yield());
        assertEquals(2, VillagerRecipeBook.recipe(new ItemKey("minecraft:birch_fence")).orElseThrow().ingredients().size());
        assertEquals(9, VillagerRecipeBook.recipe(new ItemKey("minecraft:stick")).orElseThrow().ingredients().getFirst().accepted().size());
        final VillagerRecipeBook.Recipe bed = VillagerRecipeBook.recipe(new ItemKey("minecraft:red_bed")).orElseThrow();
        assertEquals(new ItemKey("minecraft:red_wool"), bed.ingredients().getFirst().accepted().getFirst());
        assertFalse(VillagerRecipeBook.recipe(new ItemKey("minecraft:torch")).orElseThrow().table());
        assertFalse(VillagerRecipeBook.recipe(new ItemKey("minecraft:oak_pressure_plate")).orElseThrow().table());
        assertEquals(6, VillagerRecipeBook.recipe(new ItemKey("minecraft:cobblestone_wall")).orElseThrow().yield());
        assertTrue(VillagerRecipeBook.recipe(new ItemKey("minecraft:glass")).isEmpty());
    }

    @Test
    void knowsAHousesOwnBlocksSoARepairCanBeMadeOfThem() {
        // "We need to add ways for the villagers to get the original blocks".
        final VillagerRecipeBook.Recipe cut = VillagerRecipeBook.recipe(new ItemKey("minecraft:cut_sandstone")).orElseThrow();
        assertEquals(4, cut.yield());
        assertEquals(new ItemKey("minecraft:sandstone"), cut.ingredients().getFirst().accepted().getFirst());
        assertEquals(16, VillagerRecipeBook.recipe(new ItemKey("minecraft:glass_pane")).orElseThrow().yield());
        assertEquals(java.util.List.of(1, 1), VillagerRecipeBook.recipe(new ItemKey("minecraft:mossy_cobblestone")).orElseThrow()
            .ingredients().stream().map(VillagerRecipeBook.Ingredient::count).toList());
        assertTrue(VillagerRecipeBook.recipe(new ItemKey("minecraft:smooth_sandstone_slab")).isPresent());
        assertTrue(VillagerRecipeBook.recipe(new ItemKey("minecraft:bricks")).isPresent());
    }

    @Test
    void knowsAGuardsGear() {
        final VillagerRecipeBook.Recipe bow = VillagerRecipeBook.recipe(new ItemKey("minecraft:bow")).orElseThrow();
        assertEquals(java.util.List.of(3, 3), bow.ingredients().stream().map(VillagerRecipeBook.Ingredient::count).toList());
        // A fisherman's rod: three sticks and two string ("teach villagers to fish").
        final VillagerRecipeBook.Recipe rod = VillagerRecipeBook.recipe(new ItemKey("minecraft:fishing_rod")).orElseThrow();
        assertEquals(java.util.List.of(3, 2), rod.ingredients().stream().map(VillagerRecipeBook.Ingredient::count).toList());
        assertEquals(4, VillagerRecipeBook.recipe(new ItemKey("minecraft:arrow")).orElseThrow().yield());
        assertEquals(4, VillagerRecipeBook.recipe(new ItemKey("minecraft:crossbow")).orElseThrow().ingredients().size());
        assertEquals(2, VillagerRecipeBook.recipe(new ItemKey("minecraft:tripwire_hook")).orElseThrow().yield());
        assertEquals(new ItemKey("minecraft:iron_ingot"),
            VillagerRecipeBook.recipe(new ItemKey("minecraft:shield")).orElseThrow().ingredients().getLast().accepted().getFirst());
        assertEquals(8, VillagerRecipeBook.recipe(new ItemKey("minecraft:leather_chestplate")).orElseThrow().ingredients().getFirst().count());
        assertEquals(4, VillagerRecipeBook.recipe(new ItemKey("minecraft:iron_boots")).orElseThrow().ingredients().getFirst().count());
        final var copper = new ItemKey("minecraft:copper_ingot");
        java.util.Map.of("helmet", 5, "chestplate", 8, "leggings", 7, "boots", 4).forEach((piece, amount) -> {
            final var recipe = VillagerRecipeBook.recipe(new ItemKey("minecraft:copper_" + piece)).orElseThrow();
            assertEquals(1, recipe.yield());
            assertTrue(recipe.table());
            assertEquals(java.util.List.of(new VillagerRecipeBook.Ingredient("copper ingots", java.util.List.of(copper), amount)),
                recipe.ingredients());
        });
    }
    @Test
    void copperPickaxeIsChosenWhenItsRealMaterialsAreReady() {
        final var copper = new ItemKey("minecraft:copper_ingot");
        final var sticks = new ItemKey("minecraft:stick");
        final var pickaxe = new ItemKey("minecraft:copper_pickaxe");
        final var recipe = VillagerRecipeBook.recipe(pickaxe).orElseThrow();
        assertEquals(java.util.List.of(3, 2), recipe.ingredients().stream().map(VillagerRecipeBook.Ingredient::count).toList());
        assertEquals(java.util.List.of(copper), recipe.ingredients().getFirst().accepted());
        final var planks = new ItemKey("minecraft:oak_planks");
        assertEquals(java.util.Optional.of(pickaxe), VillagerCraftingRecipes.target(
            VillagerWorkTool.PICKAXE.family(), java.util.Map.of(copper, 3, sticks, 2, planks, 3)));
        assertEquals(java.util.Optional.of(new ItemKey("minecraft:wooden_pickaxe")),
            VillagerCraftingRecipes.target(VillagerWorkTool.PICKAXE.family(), java.util.Map.of()));
    }

    @Test
    void stringIsFourFromOneWoolOfAnyColourAndShearsTwoIronIngotsBothWithoutATable() {
        // "Sheep's wool can be crafted into string"; the recipe is the Vanilla Tweaks one, any wool for 4.
        final VillagerRecipeBook.Recipe string = VillagerRecipeBook.recipe(new ItemKey("minecraft:string")).orElseThrow();
        assertEquals(4, string.yield());
        assertFalse(string.table(), "one ingredient fits the crafter's own grid");
        assertEquals(1, string.ingredients().size());
        assertEquals(1, string.ingredients().getFirst().count());
        assertEquals(VillagerRecipeBook.wool(), string.ingredients().getFirst().accepted());
        assertEquals(16, VillagerRecipeBook.wool().size());
        assertEquals(new ItemKey("minecraft:white_wool"), VillagerRecipeBook.wool().getFirst());
        assertTrue(VillagerRecipeBook.wool().contains(new ItemKey("minecraft:light_gray_wool")));
        assertTrue(VillagerRecipeBook.items().contains(new ItemKey("minecraft:string")));
        assertTrue(VillagerRecipeBook.recipe(new ItemKey("minecraft:white_wool")).isEmpty(), "wool is sheared, never made");
        // "Weavers shear too": "with shears it gets like any other tool".
        final VillagerRecipeBook.Recipe shears = VillagerRecipeBook.recipe(new ItemKey("minecraft:shears")).orElseThrow();
        assertEquals(1, shears.yield());
        assertFalse(shears.table());
        assertEquals(java.util.List.of(new VillagerRecipeBook.Ingredient("iron ingots", java.util.List.of(new ItemKey("minecraft:iron_ingot")), 2)),
            shears.ingredients());
    }

    @Test
    void nativeLeadsUseFiveStringAndProduceTwoAtATable() {
        final var lead = VillagerRecipeBook.recipe(new ItemKey("minecraft:lead")).orElseThrow();
        assertEquals(2, lead.yield());
        assertTrue(lead.table());
        assertEquals(1, lead.ingredients().size(), "native26.3 uses no slimeball");
        assertEquals(java.util.List.of(new ItemKey("minecraft:string")), lead.ingredients().getFirst().accepted());
        assertEquals(5, lead.ingredients().getFirst().count());
    }

    @Test
    void nativeStrawBedsConsumeThreeHayAndProduceAllFourOutputs() {
        final var hay = VillagerRecipeBook.recipe(new ItemKey("minecraft:hay_block")).orElseThrow();
        assertEquals(1, hay.yield());
        assertTrue(hay.table());
        assertEquals(java.util.List.of(new ItemKey("minecraft:wheat")), hay.ingredients().getFirst().accepted());
        assertEquals(9, hay.ingredients().getFirst().count());
        final var straw = VillagerRecipeBook.recipe(new ItemKey("minecraft:straw_bed")).orElseThrow();
        assertEquals(4, straw.yield());
        assertTrue(straw.table());
        assertEquals(java.util.List.of(new ItemKey("minecraft:hay_block")), straw.ingredients().getFirst().accepted());
        assertEquals(3, straw.ingredients().getFirst().count());
    }

}
