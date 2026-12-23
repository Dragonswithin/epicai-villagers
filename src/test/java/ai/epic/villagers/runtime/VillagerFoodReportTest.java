package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerFoodReport}: the first gap on the way from ground to bread is named in its
 * fixed order (a farmer, ground, unread fields, ripe cells waiting, a hoe or the wood for one, seed, time, an
 * unfinished plot), and wood is blamed for a missing hoe only when every chest was read; and the operator's line
 * reads as it always did, what was not read named in it. The counting is tested in {@link VillagerOwnerReadsTest}.
 */
final class VillagerFoodReportTest {
    private static VillagerFarmWorkCoordinator.FieldCounts fields(
        final int cells, final int near, final int loaded, final int sown, final int ripe, final int open, final int trampled
    ) {
        return new VillagerFarmWorkCoordinator.FieldCounts(cells, near, loaded, sown, ripe, open, trampled);
    }

    private static String lacks(
        final int farmers, final boolean chestsRead, final VillagerFarmWorkCoordinator.FieldCounts fields, final int plots,
        final int built, final int hoes, final int seeds, final int wood
    ) {
        return VillagerFoodReport.lacks(new VillagerFoodReport.Means(farmers, chestsRead, 0, 0, fields, plots, built, hoes, seeds, wood,
            farmers, 0, java.util.Optional.empty(), true));
    }

    @Test
    void theFirstGapIsNamedInOrder() {
        assertEquals("a farmer", lacks(0, true, fields(20, 20, 20, 0, 5, 0, 0), 0, 0, 1, 9, 9));
        assertTrue(lacks(1, true, fields(30, 0, 30, 10, 0, 0, 0), 0, 0, 1, 0, 9).startsWith("ground and seed"),
            "fields far from its height do not count as ground");
        assertTrue(lacks(1, true, fields(0, 0, 0, 0, 0, 0, 0), 0, 0, 1, 4, 9).startsWith("ground:"));
        assertTrue(lacks(1, true, fields(20, 20, 0, 0, 0, 0, 0), 0, 0, 0, 0, 0).startsWith("not known"));
        assertTrue(lacks(1, true, fields(20, 20, 20, 3, 5, 12, 0), 0, 0, 0, 0, 0).startsWith("hands: 5 ripe"));
        assertEquals("a hoe", lacks(1, true, fields(20, 20, 20, 0, 0, 0, 4), 0, 0, 0, 9, 3));
        assertEquals("wood for a hoe", lacks(1, true, fields(0, 0, 0, 0, 0, 0, 0), 1, 0, 0, 9, 0));
        assertEquals("a hoe", lacks(1, false, fields(0, 0, 0, 0, 0, 0, 0), 1, 0, 0, 9, 0), "unread chests may hold the wood");
        assertTrue(lacks(1, true, fields(20, 20, 20, 0, 0, 20, 0), 0, 0, 1, 0, 9).startsWith("seed: 20"));
        assertTrue(lacks(1, true, fields(20, 20, 20, 20, 0, 0, 0), 0, 0, 1, 0, 9).startsWith("time: 20"));
        // Minds' scout, 2026-11-13: Fallowmere, 8 sown, 8 open, 18 seed, its only farmer at the edge, read "time".
        assertEquals("hands: 8 cells lie open with seed to sow, and every farmer is at the edge of starving",
            VillagerFoodReport.lacks(new VillagerFoodReport.Means(1, true, 0, 0, fields(19, 19, 19, 8, 0, 8, 3), 0, 0, 1, 18, 9, 0, 0,
                java.util.Optional.empty(), true)));
        // Sandwall: the hoe Raymond made sits in his pocket; nobody need make one.
        assertEquals("a hoe handed to its farmer: 1 in the pockets of residents who do not farm",
            VillagerFoodReport.lacks(new VillagerFoodReport.Means(1, true, 0, 0, fields(0, 0, 0, 0, 0, 0, 0), 3, 0, 0, 9, 9, 1, 1,
                java.util.Optional.empty(), true)));
        assertTrue(lacks(1, true, fields(0, 0, 0, 0, 0, 0, 0), 2, 1, 1, 9, 9).startsWith("a built plot: 1"));
        assertTrue(lacks(1, true, fields(20, 20, 20, 0, 0, 20, 0), 0, 0, 1, 9, 9).startsWith("hands: 20 cells lie open"));
        // Minds, 2026-11-14, as director: Sandwall's plots wait for a frame block, and it has no bucket and no iron.
        assertEquals("a built plot: 3 laid out and not finished; they wait for a frame block, its own or a plain one, which it holds"
            + " none of; it holds no bucket and no iron for one, so a plot that needs water is farmed dry",
            VillagerFoodReport.lacks(new VillagerFoodReport.Means(1, true, 0, 1, fields(0, 0, 0, 0, 0, 0, 0), 3, 0, 1, 66, 21, 1, 0,
                java.util.Optional.of("sandstone"), false)));
    }

    @Test
    void theOperatorsLineSaysWhatWasNotRead() {
        final VillagerVillageFood seen = new VillagerVillageFood(9, 4, 2, 9, 2, 1, 1, 5, 7, 12, 3, 0, fields(19, 18, 17, 8, 1, 6, 2), 2, 1,
            1, 0, 1, 18, 9, "time: 8 cells are sown and none is ripe");
        assertEquals("village-a food: 9 residents (4 in their working hours, 2 on their way home, 9 bodies read), 2 who farm, "
            + "1 at the edge of starving, asleep or awake, 1 of the awake starving with no food; they carry 5 food; chests hold 7 food and "
            + "12 wheat in 3 chests; fields 19 cells, 18 near its height, of 17 loaded: 8 sown, 1 ripe, 6 open, 2 bare (trodden or dried); "
            + "plots 2 laid out, 1 built; to farm with: 1 hoes, 1 who craft, 18 seed, 9 wood; lacks first: time: 8 cells are sown and none "
            + "is ripe.", VillagerFoodReport.line("village-a", seen));

        final String part = VillagerFoodReport.line("village-a", new VillagerVillageFood(9, 4, 2, 6, 2, 1, 1, 5, 7, 12, 3, 2,
            fields(19, 18, 17, 8, 1, 6, 2), 2, 1, 1, 2, 1, 18, 9, "a hoe"));
        assertTrue(part.contains("they carry 5 food (3 not known: no body to read); chests hold 7 food and 12 wheat in the 1 of 3 chests read; "), part);
        assertTrue(part.contains("to farm with: 1 hoes (and 2 in the pockets of residents who do not farm), "), part);
    }
}
