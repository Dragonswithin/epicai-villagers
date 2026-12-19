package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerTraderWaits}: a village's reason is written when its kind changes and never again while
 * it stays, whatever the sentence then says; each village has its own; and a village forgotten, no longer observed or
 * stopped says its reason anew. {@code VillagerTravellingTradersTest} covers which reason the trips owner hands over.
 */
final class VillagerTraderWaitsTest {
    private final List<String> written = new ArrayList<>();
    private final Logger logger = Logger.getAnonymousLogger();
    private final VillagerTraderWaits waits = new VillagerTraderWaits(village -> "Village " + village, this.logger);

    VillagerTraderWaitsTest() {
        this.logger.setUseParentHandlers(false);
        this.logger.addHandler(new Handler() {
            @Override
            public void publish(final LogRecord record) {
                VillagerTraderWaitsTest.this.written.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
    }

    @Test
    void aReasonIsWrittenOncePerChangeOfKindForEachVillage() {
        this.waits.say("a", "time_of_day", "it is night.");
        this.waits.say("a", "time_of_day", "it is too late in the day to be back before dusk (292 blocks each way).");
        this.waits.say("b", "time_of_day", "it is night.");
        assertEquals(List.of("No trader sets out from Village a: it is night.", "No trader sets out from Village b: it is night."),
            this.written, "the same kind in other words is not said again");

        this.waits.say("a", "nothing_to_carry", "village a has nothing in its chests to give.");
        this.waits.say("a", "time_of_day", "it is night.");
        assertEquals(List.of("No trader sets out from Village a: village a has nothing in its chests to give.",
            "No trader sets out from Village a: it is night."), this.written.subList(2, 4), "each change, back to an earlier kind too");
    }

    @Test
    void aVillageForgottenUnobservedOrStoppedSaysItsReasonAnew() {
        this.waits.say("a", "no_trader", "it has no merchant or trader.");
        this.waits.say("b", "no_trader", "it has no merchant or trader.");
        this.waits.forget("a");
        this.waits.say("a", "no_trader", "it has no merchant or trader.");
        this.waits.say("b", "no_trader", "it has no merchant or trader.");
        assertEquals(3, this.written.size(), "a's trader was away meanwhile; b's reason stands");

        this.waits.retain(List.of("a"));
        this.waits.say("b", "no_trader", "it has no merchant or trader.");
        assertEquals(4, this.written.size(), "b was not observed for a while");

        this.waits.stop();
        this.waits.say("a", "no_trader", "it has no merchant or trader.");
        assertEquals(5, this.written.size(), "after a stop or a park");
    }
}
