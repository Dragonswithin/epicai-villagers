package ai.epic.villagers.mining;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerQuarryLayout}: the pit is three layers, each a step narrower and a
 * block lower; the stair leaves the pit floor's middle in the chosen direction, one block on and one
 * down a step, clearing three cells; a torch goes at head height every fourth step, between branches; branches run out to both sides every eighth step; the stair
 * stops at its bottom; and each dug column's floor, a step's tread among them, is the block under its
 * lowest dug cell.
 */
final class VillagerQuarryLayoutTest {
    @Test
    void digsAPitThenAStairWithBranches() {
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(0, 0, 70, 0, 50);
        final List<VillagerQuarryLayout.Cell> pit = cells.stream().filter(cell -> cell.part() == VillagerQuarryLayout.Part.PIT).toList();
        assertEquals(49 + 25 + 9, pit.size());
        assertTrue(pit.stream().filter(cell -> cell.y() == 68).allMatch(cell -> Math.abs(cell.x()) <= 1 && Math.abs(cell.z()) <= 1));

        final List<VillagerQuarryLayout.Cell> stair = cells.stream().filter(cell -> cell.part() == VillagerQuarryLayout.Part.STAIR).toList();
        assertEquals(new VillagerQuarryLayout.Cell(2, 69, 0, VillagerQuarryLayout.Part.STAIR), stair.get(0));
        assertEquals(new VillagerQuarryLayout.Cell(2, 67, 0, VillagerQuarryLayout.Part.STAIR), stair.get(2));
        assertEquals(new VillagerQuarryLayout.Cell(3, 66, 0, VillagerQuarryLayout.Part.STAIR), stair.get(5));
        assertEquals(50, stair.stream().mapToInt(VillagerQuarryLayout.Cell::y).min().orElseThrow());
        assertEquals(3 * 18, stair.size());
        final List<VillagerQuarryLayout.Cell> torches = cells.stream().filter(cell -> cell.part() == VillagerQuarryLayout.Part.TORCH).toList();
        assertEquals(List.of(3, 7, 11, 15, 19), torches.stream().map(VillagerQuarryLayout.Cell::x).toList(),
            "every fourth step, half way between branches");
        assertEquals(new VillagerQuarryLayout.Cell(3, 67, 0, VillagerQuarryLayout.Part.TORCH), torches.getFirst());
        assertEquals(cells.indexOf(new VillagerQuarryLayout.Cell(3, 66, 0, VillagerQuarryLayout.Part.STAIR)) + 1, cells.indexOf(torches.getFirst()));

        final List<VillagerQuarryLayout.Cell> branches = cells.stream().filter(cell -> cell.part() == VillagerQuarryLayout.Part.BRANCH).toList();
        assertEquals(2 * 2 * VillagerQuarryLayout.BRANCH_LENGTH * 2, branches.size(), "steps 8 and 16, both sides, two high");
        assertTrue(branches.stream().anyMatch(cell -> cell.x() == 9 && cell.z() == 4));
        assertTrue(branches.stream().anyMatch(cell -> cell.x() == 9 && cell.z() == -4));
    }

    @Test
    void eachDugColumnStandsOnTheBlockUnderItsLowestCell() {
        final List<VillagerQuarryLayout.Cell> cells = VillagerQuarryLayout.cells(0, 0, 70, 0, 50);
        final List<VillagerQuarryLayout.Cell> floors = VillagerQuarryLayout.floors(cells);
        assertTrue(floors.contains(new VillagerQuarryLayout.Cell(2, 66, 0, VillagerQuarryLayout.Part.STAIR)), "step 1's tread, under its pit cells");
        assertTrue(floors.contains(new VillagerQuarryLayout.Cell(3, 65, 0, VillagerQuarryLayout.Part.STAIR)), "step 2's tread");
        assertTrue(floors.contains(new VillagerQuarryLayout.Cell(-3, 69, -3, VillagerQuarryLayout.Part.PIT)), "the pit's top ring");
        assertTrue(floors.contains(new VillagerQuarryLayout.Cell(9, 59, 4, VillagerQuarryLayout.Part.BRANCH)), "a branch floor");
        assertEquals(floors.size(), floors.stream().map(cell -> cell.x() + "," + cell.z()).distinct().count(), "one per column");
        assertTrue(floors.stream().noneMatch(cells::contains));
    }

    @Test
    void theWayUpIsTheStairStepAFewAboveOrThePitFloor() {
        // A quarry at 208,z 230 with surface 79 and its stair toward +z: the pit floor is at 77, step s stands at z 231+s, y 77-s.
        assertEquals(java.util.Optional.of(new VillagerQuarryLayout.Cell(208, 75, 233, VillagerQuarryLayout.Part.STAIR)),
            VillagerQuarryLayout.wayUp(208, 230, 79, 1, 16, 211, 63, 245, 12), "from a branch at step 14, twelve steps up");
        assertEquals(java.util.Optional.of(new VillagerQuarryLayout.Cell(208, 77, 230, VillagerQuarryLayout.Part.PIT)),
            VillagerQuarryLayout.wayUp(208, 230, 79, 1, 16, 208, 74, 234, 4), "near the top, the pit floor");
        assertEquals(java.util.Optional.empty(), VillagerQuarryLayout.wayUp(208, 230, 79, 1, 16, 208, 78, 230, 12), "in the pit, not below it");
        assertEquals(java.util.Optional.empty(), VillagerQuarryLayout.wayUp(208, 230, 79, 1, 16, 240, 63, 245, 12), "far beside the stair");
    }

    @Test
    void theWayDownToDeepWorkIsTheStairStepAFewBelowUntilTheWorkIsNear() {
        // Live 2026-11-29 on the test server, Stonefield: pit at 769,z 490, surface 83, stair north; mouth 769,81,489; step s at z 489-s, y 81-s.
        final var bottom = new VillagerQuarryLayout.Cell(769, 41, 449, VillagerQuarryLayout.Part.STAIR);
        final var branch = new VillagerQuarryLayout.Cell(771, 42, 449, VillagerQuarryLayout.Part.BRANCH);
        assertEquals(java.util.Optional.of(new VillagerQuarryLayout.Cell(769, 69, 477, VillagerQuarryLayout.Part.STAIR)),
            VillagerQuarryLayout.wayDown(769, 490, 83, 3, 769, 81, 489, bottom, 12, 6), "from the mouth, twelve steps down");
        assertEquals(java.util.Optional.of(new VillagerQuarryLayout.Cell(769, 45, 453, VillagerQuarryLayout.Part.STAIR)),
            VillagerQuarryLayout.wayDown(769, 490, 83, 3, 769, 57, 465, branch, 12, 6), "from step 24, twelve more toward a branch at step 40");
        assertEquals(java.util.Optional.of(new VillagerQuarryLayout.Cell(769, 42, 450, VillagerQuarryLayout.Part.STAIR)),
            VillagerQuarryLayout.wayDown(769, 490, 83, 3, 769, 52, 460, bottom, 12, 6), "never past step 39, which step 40 is dug from");
        assertEquals(java.util.Optional.empty(), VillagerQuarryLayout.wayDown(769, 490, 83, 3, 769, 45, 453, bottom, 12, 6),
            "three steps above the step it digs from: Core's own approach covers them");
        assertEquals(java.util.Optional.empty(), VillagerQuarryLayout.wayDown(769, 490, 83, 3, 748, 63, 445, bottom, 12, 6),
            "overland above the work, not in the stair");
        assertEquals(java.util.Optional.empty(), VillagerQuarryLayout.wayDown(769, 490, 83, 3, 769, 81, 489,
            new VillagerQuarryLayout.Cell(770, 82, 490, VillagerQuarryLayout.Part.PIT), 12, 6), "pit work needs no stair");
    }
}
