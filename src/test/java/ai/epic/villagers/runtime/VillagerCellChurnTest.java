package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerCellChurn}, on village 4's door cell: a repair and the barricade look may each change it,
 * but once it has been built and broken twice within a game day the next change is held back, and a day later it may
 * change again.
 */
final class VillagerCellChurnTest {
    @Test
    void aCellBuiltAndBrokenTwiceInADayIsLeftAsItIs() {
        // Live 2026-11-15, village 4: 26,68,-1331 repaired with planks, opened as a barricade, repaired again, five times.
        final VillagerCellChurn churn = new VillagerCellChurn(Logger.getLogger("test"));
        final UUID world = UUID.randomUUID();
        assertTrue(churn.mayChange(world, 26, 68, -1331, VillagerCellChurn.Change.BUILT, "Builder Kate", 0L));
        assertTrue(churn.mayChange(world, 26, 68, -1331, VillagerCellChurn.Change.BUILT, "Builder Kate", 10L), "a step asked again");
        assertTrue(churn.mayChange(world, 26, 68, -1331, VillagerCellChurn.Change.BROKEN, "Kate", 700L));
        assertTrue(churn.mayChange(world, 26, 68, -1331, VillagerCellChurn.Change.BUILT, "Builder Xavier", 1_200L));
        assertTrue(churn.mayChange(world, 26, 68, -1331, VillagerCellChurn.Change.BROKEN, "Kate", 2_000L));
        assertFalse(churn.mayChange(world, 26, 68, -1331, VillagerCellChurn.Change.BUILT, "Builder Graham", 2_600L),
            "built and broken twice: the next turn is held back");
        assertTrue(churn.mayChange(world, 26, 69, -1331, VillagerCellChurn.Change.BUILT, "Builder Margaret", 2_600L), "another cell is its own");
        assertTrue(churn.mayChange(world, 26, 68, -1331, VillagerCellChurn.Change.BUILT, "Builder Graham", 2_600L + VillagerCellChurn.WINDOW_TICKS),
            "a day later it may change again");
    }
}
