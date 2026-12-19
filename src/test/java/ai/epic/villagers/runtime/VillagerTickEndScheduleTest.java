package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Exercises {@link VillagerTickEndSchedule} against a hand-advanced tick clock: the order the
 * duty pass and interstitial callbacks keep relative to each other, the earliest tick a callback
 * scheduled during a pass can run on, cancellation, and isolation of one entry's failure.
 */
final class VillagerTickEndScheduleTest {
    private long tick = 100L;
    private final List<String> ran = new ArrayList<>();
    private final List<RuntimeException> failures = new ArrayList<>();
    private final VillagerTickEndSchedule schedule = new VillagerTickEndSchedule(() -> this.tick, this.failures::add);

    private void end(final long through) {
        while (this.tick < through) {
            this.tick++;
            this.schedule.runDue();
        }
    }

    @Test
    void dutyRepeatsOnItsPeriodAndPrecedesCallbacksDueOnTheSameTick() {
        this.schedule.every(20L, 10L, () -> {
            this.ran.add("duty@" + this.tick);
            if (this.tick == 120L) {
                this.schedule.schedule(2L, () -> this.ran.add("plan@" + this.tick));
                this.schedule.schedule(10L, () -> this.ran.add("late@" + this.tick));
                this.schedule.schedule(0L, () -> this.ran.add("next@" + this.tick));
            }
        });
        end(119L);
        assertEquals(List.of(), this.ran, "nothing runs before the startup delay");
        end(130L);
        assertEquals(List.of("duty@120", "next@121", "plan@122", "duty@130", "late@130"), this.ran);
        assertEquals(1, this.schedule.outstanding(), "only the repeating duty remains");
        assertEquals(List.of(), this.failures);
    }

    @Test
    void cancelledAndClearedEntriesNeverRunAndARunningDutyStopsRepeating() {
        final Runnable[] duty = new Runnable[1];
        duty[0] = this.schedule.every(1L, 1L, () -> {
            this.ran.add("duty@" + this.tick);
            if (this.tick == 102L) duty[0].run();
        });
        final Runnable survey = this.schedule.schedule(1L, () -> this.ran.add("survey"));
        survey.run();
        survey.run();
        end(105L);
        assertEquals(List.of("duty@101", "duty@102"), this.ran);
        assertEquals(0, this.schedule.outstanding());

        this.schedule.every(1L, 1L, () -> {
            this.ran.add("second@" + this.tick);
            this.schedule.clear();
        });
        this.schedule.schedule(3L, () -> this.ran.add("after clear"));
        end(110L);
        assertEquals(List.of("duty@101", "duty@102", "second@106"), this.ran);
        assertEquals(0, this.schedule.outstanding());
    }

    @Test
    void oneFailureIsReportedWithoutStoppingLaterEntriesOrTheDutyPeriod() {
        final RuntimeException broken = new IllegalStateException("survey failed");
        this.schedule.every(1L, 2L, () -> {
            this.ran.add("duty@" + this.tick);
            if (this.tick == 101L) throw broken;
        });
        this.schedule.schedule(1L, () -> this.ran.add("survey@" + this.tick));
        end(103L);
        assertEquals(List.of("duty@101", "survey@101", "duty@103"), this.ran);
        assertEquals(List.of(broken), this.failures);
        assertThrows(IllegalArgumentException.class, () -> this.schedule.every(1L, 0L, () -> { }));
    }
}
