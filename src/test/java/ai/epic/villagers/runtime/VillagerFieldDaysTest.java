package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerFieldDays}: at a new day each village gets one line with its wet,
 * dry and unread cells, the cells planted and ripe at that dawn, the day's sowing, harvest, tills
 * and loaves, its residents and its plots; the first dawn after a start and a day mostly rested are
 * marked as no whole day; and a village with no field cell is printed with none.
 */
final class VillagerFieldDaysTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerResidentView farmer = VillagerResidentViews.view(
        this.world, 10, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final List<String> lines = new ArrayList<>();
    private final List<VillagerFarmCell> cells = new ArrayList<>(List.of(
        new VillagerFarmCell(this.world.worldId(), 1, 63, 0), new VillagerFarmCell(this.world.worldId(), 2, 63, 0),
        new VillagerFarmCell(this.world.worldId(), 3, 63, 0), new VillagerFarmCell(this.world.worldId(), 4, 63, 0)));

    private VillagerFieldDays days() {
        final Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override
            public void publish(final LogRecord record) {
                VillagerFieldDaysTest.this.lines.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        // Cell 1 is moist with ripe wheat, cell 2 dry with young wheat, cell 3 has turned back to dirt, cell 4 is not loaded.
        return new VillagerFieldDays(village -> this.cells,
            (fieldWorld, cell) -> cell.x() == 4 ? Optional.empty()
                : Optional.of(new VillagerFieldDays.Seen(cell.x() != 3, cell.x() == 1, cell.x() != 3, cell.x() == 1)),
            village -> new int[] {2, 1}, village -> village, logger);
    }

    @Test
    void eachDawnSaysWhatTheFieldsWereAndGave() {
        final VillagerFieldDays days = this.days();
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.farmer);
        this.world.time(1_000L);
        days.tick(capture);
        days.worked("village-a", 5, 2, 4);
        days.baked("village-a", 3);
        assertTrue(this.lines.isEmpty(), "nothing is said within a day");

        this.world.time(24_010L);
        days.tick(capture);
        assertEquals(List.of("Fields of village village-a yesterday: 4 cells (1 wet, 1 dry, 1 not read), 2 planted, 1 ripe, 4 sown, "
            + "5 harvested, 2 tilled again, 3 loaves baked, 1 residents, 1 of 2 plots built. Not a whole day: the server started during it."), this.lines);

        days.worked("village-a", 1, 0, 0);
        for (int pass = 0; pass < 8; pass++) {
            days.idle();
        }
        this.world.time(48_010L);
        days.tick(capture);
        assertEquals("Fields of village village-a yesterday: 4 cells (1 wet, 1 dry, 1 not read), 2 planted, 1 ripe, 0 sown, "
            + "1 harvested, 0 tilled again, 0 loaves baked, 1 residents, 1 of 2 plots built. Not a whole day: the villages rested or were parked for 88% of it.", this.lines.getLast());

        this.world.time(72_010L);
        days.tick(capture);
        assertTrue(this.lines.getLast().endsWith("0 loaves baked, 1 residents, 1 of 2 plots built."), this.lines.getLast());

        this.cells.clear();
        this.world.time(96_010L);
        days.tick(capture);
        assertTrue(this.lines.getLast().startsWith("Fields of village village-a yesterday: 0 cells (0 wet, 0 dry, 0 not read), 0 planted"),
            this.lines.getLast());
    }
}
