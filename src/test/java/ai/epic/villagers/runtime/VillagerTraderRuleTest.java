package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.plan.VillagerGroundBlocks;
import ai.epic.villagers.economy.VillagerStorageCaps;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerTraderRule}: who is a trader; a trip is refused at night, beyond
 * 600 blocks, after the morning, or when out, a minute there and back do not end before dusk; the
 * stay is cut to leave in time; a trader takes each item's surplus over the village's floor, a stack
 * at most, the largest first, nine kinds at most; it looks for what a need takes and nobody at home
 * can make; and the nearest free village within reach is the host.
 */
final class VillagerTraderRuleTest {
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    private static final ItemKey LOG = new ItemKey("minecraft:oak_log");

    @Test
    void merchantsAndTradersTravel() {
        assertTrue(VillagerTraderRule.trader("merchant"));
        assertTrue(VillagerTraderRule.trader("trader"));
        assertFalse(VillagerTraderRule.trader("farmer"));
    }

    @Test
    void aTripMustFitIntoTheDay() {
        assertEquals(4_500L, VillagerTraderRule.travelTicks(450.0D));
        assertEquals(Optional.empty(), VillagerTraderRule.refusal(1_000L, 400.0D, true));
        assertEquals(Optional.of("too_late"), VillagerTraderRule.refusal(1_000L, 450.0D, true),
            "the plan keeps 600 ticks at home before dusk for the chest");
        // Setting out leaves room for the loading; once loaded, a slow walk to the chest only shortens the stay.
        assertEquals(Optional.of("too_late"), VillagerTraderRule.refusal(1_020L, 468.0D, false), "no room left to load at 468 blocks");
        assertEquals(Optional.empty(), VillagerTraderRule.refusal(200L, 468.0D, false));
        assertFalse(VillagerTraderRule.tooLateForTheRoad(1_460L, 468.0D), "loaded 20 ticks past the plan, it still goes");
        assertTrue(VillagerTraderRule.tooLateForTheRoad(2_500L, 468.0D));
        assertTrue(VillagerTraderRule.tooLateForTheRoad(12_500L, 100.0D), "never at night");
        assertEquals(Optional.of("night"), VillagerTraderRule.refusal(13_000L, 450.0D, true));
        // Beyond 600 blocks only the trader's nearest village is planned (VillagerTraderPlanner), on a road not bound to one
        // day: it sets out at the hour that brings it there by day, loading included.
        assertFalse(VillagerTraderRule.longRoad(600.0D));
        assertTrue(VillagerTraderRule.longRoad(601.0D));
        assertEquals(Optional.empty(), VillagerTraderRule.refusal(1_000L, 2_718.0D, true), "1,000 + 600 + 27,180 is 4,780 the next day");
        assertEquals(Optional.of("not_the_hour"), VillagerTraderRule.refusal(6_000L, 2_718.0D, true), "it would arrive at 9,780, too late");
        assertEquals(Optional.empty(), VillagerTraderRule.refusal(21_000L, 2_718.0D, true), "it may set out by night to arrive by day");
        assertEquals(Optional.of("too_late"), VillagerTraderRule.refusal(6_000L, 100.0D, true), "the morning is over");
        assertEquals(Optional.empty(), VillagerTraderRule.refusal(6_000L, 100.0D, false), "an operator's send ignores the morning");
        assertEquals(Optional.of("too_late"), VillagerTraderRule.refusal(2_000L, 450.0D, true),
            "2,000 + 4,500 out + 1,200 there + 4,500 back ends after dusk");
        assertEquals(Optional.of("too_late"), VillagerTraderRule.refusal(0L, 600.0D, true), "600 blocks never fit with a stay");
    }

    @Test
    void theStayIsCutSoItIsHomeBeforeDusk() {
        assertEquals(6_900L, VillagerTraderRule.leaveHostBy(450.0D), "dusk, less the way home and the time to unload");
        assertEquals(1_400L, VillagerTraderRule.stayTicks(5_500L, 450.0D));
        assertEquals(VillagerTraderRule.STAY_TICKS, VillagerTraderRule.stayTicks(1_000L, 100.0D));
        assertEquals(0L, VillagerTraderRule.stayTicks(9_000L, 450.0D));
    }

    @Test
    void itTakesTheSurplusOverTheFloorAStackAtMost() {
        final Map<ItemKey, Integer> held = new LinkedHashMap<>();
        held.put(BREAD, 40);
        held.put(LOG, 200);
        held.put(new ItemKey("minecraft:cobblestone"), 16);
        final Map<ItemKey, Integer> taken = VillagerTraderRule.surplus(held, item -> 32);
        assertEquals(List.of(LOG, BREAD), List.copyOf(taken.keySet()), "the largest surplus first, nothing under its floor");
        assertEquals(64, taken.get(LOG));
        assertEquals(8, taken.get(BREAD));

        final Map<ItemKey, Integer> many = new LinkedHashMap<>();
        for (int kind = 0; kind < 12; kind++) {
            many.put(new ItemKey("minecraft:item_" + kind), 10 + kind);
        }
        assertEquals(VillagerTraderRule.MAX_STACKS, VillagerTraderRule.surplus(many, item -> 0).size());
    }

    @Test
    void itLooksForWhatItsVillageLacksAndItsChestsCannotFillNeedsFirst() {
        final ItemKey seedsKey = new ItemKey("minecraft:wheat_seeds");
        final ItemKey bucketKey = new ItemKey("minecraft:bucket");
        final VillagerWish bread = new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.FOOD, List.of(BREAD), 100, 0, "a hungry village");
        final VillagerWish planks = new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.BUILDING,
            List.of(new ItemKey("minecraft:oak_planks")), 6, 0, "a want for planks");
        final VillagerWish bucket = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(new ItemKey("minecraft:water_bucket"), bucketKey), 1, 0, "a farmer needs a bucket");
        final VillagerWish seeds = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(seedsKey), 4, 0, "a farmer needs seeds");
        final VillagerWish hoe = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.TOOL,
            List.of(new ItemKey("minecraft:wooden_hoe")), 1, 0, "the catalog prices no hoe");
        final Map<ItemKey, Integer> wanted = VillagerTraderRule.wanted(List.of(bread, planks, bucket, seeds, seeds, hoe),
            Map.of(seedsKey, 5, BREAD, 10), item -> item.value().endsWith("water_bucket") || item.value().endsWith("hoe") ? 0.0D : 1.0D,
            false);
        assertEquals(List.of(bucketKey, seedsKey, new ItemKey("minecraft:oak_planks"), BREAD), List.copyOf(wanted.keySet()),
            "needs, then wants, food wants last; raw goods too, and nothing the catalog does not price");
        // "A starving villager should value food over emeralds or other items in a trade or deal".
        assertEquals(BREAD, VillagerTraderRule.wanted(List.of(bread, planks, bucket, seeds, seeds, hoe), Map.of(seedsKey, 5, BREAD, 10),
            item -> item.value().endsWith("water_bucket") || item.value().endsWith("hoe") ? 0.0D : 1.0D, true).keySet().iterator().next(),
            "with anyone of the village hungry, food is looked for first");
        assertEquals(1, wanted.get(bucketKey), "the first accepted item the catalog prices");
        assertEquals(3, wanted.get(seedsKey), "two needs of four, less the five in the chests");
        assertEquals(VillagerTraderRule.STACK, wanted.get(BREAD), "a stack of a kind at most");
        assertEquals(Map.of(), VillagerTraderRule.wanted(List.of(seeds), Map.of(seedsKey, 4), item -> 1.0D, false), "the chests fill it");
    }

    @Test
    void theHostItServesBestIsChosenTheNearestAmongEquals() {
        final VillagerTraderRule.Prospect nearer = new VillagerTraderRule.Prospect("nearer", 300.0D, Map.of(), 0.0D, true, List.of());
        final VillagerTraderRule.Prospect near = new VillagerTraderRule.Prospect("near", 450.0D, Map.of(BREAD, 4), 2.0D, true, List.of());
        assertEquals(Optional.of(near), VillagerTraderRule.choose(List.of(nearer, near)), "the one with a wish home can serve");
        assertEquals(Optional.of(nearer), VillagerTraderRule.choose(List.of(nearer,
            new VillagerTraderRule.Prospect("other", 450.0D, Map.of(), 0.0D, false, List.of()))), "the nearest when none wishes for anything");
        assertEquals(Optional.empty(), VillagerTraderRule.choose(List.of()));
    }

    @Test
    void itLoadsWhatTheHostWishesForFirstAndNothingTheHostHasPlentyOf() {
        final ItemKey cobble = new ItemKey("minecraft:cobblestone");
        final ItemKey plank = new ItemKey("minecraft:oak_planks");
        final Map<ItemKey, Integer> home = new LinkedHashMap<>();
        home.put(BREAD, 100);
        home.put(LOG, 200);
        home.put(cobble, 40);
        home.put(plank, 90);
        final List<VillagerWish> wishes = List.of(
            new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.BUILDING, List.of(plank), 80, 0, "planks"),
            new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(new ItemKey("minecraft:stone"), cobble), 5, 0, "stone"),
            new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(cobble), 6, 0, "more stone"),
            new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(BREAD), 3, 0, "bread the host's chests hold"),
            new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(new ItemKey("minecraft:bucket")), 1, 0, "home has none"));
        final Map<ItemKey, Integer> host = Map.of(BREAD, 50, LOG, 33);
        final Map<ItemKey, Integer> served = VillagerTraderRule.servable(wishes, home, host, item -> 32, item -> item.equals(LOG) ? 0.0D : 1.0D, false);
        assertEquals(List.of(cobble, plank), List.copyOf(served.keySet()), "needs first; a wish the host's chests fill is left to them");
        assertEquals(8, served.get(cobble), "5 and 6 are missing, 8 lie over the floor");
        assertEquals(58, served.get(plank), "all that lies over the floor");
        assertEquals(List.of("minecraft:bread x3: the host's own chests hold it", "minecraft:bucket x1: home holds 0 and keeps 32"),
            VillagerTraderRule.unserved(wishes, home, host, item -> 32, item -> item.equals(LOG) ? 0.0D : 1.0D, served));
        assertEquals(List.of("minecraft:oak_log x2: the catalog does not price it"), VillagerTraderRule.unserved(
            List.of(new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.BUILDING, List.of(LOG), 2, 0, "logs")),
            home, Map.of(), item -> 32, item -> item.equals(LOG) ? 0.0D : 1.0D, Map.of()));
        final Map<ItemKey, Integer> load = VillagerTraderRule.load(served, home, host, item -> 32, item -> 0);
        assertEquals(List.of(cobble, plank), List.copyOf(load.keySet()),
            "bread and logs lie over the host's own floor, so neither goes as surplus");
        assertEquals(List.of(cobble, plank, BREAD, LOG), List.copyOf(VillagerTraderRule.load(served, home, Map.of(), item -> 32, item -> 0).keySet()),
            "then the surplus, a stack of each, where the host's chests are not read");
        assertEquals(List.of(cobble, plank, LOG, BREAD),
            List.copyOf(VillagerTraderRule.load(served, home, Map.of(), item -> 32, item -> item.equals(LOG) ? 10 : 0).keySet()),
            "what lies over a cap at home goes first among the surplus");
        final VillagerStorageCaps caps = VillagerStorageCaps.DEFAULTS.with(Map.of("stone", 100), Optional.empty());
        final Map<ItemKey, Integer> stones = Map.of(cobble, 80, new ItemKey("minecraft:granite"), 30, BREAD, 500);
        assertEquals(10, caps.over(stones, cobble), "the stone group holds 110 against a cap of 100");
        assertEquals(10, caps.over(stones, new ItemKey("minecraft:granite")));
        assertEquals(0, caps.over(Map.of(cobble, 80), cobble));
        assertEquals(Optional.of("minecraft:cobblestone"), VillagerGroundBlocks.fill(stones, item -> caps.over(stones, item), VillagerGroundBlocks.FILL_KEPT),
            "a pit is filled first with what lies over a cap");
        assertEquals(Optional.of("minecraft:granite"), VillagerGroundBlocks.fill(Map.of(cobble, 64, new ItemKey("minecraft:granite"), 65),
            item -> 0, VillagerGroundBlocks.FILL_KEPT), "else with what the chests hold beyond one stack");
        assertEquals(Optional.empty(), VillagerGroundBlocks.fill(Map.of(cobble, 64), item -> 0, VillagerGroundBlocks.FILL_KEPT));
        assertEquals(Optional.of("minecraft:cobblestone"), VillagerGroundBlocks.fill(Map.of(cobble, 64), item -> 0, 0),
            "while a pit is dug to fill the spent ones, the stack kept back fills them too");
        // Hollowmead, 2026-11-14: 157 dirt over a cap of 128 while its pit waited for fill.
        final ItemKey dirt = new ItemKey("minecraft:dirt");
        assertEquals(Optional.of("minecraft:dirt"), VillagerGroundBlocks.fill(Map.of(dirt, 157, cobble, 64),
            item -> item.equals(dirt) ? 29 : 0, VillagerGroundBlocks.FILL_KEPT), "dirt over its cap, once nothing else is spare");
        assertEquals(Optional.of("minecraft:granite"), VillagerGroundBlocks.fill(Map.of(dirt, 157, new ItemKey("minecraft:granite"), 65),
            item -> item.equals(dirt) ? 29 : 0, VillagerGroundBlocks.FILL_KEPT), "after stone, sand and gravel");
        assertEquals(Optional.empty(), VillagerGroundBlocks.fill(Map.of(dirt, 100), item -> 0, 0), "never dirt under its cap");
    }

    @Test
    void ironIsKeptBackLessThanHalfItsCapSoItIsTraded() {
        assertEquals(32, VillagerTraderRule.keeps(new ItemKey("minecraft:cobblestone"), 64), "half the cap for anything else");
        assertEquals(VillagerTraderRule.RAW_IRON_KEPT, VillagerTraderRule.keeps(new ItemKey("minecraft:raw_iron"), 128));
        // "Both, plus trade from fishing junk": string beyond one rod's worth goes to traders.
        assertEquals(VillagerTraderRule.STRING_KEPT, VillagerTraderRule.keeps(new ItemKey("minecraft:string"), 64));
        assertEquals(Map.of(new ItemKey("minecraft:string"), 3), VillagerTraderRule.load(Map.of(), Map.of(new ItemKey("minecraft:string"), 5), Map.of(),
            item -> VillagerTraderRule.keeps(item, 64), item -> 0), "a fishing village's caught string is surplus beyond its rod");
        assertEquals(0, VillagerTraderRule.keeps(new ItemKey("minecraft:raw_iron"), 0), "never more than half the cap");
        assertEquals(0, VillagerTraderRule.keeps(new ItemKey("minecraft:iron_ingot"), 64));
        assertEquals(0, VillagerTraderRule.keeps(new ItemKey("minecraft:bucket"), 64));
    }

    @Test
    void aVillageWhoseCraftersWaitOnLogsSendsItsTraderToBuyThem() {
        // the log trade of "Both": "Villages and players", at "Existing goods pricing". A crafter's need for
        // logs of any wood is bought as the first wood Core prices; live on the test server Greywell's trader Clark set out at
        // 01:17:14 looking for oak logs.
        final VillagerWish logs = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            ai.epic.villagers.role.VillagerRecipeBook.logs(), 6, 0, "a crafter needs logs to repair the village");
        assertEquals(Map.of(LOG, 6), VillagerTraderRule.wanted(List.of(logs), Map.of(), item -> 1.0D, false));
        assertEquals(Map.of(LOG, 2), VillagerTraderRule.wanted(List.of(logs), Map.of(new ItemKey("minecraft:birch_log"), 4),
            item -> 1.0D, false), "any wood in the chests fills it first");
    }
}
