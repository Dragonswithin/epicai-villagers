package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerReliefRule}: a village is in need only when someone is hungry, its chests were all
 * read and hold no food, and nothing grows; a supplier with a hungry resident or unread chests gives nothing; a
 * load is seed, logs, a hoe, saplings and then food, each only above what the supplier keeps, and never below it; a
 * village with no way to wood is served logs and a hoe first and no food unless it is in need; a
 * stingy trader brings half; nothing goes for bread alone to a village with no seed, and bread does go to one
 * that has seed; the refusal names the numbers; a trip leaves only when it would arrive by day; and villages are
 * looked at never served first, then served longest ago, the key breaking a tie; and a village holding an earlier
 * relief's seed, logs and saplings is sent only what it lacks now, a hoe and food, or nothing. Wheat counts as the
 * loaves it bakes into, three a loaf, and goes after food; a supplier keeps half as much for a village where someone
 * starves. A village whose chests are not read or whose trees are not surveyed is neither in need nor without wood;
 * and the refusal names only what a load for the village asking could hold.
 */
final class VillagerReliefRuleTest {
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    private static final ItemKey SEEDS = new ItemKey("minecraft:wheat_seeds");
    private static final ItemKey HOE = new ItemKey("minecraft:wooden_hoe");
    private static final ItemKey SAPLING = new ItemKey("minecraft:oak_sapling");

    private static VillagerReliefRule.Village village(
        final int residents, final int hungry, final boolean read, final Map<ItemKey, Integer> chests, final int carriedFood,
        final int carriedSeed, final int growing, final boolean lackHoe
    ) {
        return new VillagerReliefRule.Village(residents, hungry, read, chests, carriedFood, carriedSeed, growing, lackHoe);
    }

    private static final VillagerReliefRule.Village NEEDY = village(14, 10, true, Map.of(), 0, 0, 0, true);

    @Test
    void aVillageIsInNeedOnlyWithNoFirstStep() {
        assertTrue(VillagerReliefRule.inNeed(NEEDY));
        assertFalse(VillagerReliefRule.inNeed(village(14, 0, true, Map.of(), 0, 0, 0, true)), "nobody hungry");
        assertFalse(VillagerReliefRule.inNeed(village(14, 10, false, Map.of(), 0, 0, 0, true)), "chests not read");
        assertFalse(VillagerReliefRule.inNeed(village(14, 10, true, Map.of(BREAD, 1), 0, 0, 0, true)), "food in a chest");
        assertFalse(VillagerReliefRule.inNeed(village(14, 10, true, Map.of(), 0, 0, 3, true)), "a field grows");
    }

    @Test
    void aLoadIsAFirstStepAboveWhatTheSupplierKeeps() {
        final Map<ItemKey, Integer> chests = new HashMap<>(Map.of(BREAD, 200, SEEDS, 100, HOE, 1, SAPLING, 20));
        // The village asking starves, so ten residents keep 80 food, not 160; they carry 20, so 140 of the chests' 200 may
        // go, a stack of it.
        final VillagerReliefRule.Village supplier = village(10, 0, true, chests, 20, 0, 40, false);
        final Map<ItemKey, Integer> load = VillagerReliefRule.load(supplier, NEEDY, 1.0D);
        assertEquals(List.of(SEEDS, HOE, SAPLING, BREAD), List.copyOf(load.keySet()), "seed, a hoe, saplings, then food; it has no logs");
        assertEquals(Map.of(SEEDS, 64, HOE, 1, SAPLING, 8, BREAD, 64), load);

        final Map<ItemKey, Integer> stingy = VillagerReliefRule.load(supplier, NEEDY, 0.0D);
        assertEquals(Map.of(SEEDS, 32, HOE, 1, SAPLING, 4, BREAD, 64), stingy, "half of each, the hoe whole; half of 140 is still a stack");
        assertEquals(VillagerReliefRule.FOOD_KEPT_FOR_THE_STARVING, VillagerReliefRule.keptEach(NEEDY));
        assertEquals(VillagerReliefRule.FOOD_KEPT_PER_RESIDENT, VillagerReliefRule.keptEach(village(14, 0, true, Map.of(), 0, 0, 0, true)),
            "the whole keep for a village where nobody starves");

        assertFalse(VillagerReliefRule.load(village(10, 0, true, chests, 20, 0, 40, true), NEEDY, 1.0D).containsKey(HOE),
            "a farmer of its own lacks a hoe");
        assertTrue(VillagerReliefRule.load(village(10, 1, true, chests, 20, 0, 40, false), NEEDY, 1.0D).isEmpty(), "one of its own is hungry");
        assertTrue(VillagerReliefRule.load(village(10, 0, false, chests, 20, 0, 40, false), NEEDY, 1.0D).isEmpty(), "chests not read");
    }

    @Test
    void wheatCountsAsTheLoavesItBakesIntoAndGoesAfterFood() {
        // Minds, as director, 2026-11-15: Greenhollow held 206 wheat and counted no food to give.
        final ItemKey wheat = VillagerReliefRule.WHEAT;
        assertFalse(VillagerReliefRule.inNeed(village(14, 10, true, Map.of(wheat, 3), 0, 0, 0, true)), "a loaf's worth of wheat is food");
        assertTrue(VillagerReliefRule.inNeed(village(14, 10, true, Map.of(wheat, 2), 0, 0, 0, true)), "two wheat is no loaf");
        // For a starving village eight residents keep 64 loaves; they carry 34, and the chests hold 206 wheat, 68 loaves:
        // 38 may go.
        final VillagerReliefRule.Village greenhollow = village(8, 0, true, Map.of(wheat, 206, SEEDS, 100), 34, 0, 128, false);
        final VillagerReliefRule.Village seeded = village(14, 10, true, Map.of(), 0, 5, 0, true);
        assertEquals("38 food above the 8 a resident it keeps", VillagerReliefRule.refusal(greenhollow, seeded).split(",")[0]);
        // Two residents keep 16 loaves and carry 4; the chests hold 10 bread and 68 loaves of wheat, so 66 may go: the 10
        // bread, then wheat for the rest, no more than a stack and in whole loaves, 63.
        final VillagerReliefRule.Village small = village(2, 0, true, Map.of(BREAD, 10, wheat, 206), 4, 0, 128, false);
        assertEquals(Map.of(BREAD, 10, wheat, 63), VillagerReliefRule.load(small, seeded, 1.0D));
    }

    @Test
    void nothingGoesForBreadAloneUnlessTheVillageInNeedHasSeed() {
        final VillagerReliefRule.Village breadOnly = village(4, 0, true, Map.of(BREAD, 100, SEEDS, 32), 0, 0, 10, false);
        assertTrue(VillagerReliefRule.load(breadOnly, NEEDY, 1.0D).isEmpty());
        assertEquals("68 food above the 8 a resident it keeps, no seed to spare, no log to spare, no hoe to spare, and bread alone is not sent to a village with no seed",
            VillagerReliefRule.refusal(breadOnly, NEEDY));
        final VillagerReliefRule.Village seeded = village(14, 10, true, Map.of(), 0, 5, 0, true);
        assertEquals(Map.of(BREAD, 64), VillagerReliefRule.load(breadOnly, seeded, 1.0D));
        assertEquals("3 of its own starve or are at the edge",
            VillagerReliefRule.refusal(village(4, 3, true, Map.of(BREAD, 100), 0, 0, 0, false), NEEDY));
    }

    @Test
    void aVillageWithNoWayToWoodIsServedLogsAndAHoeFirstAndNoFoodUnlessInNeed() {
        final ItemKey log = new ItemKey("minecraft:oak_log");
        // It grows wheat and nobody starves, but it holds no log, plank or hoe and knows no tree.
        final VillagerReliefRule.Village woodless = new VillagerReliefRule.Village(7, 0, true, Map.of(SEEDS, 5), 3, 0, 22, true, 0, 0, 0);
        assertTrue(VillagerReliefRule.woodless(woodless));
        assertFalse(VillagerReliefRule.inNeed(woodless));
        assertTrue(VillagerReliefRule.served(woodless));
        assertEquals("no wood and no hoe", VillagerReliefRule.reason(woodless));
        assertFalse(VillagerReliefRule.woodless(new VillagerReliefRule.Village(7, 0, true, Map.of(), 0, 0, 22, true, 0, 0, 3)), "it knows trees");
        // Door stock in pockets is not the village's wood (Minds, as director, 2026-11-14: Sandwall's 21 blocks of it kept
        // relief away while its pickaxe waited on a log); a plank or a hoe in a chest is.
        assertTrue(VillagerReliefRule.woodless(new VillagerReliefRule.Village(7, 0, true, Map.of(), 0, 0, 22, true, 21, 1, 0)),
            "wood and a hoe in pockets only");
        assertFalse(VillagerReliefRule.woodless(new VillagerReliefRule.Village(7, 0, true, Map.of(new ItemKey("minecraft:oak_planks"), 2),
            0, 0, 22, true, 0, 0, 0)), "a plank in a chest");
        assertFalse(VillagerReliefRule.woodless(new VillagerReliefRule.Village(7, 0, false, Map.of(), 0, 0, 22, true, 0, 0, 0)), "chests not read");

        final Map<ItemKey, Integer> chests = new HashMap<>(Map.of(BREAD, 200, SEEDS, 100, HOE, 1, SAPLING, 20, log, 100));
        final VillagerReliefRule.Village supplier = village(10, 0, true, chests, 20, 0, 40, false);
        final Map<ItemKey, Integer> load = VillagerReliefRule.load(supplier, woodless, 1.0D);
        assertEquals(List.of(log, HOE, SAPLING), List.copyOf(load.keySet()), "logs and a hoe first; it has seed and is not hungry");
        assertEquals(16, load.get(log), "100 less the 64 kept, sixteen at most");

        // A supplier with neither a log nor a hoe to spare sends nothing to it.
        assertTrue(VillagerReliefRule.load(village(10, 0, true, Map.of(BREAD, 200, SEEDS, 100, log, 64), 20, 0, 40, false), woodless, 1.0D).isEmpty());
        assertTrue(VillagerReliefRule.refusal(village(10, 0, true, Map.of(BREAD, 200, log, 64), 20, 0, 40, false), woodless).contains("no log to spare"));

        // In need and woodless both: logs, a hoe, then seed, saplings and food.
        final VillagerReliefRule.Village both = new VillagerReliefRule.Village(14, 10, true, Map.of(), 0, 0, 0, true, 0, 0, 0);
        assertEquals("in need, and with no wood and no hoe", VillagerReliefRule.reason(both));
        assertEquals(List.of(log, HOE, SEEDS, SAPLING, BREAD), List.copyOf(VillagerReliefRule.load(supplier, both, 1.0D).keySet()));
        // Sandwall: its farmer carries a hoe, so logs go and no second hoe.
        final VillagerReliefRule.Village sandwall = new VillagerReliefRule.Village(14, 7, true, Map.of(SEEDS, 66), 0, 0, 0, false, 21, 1, 0);
        assertFalse(VillagerReliefRule.load(supplier, sandwall, 1.0D).containsKey(HOE));
        assertTrue(VillagerReliefRule.load(supplier, sandwall, 1.0D).containsKey(log));
    }

    @Test
    void aVillageNotReadIsNeitherInNeedNorWithoutWood() {
        // Live 2026-11-29 on the test server: at every start both villages were served as "no wood and no hoe" before a chest of
        // theirs was catalogued and before the first tree page, Firholt with about 250 logs in its chests.
        final VillagerReliefRule.Village unsurveyed = new VillagerReliefRule.Village(7, 0, true, Map.of(SEEDS, 5), 3, 0, 22, true, 0, 0, 0, false);
        assertFalse(unsurveyed.read());
        assertFalse(VillagerReliefRule.woodless(unsurveyed), "no tree known yet is not no tree");
        assertFalse(VillagerReliefRule.served(unsurveyed));
        assertTrue(VillagerReliefRule.woodless(new VillagerReliefRule.Village(7, 0, true, Map.of(SEEDS, 5), 3, 0, 22, true, 0, 0, 0, true)),
            "the same village once its trees are surveyed");
        assertFalse(VillagerReliefRule.inNeed(new VillagerReliefRule.Village(14, 10, true, Map.of(), 0, 0, 0, true, 0, 0, 0, false)),
            "nor is it judged in need before it is read");
        assertFalse(VillagerReliefRule.served(new VillagerReliefRule.Village(14, 10, false, Map.of(), 0, 0, 0, true, 0, 0, 0, true)),
            "chests not read");
        // What a supplier gives goes by its chests alone: its trees are not asked about.
        final Map<ItemKey, Integer> chests = Map.of(BREAD, 200, SEEDS, 100);
        assertEquals(VillagerReliefRule.load(village(10, 0, true, chests, 20, 0, 40, false), NEEDY, 1.0D),
            VillagerReliefRule.load(new VillagerReliefRule.Village(10, 0, true, chests, 20, 0, 40, false, 0, 0, 0, false), NEEDY, 1.0D));
    }

    @Test
    void theRefusalNamesOnlyWhatALoadForTheVillageAskingCouldHold() {
        // Live 2026-11-29 on the test server: "keeps what it has, 0 food above the 16 a resident it keeps" was all that was said of a
        // supplier asked for wood alone, to which food never goes.
        final VillagerReliefRule.Village fed = village(13, 0, true, Map.of(BREAD, 300), 0, 0, 40, false);
        final VillagerReliefRule.Village woodless = new VillagerReliefRule.Village(9, 0, true, Map.of(SEEDS, 5), 3, 0, 22, true, 0, 0, 0);
        assertEquals("no log to spare, no hoe to spare", VillagerReliefRule.refusal(fed, woodless));
        // Wood and a hoe in its residents' pockets do not make it less without wood: logs would still go, a second hoe not.
        final VillagerReliefRule.Village pockets = new VillagerReliefRule.Village(9, 0, true, Map.of(SEEDS, 5), 3, 0, 22, false, 21, 1, 0);
        assertTrue(VillagerReliefRule.woodless(pockets));
        assertEquals("no log to spare", VillagerReliefRule.refusal(fed, pockets));
        // A village in need is still told of the food.
        assertTrue(VillagerReliefRule.refusal(fed, NEEDY).startsWith("196 food above the 8 a resident it keeps, no seed to spare"),
            VillagerReliefRule.refusal(fed, NEEDY));
    }

    @Test
    void aTripLeavesWhenItWouldArriveByDay() {
        // 2,750 blocks take 27,500 ticks: left at dawn it arrives at 3,500 the next day.
        assertTrue(VillagerReliefRule.leavesNow(0L, 2_750.0D, 0L));
        assertTrue(VillagerReliefRule.leavesNow(5_000L, 2_750.0D, 0L));
        assertFalse(VillagerReliefRule.leavesNow(6_000L, 2_750.0D, 0L), "it would arrive after mid-afternoon");
        assertFalse(VillagerReliefRule.leavesNow(0L, 1_500.0D, 0L), "15,000 ticks from dawn is night");
        assertTrue(VillagerReliefRule.leavesNow(10_000L, 1_500.0D, 0L), "left in the afternoon it arrives at dawn");
    }

    @Test
    void aVillageHoldingAnEarlierReliefIsSentOnlyWhatItLacksNow() {
        final ItemKey birch = new ItemKey("minecraft:birch_log");
        final ItemKey oak = new ItemKey("minecraft:oak_log");
        final VillagerReliefRule.Village supplier = new VillagerReliefRule.Village(4, 0, true,
            Map.of(BREAD, 200, SEEDS, 100, oak, 100, HOE, 1, SAPLING, 20), 0, 0, 40, false, 0, 0, 5);
        // Sandwall after two reliefs: seed, logs and a sapling in its chest, no hoe, no food, nothing grows.
        final VillagerReliefRule.Village sandwall = new VillagerReliefRule.Village(14, 6, true,
            Map.of(SEEDS, 54, birch, 24, SAPLING, 1), 0, 0, 0, true, 0, 0, 0);
        assertTrue(VillagerReliefRule.served(sandwall));
        assertEquals(Map.of(HOE, 1, BREAD, 64), VillagerReliefRule.load(supplier, sandwall, 1.0D), "a hoe and food, nothing it holds");
        assertEquals("holds seed, wood, saplings; lacks a hoe, food", VillagerReliefRule.stock(sandwall));

        // A supplier with no hoe and no food to spare has nothing it lacks: nobody goes, and the line says so.
        final VillagerReliefRule.Village noHoeNoFood = new VillagerReliefRule.Village(14, 0, true,
            Map.of(BREAD, 10, SEEDS, 100, oak, 100, SAPLING, 20), 0, 0, 40, false, 0, 0, 5);
        assertTrue(VillagerReliefRule.load(noHoeNoFood, sandwall, 1.0D).isEmpty());
        assertEquals("0 food above the 8 a resident it keeps, no hoe to spare", VillagerReliefRule.refusal(noHoeNoFood, sandwall));
    }

    @Test
    void neverServedComesFirstThenTheLongestAgoAndTheKeyBreaksATie() {
        final Map<String, OptionalLong> ago = Map.of(
            "a-served-lately", OptionalLong.of(100L),
            "b-served-long-ago", OptionalLong.of(90_000L),
            "c-served-as-long-ago", OptionalLong.of(90_000L),
            "z-never", OptionalLong.empty(),
            "m-never", OptionalLong.empty());
        assertEquals(List.of("m-never", "z-never", "b-served-long-ago", "c-served-as-long-ago", "a-served-lately"),
            VillagerReliefRule.order(List.of("a-served-lately", "z-never", "c-served-as-long-ago", "b-served-long-ago", "m-never"),
                ago::get));
    }
}
