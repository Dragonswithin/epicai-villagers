package ai.epic.villagers.farm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.farm.VillagerGardenGround.Cell;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerGardenGround}: one water cell is placed where it serves the most dry soil and no
 * second where it already reaches; soil by standing water needs none; a pair of cells gets one water for one soil;
 * a single cell and a cell that cannot hold water stay dry; patches are counted by height.
 */
final class VillagerGardenGroundTest {
    private static Set<Cell> square(final int minX, final int minZ, final int side, final int y) {
        final Set<Cell> cells = new HashSet<>();
        for (int x = minX; x < minX + side; x++) {
            for (int z = minZ; z < minZ + side; z++) {
                cells.add(new Cell(x, y, z));
            }
        }
        return cells;
    }

    @Test
    void oneWaterInTheMiddleServesAWholePatch() {
        final VillagerGardenGround.Judged judged = VillagerGardenGround.judge(square(0, 0, 5, 70), Set.of(), cell -> true);
        assertEquals(1, judged.waters().size(), "never a second source where one reaches");
        assertEquals(24, judged.waters().getFirst().serves());
        assertEquals(new Cell(2, 70, 2), judged.waters().getFirst().cell());
        assertEquals(24, judged.soil().size(), "the water cell is no longer soil");
        assertEquals(0, judged.dry());
        assertEquals(1, judged.patches());
    }

    @Test
    void soilByStandingWaterNeedsNone() {
        final VillagerGardenGround.Judged judged = VillagerGardenGround.judge(square(0, 0, 3, 70), Set.of(new Cell(4, 70, 1)), cell -> true);
        assertEquals(9, judged.byWater());
        assertTrue(judged.waters().isEmpty());
    }

    @Test
    void twoCellsGetOneWaterForOneSoilAndOneCellStaysDry() {
        final VillagerGardenGround.Judged pair = VillagerGardenGround.judge(Set.of(new Cell(0, 70, 0), new Cell(1, 70, 0)), Set.of(), cell -> true);
        assertEquals(1, pair.waters().size());
        assertEquals(1, pair.waters().getFirst().serves(), "a source for a single cell, as allowed");
        assertEquals(1, pair.soil().size());

        final VillagerGardenGround.Judged single = VillagerGardenGround.judge(Set.of(new Cell(0, 70, 0)), Set.of(), cell -> true);
        assertTrue(single.waters().isEmpty());
        assertEquals(1, single.dry());
    }

    @Test
    void aVillagesWorthOfGroundIsJudgedQuickly() {
        // Live 2026-11-13: a village's few thousand cells held the server's tick for tens of seconds.
        final Set<Cell> ground = square(0, 0, 80, 70);
        ground.addAll(square(100, 0, 40, 75));
        final long started = System.nanoTime();
        final VillagerGardenGround.Judged judged = VillagerGardenGround.judge(ground, Set.of(), cell -> true);
        final long millis = (System.nanoTime() - started) / 1_000_000L;
        assertEquals(8_000, judged.soil().size() + judged.waters().size());
        assertEquals(0, judged.dry());
        assertTrue(judged.waters().size() <= 140, "about one source to every 81 cells, not one to every few: " + judged.waters().size());
        assertTrue(millis < 2_000L, "eight thousand cells judged in " + millis + " ms");
    }

    @Test
    void thePlanTillsOnlyTheNeedNearTheVillagesHeightByStandingWaterFirst() {
        // Two patches near the village's height, one of them by a pond, and one far below it.
        final Set<Cell> ground = square(0, 0, 3, 130);
        ground.addAll(square(20, 0, 6, 132));
        ground.addAll(square(0, 40, 9, 90));
        final Set<Cell> pond = Set.of(new Cell(4, 130, 1));

        final VillagerGardenGround.Plan small = VillagerGardenGround.plan(ground, pond, cell -> true, 5, 135, 12, cell -> cell.x(), cell -> true);
        assertEquals(5, small.byWater().size(), "what the pond reaches covers a need of five");
        assertTrue(small.waters().isEmpty(), "so no water is placed");
        assertEquals(0, small.unmet());

        final VillagerGardenGround.Plan more = VillagerGardenGround.plan(ground, pond, cell -> true, 30, 135, 12, cell -> cell.x(), cell -> true);
        assertEquals(9, more.byWater().size());
        assertEquals(1, more.waters().size(), "one source for the rest");
        assertEquals(21, more.waters().getFirst().serves().size(), "and only as many cells as are still needed");
        assertEquals(132, more.waters().getFirst().cell().y());
        assertEquals(30, more.tilled().size());
        assertTrue(more.tilled().stream().noneMatch(cell -> cell.y() == 90), "nothing forty-five blocks below the village");

        final VillagerGardenGround.Plan all = VillagerGardenGround.plan(ground, pond, cell -> true, 200, 135, 12, cell -> cell.x(), cell -> true);
        assertEquals(9 + 35, all.tilled().size(), "the water cell itself is not tilled");
        assertEquals(200 - 44, all.unmet());
        assertTrue(VillagerGardenGround.plan(ground, pond, cell -> true, 0, 135, 12, cell -> 0.0D, cell -> true).tilled().isEmpty(), "no need, nothing tilled");
    }

    @Test
    void onlyCellsLevelAllRoundAreTilledAndTheRestOfTheNeedWaits() {
        final Set<Cell> ground = square(0, 0, 6, 132);
        // The outer ring of the patch borders lower or higher ground: only the inner 4 by 4 is level all round.
        final java.util.function.Predicate<Cell> level = cell -> cell.x() >= 1 && cell.x() <= 4 && cell.z() >= 1 && cell.z() <= 4;
        final VillagerGardenGround.Plan plan = VillagerGardenGround.plan(ground, Set.of(), cell -> true, 30, 135, 12, cell -> 0.0D, level);
        assertTrue(plan.tilled().stream().allMatch(level::test));
        assertEquals(1, plan.waters().size());
        final int tilled = plan.tilled().size();
        assertTrue(tilled == 15 || tilled == 16, "the inner cells, less the water cell if it lies among them: " + tilled);
        assertEquals(30 - tilled > 20 ? 20 : 30 - tilled, plan.waiting(), "the outer ring's cells wait");
        assertEquals(30 - tilled - plan.waiting(), plan.unmet());
    }

    @Test
    void groundThatHoldsNoWaterIsFarmedDryAndHeightsAreSeparatePatches() {
        final Set<Cell> ground = square(0, 0, 2, 70);
        ground.addAll(square(0, 2, 2, 72));
        final VillagerGardenGround.Judged judged = VillagerGardenGround.judge(ground, Set.of(), cell -> false);
        assertTrue(judged.waters().isEmpty());
        assertEquals(8, judged.dry());
        assertEquals(2, judged.patches());
        assertEquals(70, judged.lowest());
        assertEquals(72, judged.highest());
    }
}
