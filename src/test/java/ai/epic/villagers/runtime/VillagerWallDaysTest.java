package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerWallDays}: one line a village at each dawn of its world and none within a day, with
 * the blocks set since the last dawn; the first dawn after a start marked as no whole day; an incomplete capture's
 * dawn taken at the next pass; and the line's wording for cells that wait, cells never read and a wall not laid out.
 */
final class VillagerWallDaysTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView mason = VillagerResidentViews.view(
        this.world, 10, "stone_mason", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final List<String> lines = new ArrayList<>();

    private VillagerWallDays days() {
        final Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override
            public void publish(final LogRecord record) {
                VillagerWallDaysTest.this.lines.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        return new VillagerWallDays(logger);
    }

    @Test
    void eachDawnSaysEachVillagesWallOnceWithTheBlocksSetSinceTheLast() {
        final VillagerWallDays days = this.days();
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.mason);
        final var progress = new VillagerWallSurvey.Progress(true, 1_554, 44, 0,
            Map.of(new ItemKey("minecraft:oak_fence"), 388, new ItemKey("minecraft:cobblestone"), 1_040, new ItemKey("minecraft:torch"), 82));
        this.world.time(1_000L);
        days.tick(capture, village -> progress);
        days.set("village-a");
        days.set("village-a");
        days.set("village-b");
        days.tick(capture, village -> progress);
        assertTrue(this.lines.isEmpty(), "nothing is said within a day");

        this.world.time(24_010L);
        days.tick(new VillagerResidentCapture(List.of(this.mason), false, 2L), village -> progress);
        assertTrue(this.lines.isEmpty(), "an incomplete capture is not looked at");
        days.tick(capture, village -> progress);
        assertEquals(List.of("Wall of village village-a: 44 of 1554 cells built, 2 set yesterday, 1510 waiting on minecraft:cobblestone x1040,"
            + " minecraft:oak_fence x388, minecraft:torch x82. Not a whole day: the server started during it."), this.lines);
        days.tick(capture, village -> progress);
        assertEquals(1, this.lines.size(), "once a dawn");

        days.labels(village -> "Stonefield (" + village + ")");
        this.world.time(48_010L);
        days.tick(capture, village -> progress);
        assertEquals("Wall of village Stonefield (village-a): 44 of 1554 cells built, 0 set yesterday, 1510 waiting on minecraft:cobblestone"
            + " x1040, minecraft:oak_fence x388, minecraft:torch x82.", this.lines.getLast());
    }

    @Test
    void theLineTellsCellsNeverReadAndAWallNotLaidOutApartFromCellsThatWait() {
        assertEquals("Wall of village Firholt (k): 51 of 2900 cells built, 0 set yesterday, 9 waiting on minecraft:cobblestone x5,"
                + " minecraft:spruce_fence x4. 2840 cells not read yet.",
            VillagerWallDays.line("Firholt (k)", new VillagerWallSurvey.Progress(true, 2_900, 51, 2_840,
                Map.of(new ItemKey("minecraft:spruce_fence"), 4, new ItemKey("minecraft:cobblestone"), 5)), 0, false));
        assertEquals("Wall of village k: 6 of 6 cells built, 3 set yesterday, 0 waiting on nothing.",
            VillagerWallDays.line("k", new VillagerWallSurvey.Progress(true, 6, 6, 0, Map.of()), 3, false));
        assertEquals("Wall of village k: 0 of 0 cells built, 0 set yesterday, 0 waiting on nothing. Its wall is not laid out yet.",
            VillagerWallDays.line("k", VillagerWallSurvey.Progress.NONE, 0, false));
    }
}
