package ai.epic.villagers.role;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.RecipeKey;
import java.util.AbstractMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerCraftingRecipes}: the wooden tool is chosen until the crafter
 * carries stone; from nothing the crafter gathers the logs for the tool, its sticks and a table;
 * each step after follows from what it carries (planks, sticks, the table crafted, then placed,
 * then the tool at it). Selecting a sole craftable wish requires no inventory comparison, while
 * ranking alternative recipes and planning an actual craft use the current materials. An order that lacks string
 * makes it from wool when the wool for all of it is in the crafter's pockets or its village, by the recipe key the
 * host named, and gathers string as before when it is not.
 */
final class VillagerCraftingRecipesTest {
    private static final ItemKey WOODEN_PICKAXE = new ItemKey("minecraft:wooden_pickaxe");

    @Test
    void wheatAndHayAreEachTheOthersStorageConversionAndNothingElseIsOne() {
        var wheat = new ItemKey("minecraft:wheat");
        var hay = new ItemKey("minecraft:hay_block");
        assertEquals(Optional.of(hay), VillagerCraftingRecipes.storageConversionInput(wheat));
        assertEquals(Optional.of(wheat), VillagerCraftingRecipes.storageConversionInput(hay));
        assertEquals(Optional.empty(), VillagerCraftingRecipes.storageConversionInput(new ItemKey("minecraft:bread")));
        assertEquals(Optional.empty(), VillagerCraftingRecipes.storageConversionInput(WOODEN_PICKAXE));
        // The pair is what makes an order between crafters circular: each asks for the other and for nothing else.
        assertEquals(List.of(hay), assertInstanceOf(VillagerCraftingRecipes.Gather.class,
            VillagerCraftingRecipes.plan(wheat, 27, Map.of(), true)).missing().getFirst().accepted());
        assertEquals(List.of(wheat), assertInstanceOf(VillagerCraftingRecipes.Gather.class,
            VillagerCraftingRecipes.plan(hay, 3, Map.of(), true)).missing().getFirst().accepted());
    }

    @Test
    void unpacksRealHayForWheatAndBreadWithoutACompressionCycle() {
        var wheat = new ItemKey("minecraft:wheat");
        var hay = new ItemKey("minecraft:hay_block");
        var bread = new ItemKey("minecraft:bread");
        assertEquals(new VillagerCraftingRecipes.Craft(new ai.epic.core.api.inventory.RecipeKey("minecraft:wheat"), 1, false),
            VillagerCraftingRecipes.plan(bread, 3, Map.of(hay, 1), true));
        assertEquals(new VillagerCraftingRecipes.Craft(new ai.epic.core.api.inventory.RecipeKey("minecraft:wheat"), 1, false),
            VillagerCraftingRecipes.plan(wheat, 2, Map.of(hay, 1), false));
        var directWheat = assertInstanceOf(VillagerCraftingRecipes.Gather.class,
            VillagerCraftingRecipes.plan(wheat, 11, Map.of(wheat, 1), true));
        assertEquals(List.of(hay), directWheat.missing().getFirst().accepted());
        assertEquals(2, directWheat.missing().getFirst().missing());
        var breadNeed = assertInstanceOf(VillagerCraftingRecipes.Gather.class,
            VillagerCraftingRecipes.plan(bread, 1, Map.of(wheat, 1), true));
        assertEquals(List.of(wheat), breadNeed.missing().getFirst().accepted());
        assertEquals(2, breadNeed.missing().getFirst().missing());
        var shortage = assertInstanceOf(VillagerCraftingRecipes.Gather.class,
            VillagerCraftingRecipes.plan(hay, 1, Map.of(wheat, 8), true));
        assertEquals(List.of(wheat), shortage.missing().getFirst().accepted());
        assertEquals(1, shortage.missing().getFirst().missing());
    }

    @Test
    void aSoleCraftableTargetNeedsNoStockComparisonButItsOrderStillNeedsTheFullBill() {
        final ItemKey crossbow = new ItemKey("minecraft:crossbow");
        final ItemKey diamond = new ItemKey("minecraft:diamond");
        final Map<ItemKey, Integer> unread = new AbstractMap<>() {
            @Override
            public Set<Entry<ItemKey, Integer>> entrySet() {
                throw new AssertionError("Stock cannot change a sole makeable result");
            }
        };
        assertEquals(Optional.of(crossbow), VillagerCraftingRecipes.target(List.of(diamond, crossbow), unread));
        assertEquals(Optional.empty(), VillagerCraftingRecipes.target(List.of(diamond), unread));
        final var gather = assertInstanceOf(VillagerCraftingRecipes.Gather.class,
            VillagerCraftingRecipes.plan(crossbow, Map.of(), true));
        assertEquals(Map.of("logs", 1, "string", 2, "iron ingots", 2), gather.missing().stream()
            .collect(Collectors.toMap(VillagerCraftingRecipes.Material::name, VillagerCraftingRecipes.Material::missing)));
    }

    @Test
    void alternativeTargetsRecheckStockAndKeepTheSameRecursiveCraftAndStonePreference() {
        final ItemKey crossbow = new ItemKey("minecraft:crossbow");
        final ItemKey bread = new ItemKey("minecraft:bread");
        final ItemKey wheat = new ItemKey("minecraft:wheat");
        final List<ItemKey> options = List.of(crossbow, bread);
        final Map<ItemKey, Integer> carried = new HashMap<>(Map.of(wheat, 3));
        assertEquals(Optional.of(bread), VillagerCraftingRecipes.target(options, carried));
        assertEquals(Map.of(wheat, 3), carried);
        carried.put(new ItemKey("minecraft:spruce_log"), 1);
        carried.put(new ItemKey("minecraft:iron_ingot"), 2);
        carried.put(new ItemKey("minecraft:string"), 2);
        assertEquals(Optional.of(crossbow), VillagerCraftingRecipes.target(options, carried));
        assertInstanceOf(VillagerCraftingRecipes.Craft.class, VillagerCraftingRecipes.plan(crossbow, carried, true));
        carried.remove(new ItemKey("minecraft:iron_ingot"));
        assertEquals(Optional.of(bread), VillagerCraftingRecipes.target(options, carried));
        carried.clear();
        assertEquals(Optional.of(bread), VillagerCraftingRecipes.target(options, carried), "nothing ready: not what waits on iron");
        assertEquals(Optional.of(new ItemKey("minecraft:stone_pickaxe")), VillagerCraftingRecipes.target(
            VillagerWorkTool.PICKAXE.family(), Map.of(new ItemKey("minecraft:blackstone"), 3)));
    }

    @Test
    void aPickaxeToDigIronForIsNeverOneMadeOfIronWhileStoneServes() {
        // Live 2026-12-01 on the test server: "a miner needs a pickaxe of stone or better to dig for iron" became iron pickaxe
        // orders, which waited on the iron the miner was to dig.
        final List<ItemKey> stoneOrBetter = VillagerWorkTool.PICKAXE.family().stream()
            .filter(item -> !item.value().equals("minecraft:wooden_pickaxe")).toList();
        assertEquals(Optional.of(new ItemKey("minecraft:stone_pickaxe")), VillagerCraftingRecipes.target(stoneOrBetter, Map.of()));
        assertEquals(Optional.of(new ItemKey("minecraft:iron_pickaxe")), VillagerCraftingRecipes.target(stoneOrBetter,
            Map.of(new ItemKey("minecraft:iron_ingot"), 3, new ItemKey("minecraft:stick"), 2)), "iron in hand is used");
        assertEquals(Optional.of(new ItemKey("minecraft:wooden_pickaxe")),
            VillagerCraftingRecipes.target(VillagerWorkTool.PICKAXE.family(), Map.of()), "a first pickaxe is still wood");
        assertTrue(VillagerRecipeBook.madeFromIron(new ItemKey("minecraft:bucket")));
        assertFalse(VillagerRecipeBook.madeFromIron(new ItemKey("minecraft:stone_pickaxe")));
    }

    @Test
    void choosesWoodUntilTheCrafterCarriesStone() {
        final List<ItemKey> accepted = VillagerWorkTool.PICKAXE.family();
        assertEquals(Optional.of(WOODEN_PICKAXE), VillagerCraftingRecipes.target(accepted, Map.of()));
        assertEquals(Optional.of(new ItemKey("minecraft:stone_pickaxe")),
            VillagerCraftingRecipes.target(accepted, Map.of(new ItemKey("minecraft:cobblestone"), 3)));
        // Shears are a tool a crafter makes like any other since weavers shear ("Weavers shear too").
        assertEquals(Optional.of(new ItemKey("minecraft:shears")), VillagerCraftingRecipes.target(VillagerWorkTool.SHEARS.family(), Map.of()));
        assertEquals(Optional.empty(), VillagerCraftingRecipes.target(List.of(new ItemKey("minecraft:name_tag")), Map.of()));
    }

    @Test
    void walksFromLogsToTheToolAtTheTable() {
        final VillagerCraftingRecipes.Gather gather = assertInstanceOf(VillagerCraftingRecipes.Gather.class,
            VillagerCraftingRecipes.plan(WOODEN_PICKAXE, Map.of(), false));
        assertEquals(1, gather.missing().size());
        assertEquals("logs", gather.missing().getFirst().name());
        assertEquals(3, gather.missing().getFirst().missing(), "3 planks, 2 for sticks, 4 for a table: 9 planks, 3 logs");

        assertEquals(new VillagerCraftingRecipes.Craft(new RecipeKey("minecraft:spruce_planks"), 1, false),
            VillagerCraftingRecipes.plan(WOODEN_PICKAXE, Map.of(new ItemKey("minecraft:spruce_log"), 3), false));
        assertEquals(new VillagerCraftingRecipes.Craft(new RecipeKey("minecraft:stick"), 1, false),
            VillagerCraftingRecipes.plan(WOODEN_PICKAXE, Map.of(new ItemKey("minecraft:spruce_planks"), 12), false));
        assertEquals(new VillagerCraftingRecipes.Craft(new RecipeKey("minecraft:crafting_table"), 1, false),
            VillagerCraftingRecipes.plan(WOODEN_PICKAXE, Map.of(
                new ItemKey("minecraft:spruce_planks"), 10, new ItemKey("minecraft:stick"), 4), false));
        assertInstanceOf(VillagerCraftingRecipes.PlaceTable.class, VillagerCraftingRecipes.plan(WOODEN_PICKAXE, Map.of(
            new ItemKey("minecraft:spruce_planks"), 6, new ItemKey("minecraft:stick"), 4,
            VillagerCraftingRecipes.CRAFTING_TABLE, 1), false));
        assertEquals(new VillagerCraftingRecipes.Craft(new RecipeKey("minecraft:wooden_pickaxe"), 1, true),
            VillagerCraftingRecipes.plan(WOODEN_PICKAXE, Map.of(
                new ItemKey("minecraft:spruce_planks"), 3, new ItemKey("minecraft:stick"), 2), true));
        assertInstanceOf(VillagerCraftingRecipes.Done.class,
            VillagerCraftingRecipes.plan(WOODEN_PICKAXE, Map.of(WOODEN_PICKAXE, 1), true));
    }

    @Test
    void aSaddleIsThreeLeatherAndAnIronIngotAtTheTable() {
        final ItemKey saddle = new ItemKey("minecraft:saddle");
        final ItemKey leather = new ItemKey("minecraft:leather");
        final ItemKey iron = new ItemKey("minecraft:iron_ingot");
        final VillagerCraftingRecipes.Gather short1 = assertInstanceOf(VillagerCraftingRecipes.Gather.class,
            VillagerCraftingRecipes.plan(saddle, Map.of(leather, 2, iron, 1), true));
        assertEquals(1, short1.missing().size());
        assertEquals("leather", short1.missing().getFirst().name());
        assertEquals(1, short1.missing().getFirst().missing());
        assertEquals(new VillagerCraftingRecipes.Craft(new RecipeKey("minecraft:saddle"), 1, true),
            VillagerCraftingRecipes.plan(saddle, Map.of(leather, 3, iron, 1), true));
    }

    @Test
    void aGateWithTooFewSticksStillRequestsItsOwnWood() {
        for (String species : List.of("oak", "spruce")) {
            final var gate = new ItemKey("minecraft:" + species + "_fence_gate");
            final var log = new ItemKey("minecraft:" + species + "_log");
            final var stock = Map.of(new ItemKey("minecraft:stick"), 1);
            final var bill = assertInstanceOf(VillagerCraftingRecipes.Gather.class,
                VillagerCraftingRecipes.plan(gate, stock, true));
            assertEquals(1, bill.missing().size());
            assertEquals(1, bill.missing().getFirst().missing());
            assertTrue(bill.missing().getFirst().accepted().contains(log));
            assertFalse(bill.missing().getFirst().accepted().contains(new ItemKey("minecraft:birch_log")));
            assertEquals(new VillagerCraftingRecipes.Craft(new RecipeKey("minecraft:" + species + "_planks"), 1, false),
                VillagerCraftingRecipes.plan(gate, Map.of(new ItemKey("minecraft:stick"), 1, log, 1), true));
        }
    }

    @Test
    void aThingOfOneWoodWaitsOnThatWoodsLogAndNoOther() {
        // Live 2026-11-15, 09:14-09:44: Sandwall's crafter fetched oak and birch logs eleven times for a jungle button.
        final ItemKey button = new ItemKey("minecraft:jungle_button");
        final VillagerCraftingRecipes.Gather gather = assertInstanceOf(VillagerCraftingRecipes.Gather.class,
            VillagerCraftingRecipes.plan(button, Map.of(new ItemKey("minecraft:oak_log"), 2), true));
        assertEquals(1, gather.missing().size());
        assertEquals("jungle logs", gather.missing().getFirst().name());
        assertTrue(gather.missing().getFirst().accepted().contains(new ItemKey("minecraft:jungle_log")));
        assertTrue(!gather.missing().getFirst().accepted().contains(new ItemKey("minecraft:oak_log")), "oak makes no jungle planks");
        assertEquals(0, gather.missing().getFirst().held(), "the oak it carries counts for nothing");
    }

    @Test
    void aStoneToolWaitsForCobblestone() {
        final VillagerCraftingRecipes.Gather gather = assertInstanceOf(VillagerCraftingRecipes.Gather.class,
            VillagerCraftingRecipes.plan(new ItemKey("minecraft:stone_sword"), Map.of(
                new ItemKey("minecraft:oak_planks"), 4, new ItemKey("minecraft:cobblestone"), 1), true));
        assertEquals(1, gather.missing().size());
        assertEquals("cobblestone", gather.missing().getFirst().name());
        assertEquals(1, gather.missing().getFirst().missing());
        assertTrue(gather.missing().getFirst().accepted().contains(new ItemKey("minecraft:cobblestone")));
    }
    @Test
    void oneLeadKeepsTheWholeBatchAndLargerRequestsNeedRealStringAndATable() {
        final ItemKey lead = new ItemKey("minecraft:lead");
        final ItemKey string = new ItemKey("minecraft:string");
        final var missing = assertInstanceOf(VillagerCraftingRecipes.Gather.class,
            VillagerCraftingRecipes.plan(lead, Map.of(string, 4), true));
        assertEquals(java.util.List.of(string), missing.missing().getFirst().accepted());
        assertEquals(1, missing.missing().getFirst().missing());
        assertEquals(new VillagerCraftingRecipes.Craft(new RecipeKey("minecraft:lead"), 1, true),
            VillagerCraftingRecipes.plan(lead, Map.of(string, 5), true));
        assertEquals(new VillagerCraftingRecipes.Craft(new RecipeKey("minecraft:lead"), 2, true),
            VillagerCraftingRecipes.plan(lead, 3, Map.of(string, 10), true));
        final var withoutTable = assertInstanceOf(VillagerCraftingRecipes.Gather.class,
            VillagerCraftingRecipes.plan(lead, Map.of(string, 5), false));
        assertEquals(1, withoutTable.missing().size());
        assertEquals("logs", withoutTable.missing().getFirst().name(), "a table is made from real wood");
        assertInstanceOf(VillagerCraftingRecipes.PlaceTable.class,
            VillagerCraftingRecipes.plan(lead, Map.of(string, 5, VillagerCraftingRecipes.CRAFTING_TABLE, 1), false));
        assertInstanceOf(VillagerCraftingRecipes.Done.class,
            VillagerCraftingRecipes.plan(lead, 1, Map.of(lead, 2), true));
    }

    @Test
    void oneSpareStrawBedRequiresTheWholeNativeBatchWithoutLosingSurplus() {
        final ItemKey straw = new ItemKey("minecraft:straw_bed");
        final ItemKey hay = new ItemKey("minecraft:hay_block");
        final ItemKey wheat = new ItemKey("minecraft:wheat");
        final var missing = assertInstanceOf(VillagerCraftingRecipes.Gather.class,
            VillagerCraftingRecipes.plan(straw, Map.of(wheat, 26), true));
        assertEquals(1, missing.missing().getFirst().missing());
        assertEquals(new VillagerCraftingRecipes.Craft(new RecipeKey("minecraft:hay_block"), 3, true),
            VillagerCraftingRecipes.plan(straw, Map.of(wheat, 27), true));
        assertEquals(new VillagerCraftingRecipes.Craft(new RecipeKey("minecraft:straw_bed"), 1, true),
            VillagerCraftingRecipes.plan(straw, Map.of(hay, 3), true));
        assertInstanceOf(VillagerCraftingRecipes.Done.class, VillagerCraftingRecipes.plan(straw, Map.of(straw, 4), true));
    }

    @Test void cakeUsesNativeColoredEggsAndRealMilkSugarAndWheat() {
        final var cake=new ItemKey("minecraft:cake");
        for(String egg:List.of("egg","blue_egg","brown_egg")) {
            assertEquals(new VillagerCraftingRecipes.Craft(new RecipeKey("minecraft:cake"),1,true),
                VillagerCraftingRecipes.plan(cake,Map.of(new ItemKey("minecraft:milk_bucket"),3,
                    new ItemKey("minecraft:sugar"),2,new ItemKey("minecraft:"+egg),1,new ItemKey("minecraft:wheat"),3),true));
        }
        final var missing=assertInstanceOf(VillagerCraftingRecipes.Gather.class,VillagerCraftingRecipes.plan(cake,Map.of(new ItemKey("minecraft:bucket"),3),true));
        assertTrue(missing.missing().stream().anyMatch(input->input.accepted().contains(new ItemKey("minecraft:milk_bucket")) && input.missing()==3),"empty buckets are never inferred to contain milk");
    }

    @Test
    void aRodMakesItsStringFromWoolWhenTheWoolIsThereAndGathersStringWhenItIsNot() {
        // Live 2026-11-29 on the test server: 68 "Crafter Seth needs [2 string]" lines in a day and no rod made.
        // "Sheep's wool can be crafted into string".
        final ItemKey rod = new ItemKey("minecraft:fishing_rod");
        final ItemKey string = VillagerCraftingRecipes.STRING;
        final ItemKey sticks = new ItemKey("minecraft:stick");
        final ItemKey brown = new ItemKey("minecraft:brown_wool");
        final RecipeKey stringFromWool = VillagerCraftingRecipes.stringRecipe();
        assertEquals(new RecipeKey("epicai-villagers:string_from_wool"), stringFromWool, "the plugin's own key until the host names one");

        // Wool absent: string is gathered as before, with or without the caller that counts the village's wool.
        final var absent = assertInstanceOf(VillagerCraftingRecipes.Gather.class,
            VillagerCraftingRecipes.plan(rod, 1, Map.of(sticks, 3), true, () -> 0));
        assertEquals(List.of(List.of(string)), absent.missing().stream().map(VillagerCraftingRecipes.Material::accepted).toList());
        assertEquals(2, absent.missing().getFirst().missing());
        assertEquals(absent, VillagerCraftingRecipes.plan(rod, Map.of(sticks, 3), true));

        // Wool in the village: the string is planned from it, and the wool is what the crafter gathers.
        final var present = assertInstanceOf(VillagerCraftingRecipes.Gather.class,
            VillagerCraftingRecipes.plan(rod, 1, Map.of(sticks, 3), true, () -> 1));
        assertEquals(1, present.missing().size());
        assertEquals("wool", present.missing().getFirst().name());
        assertEquals(VillagerCraftingRecipes.WOOL, present.missing().getFirst().accepted(), "any colour serves");
        assertEquals(16, present.missing().getFirst().accepted().size());
        assertEquals(1, present.missing().getFirst().missing(), "one wool makes the rod's two string");

        // Only a pocket's worth: the crafter's own wool makes it, in its own grid, and nobody is asked how much the village has.
        final java.util.function.IntSupplier unasked = () -> {
            throw new AssertionError("the pockets' wool makes the string");
        };
        assertEquals(new VillagerCraftingRecipes.Craft(stringFromWool, 1, false),
            VillagerCraftingRecipes.plan(rod, 1, Map.of(sticks, 3, brown, 1), true, unasked));
        assertEquals(new VillagerCraftingRecipes.Craft(stringFromWool, 1, false),
            VillagerCraftingRecipes.plan(rod, Map.of(sticks, 3, brown, 1), true), "and so for a caller that counts no village wool");
        assertEquals(new VillagerCraftingRecipes.Craft(new RecipeKey("minecraft:fishing_rod"), 1, true),
            VillagerCraftingRecipes.plan(rod, Map.of(sticks, 3, string, 4), true), "then the rod, at the table");
        assertTrue(VillagerCraftingRecipes.canSupplyOne(rod, Map.of(sticks, 3, brown, 1)));
        assertFalse(VillagerCraftingRecipes.canSupplyOne(rod, Map.of(sticks, 3)));
    }

    @Test
    void stringIsPlannedFromWoolOnlyWhenTheWoolMakesAllOfItAndCarriesTheKeyTheHostNamed() {
        final ItemKey lead = new ItemKey("minecraft:lead");
        final ItemKey string = VillagerCraftingRecipes.STRING;
        final ItemKey white = new ItemKey("minecraft:white_wool");
        // A lead's five string take two wool. One wool anywhere leaves it short all the same, so string is gathered.
        final var short1 = assertInstanceOf(VillagerCraftingRecipes.Gather.class,
            VillagerCraftingRecipes.plan(lead, 1, Map.of(), true, () -> 1));
        assertEquals(List.of(string), short1.missing().getFirst().accepted());
        assertEquals(5, short1.missing().getFirst().missing());
        // One in the pockets and one in the village: the second is gathered.
        final var one = assertInstanceOf(VillagerCraftingRecipes.Gather.class,
            VillagerCraftingRecipes.plan(lead, 1, Map.of(white, 1), true, () -> 1));
        assertEquals(VillagerCraftingRecipes.WOOL, one.missing().getFirst().accepted());
        assertEquals(1, one.missing().getFirst().held());
        assertEquals(1, one.missing().getFirst().missing());
        // String already carried counts first: one string short of a lead is one wool.
        assertEquals(1, assertInstanceOf(VillagerCraftingRecipes.Gather.class,
            VillagerCraftingRecipes.plan(lead, 1, Map.of(string, 4), true, () -> 1)).missing().getFirst().missing());

        // An order for string itself has wool as its whole bill, and is crafted without a table.
        final var bill = assertInstanceOf(VillagerCraftingRecipes.Gather.class, VillagerCraftingRecipes.plan(string, 3, Map.of(), false));
        assertEquals(VillagerCraftingRecipes.WOOL, bill.missing().getFirst().accepted());
        assertEquals(1, bill.missing().getFirst().missing());
        final RecipeKey before = VillagerCraftingRecipes.stringRecipe();
        try {
            // A datapack's recipe, as the host names it at enable.
            VillagerCraftingRecipes.stringRecipe(new RecipeKey("wool_to_string:string"));
            assertEquals(new VillagerCraftingRecipes.Craft(new RecipeKey("wool_to_string:string"), 2, false),
                VillagerCraftingRecipes.plan(string, 5, Map.of(white, 1, new ItemKey("minecraft:pink_wool"), 1), false));
        } finally {
            VillagerCraftingRecipes.stringRecipe(before);
        }
    }

    @Test void sugarUsesTheRegisteredNativeRecipeKeyAndActualCane() {
        assertEquals(new VillagerCraftingRecipes.Craft(new RecipeKey("minecraft:sugar_from_sugar_cane"),2,false),
            VillagerCraftingRecipes.plan(new ItemKey("minecraft:sugar"),2,Map.of(new ItemKey("minecraft:sugar_cane"),2),true));
        final var missing=assertInstanceOf(VillagerCraftingRecipes.Gather.class,VillagerCraftingRecipes.plan(new ItemKey("minecraft:sugar"),Map.of(),true));
        assertEquals(List.of(new ItemKey("minecraft:sugar_cane")),missing.missing().getFirst().accepted());
    }

    @Test void aDyedHouseBlockIsMadeFromAPickedFlowerByItsVanillaRecipe() {
        // in the question dialog: dyes "Vanilla way", from picked flowers; red terracotta had no source.
        final ItemKey terracotta = new ItemKey("minecraft:terracotta"), poppy = new ItemKey("minecraft:poppy");
        final var gather = assertInstanceOf(VillagerCraftingRecipes.Gather.class,
            VillagerCraftingRecipes.plan(new ItemKey("minecraft:red_terracotta"), 8, Map.of(terracotta, 8), true));
        assertTrue(gather.missing().getFirst().accepted().contains(poppy), "it asks for a red flower: " + gather.missing());
        assertEquals(new VillagerCraftingRecipes.Craft(new RecipeKey("minecraft:red_dye_from_poppy"), 1, false),
            VillagerCraftingRecipes.plan(new ItemKey("minecraft:red_terracotta"), 8, Map.of(terracotta, 8, poppy, 1), true));
        assertEquals(new VillagerCraftingRecipes.Craft(new RecipeKey("minecraft:red_terracotta"), 1, true),
            VillagerCraftingRecipes.plan(new ItemKey("minecraft:red_terracotta"), 8,
                Map.of(terracotta, 8, new ItemKey("minecraft:red_dye"), 1), true));
        assertEquals(new VillagerCraftingRecipes.Craft(new RecipeKey("minecraft:dye_red_wool"), 1, false),
            VillagerCraftingRecipes.plan(new ItemKey("minecraft:red_wool"), 1,
                Map.of(new ItemKey("minecraft:white_wool"), 1, new ItemKey("minecraft:red_dye"), 1), true));
    }

    @Test void mossyCobblestoneUsesTheVanillaRecipeForTheMossItCarries() {
        // 2026-12-02: checked against the test server's 26.3 recipe files, minecraft:mossy_cobblestone is no recipe key.
        final ItemKey mossy = new ItemKey("minecraft:mossy_cobblestone"), cobble = new ItemKey("minecraft:cobblestone");
        assertEquals(new VillagerCraftingRecipes.Craft(new RecipeKey("minecraft:mossy_cobblestone_from_vine"), 2, false),
            VillagerCraftingRecipes.plan(mossy, 2, Map.of(cobble, 2, new ItemKey("minecraft:vine"), 2), true));
        assertEquals(new VillagerCraftingRecipes.Craft(new RecipeKey("minecraft:mossy_cobblestone_from_moss_block"), 1, false),
            VillagerCraftingRecipes.plan(mossy, 1, Map.of(cobble, 1, new ItemKey("minecraft:moss_block"), 1), true));
        assertEquals(new VillagerCraftingRecipes.Craft(new RecipeKey("minecraft:mossy_cobblestone_from_vine"), 1, false),
            VillagerCraftingRecipes.plan(mossy, 2, Map.of(cobble, 2, new ItemKey("minecraft:vine"), 1,
                new ItemKey("minecraft:moss_block"), 1), true), "a mixed stock crafts one recipe at a time");
    }

}
