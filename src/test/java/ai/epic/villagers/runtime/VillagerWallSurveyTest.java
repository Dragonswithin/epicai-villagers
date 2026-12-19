package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.wall.VillagerWallCells;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerWallSurvey}: cells count as built, waiting or never read by their last read, a gate's
 * opening counts as none of them; a cell read built and later read empty waits again; the open items are those of
 * every cell not read built, a wooden piece in every wood and a torch beside a lantern; and a forgotten village
 * starts unread.
 */
final class VillagerWallSurveyTest {
    private final List<VillagerWallCells.Cell> cells = List.of(
        new VillagerWallCells.Cell(0, 64, 0, "minecraft:cobblestone", 0, false),
        new VillagerWallCells.Cell(0, 65, 0, "minecraft:cobblestone", 0, false),
        new VillagerWallCells.Cell(0, 66, 0, "minecraft:spruce_fence", 0, false),
        new VillagerWallCells.Cell(0, 67, 0, "minecraft:lantern", 0, false),
        new VillagerWallCells.Cell(1, 64, 0, "minecraft:spruce_fence_gate[facing=north]", 1, false),
        new VillagerWallCells.Cell(1, 65, 0, VillagerWallCells.OPENING, 1, true));

    @Test
    void countsEachCellByItsLastRead() {
        final VillagerWallSurvey survey = new VillagerWallSurvey();
        assertEquals(new VillagerWallSurvey.Progress(true, 5, 0, 5, Map.of()), survey.progress("a", this.cells),
            "nothing read yet; the gate's opening takes no block");
        survey.note("a", 0, true);
        survey.note("a", 1, true);
        survey.note("a", 2, false);
        survey.note("a", 5, true);
        assertEquals(new VillagerWallSurvey.Progress(true, 5, 2, 2, Map.of(new ItemKey("minecraft:spruce_fence"), 1)),
            survey.progress("a", this.cells));
        survey.note("a", 1, false);
        assertEquals(new VillagerWallSurvey.Progress(true, 5, 1, 2,
            Map.of(new ItemKey("minecraft:spruce_fence"), 1, new ItemKey("minecraft:cobblestone"), 1)), survey.progress("a", this.cells),
            "a cell read built and then read empty waits again");
        assertEquals(new VillagerWallSurvey.Progress(true, 5, 0, 5, Map.of()), survey.progress("b", this.cells), "each village by itself");
        survey.forget("a");
        assertEquals(5, survey.progress("a", this.cells).unread());
    }

    @Test
    void listsWhatTheCellsNotReadBuiltTake() {
        final VillagerWallSurvey survey = new VillagerWallSurvey();
        Set<ItemKey> open = survey.open("a", this.cells);
        assertTrue(open.containsAll(Set.of(new ItemKey("minecraft:cobblestone"), new ItemKey("minecraft:spruce_fence"),
            new ItemKey("minecraft:acacia_fence"), new ItemKey("minecraft:lantern"), new ItemKey("minecraft:torch"),
            new ItemKey("minecraft:spruce_fence_gate"), new ItemKey("minecraft:oak_fence_gate"))), "unread cells count as open: " + open);
        assertFalse(open.contains(new ItemKey("minecraft:air")), "a gate's opening takes nothing");
        survey.note("a", 0, true);
        survey.note("a", 1, true);
        survey.note("a", 3, true);
        open = survey.open("a", this.cells);
        assertFalse(open.contains(new ItemKey("minecraft:cobblestone")), "every cobblestone cell is built: " + open);
        assertFalse(open.contains(new ItemKey("minecraft:torch")) || open.contains(new ItemKey("minecraft:lantern")));
        assertTrue(open.contains(new ItemKey("minecraft:jungle_fence")) && open.contains(new ItemKey("minecraft:birch_fence_gate")));
        survey.note("a", 1, false);
        assertTrue(survey.open("a", this.cells).contains(new ItemKey("minecraft:cobblestone")), "a cell found empty again is open again");
    }
}
