package ai.epic.villagers.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import ai.epic.villagers.api.VillagerDailyPhase;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerDailyWindow} phase boundaries across midnight. */
final class VillagerDailyWindowTest {
    @Test
    void phasesFollowReturnSleepAndWakeBoundariesAcrossMidnight() {
        final VillagerDailyWindow standard = new VillagerDailyWindow(10_500, 12_500, 0);

        assertEquals(VillagerDailyPhase.ACTIVE, standard.phase(6_000L));
        assertEquals(VillagerDailyPhase.RETURNING_HOME, standard.phase(10_500L));
        assertEquals(VillagerDailyPhase.RETURNING_HOME, standard.phase(12_499L));
        assertEquals(VillagerDailyPhase.SLEEPING, standard.phase(12_500L));
        assertEquals(VillagerDailyPhase.SLEEPING, standard.phase(23_999L));
        assertEquals(VillagerDailyPhase.ACTIVE, standard.phase(24_000L));
        assertEquals(VillagerDailyPhase.ACTIVE, standard.phase(48_000L + 100L));
    }

    @Test
    void nightGuardIsActiveThroughTheNightAndSleepsByDay() {
        final VillagerDailyWindow night = new VillagerDailyWindow(23_000, 1_000, 11_000);

        assertEquals(VillagerDailyPhase.ACTIVE, night.phase(13_000L));
        assertEquals(VillagerDailyPhase.ACTIVE, night.phase(22_999L));
        assertEquals(VillagerDailyPhase.RETURNING_HOME, night.phase(23_500L));
        assertEquals(VillagerDailyPhase.SLEEPING, night.phase(2_000L));
        assertEquals(VillagerDailyPhase.ACTIVE, night.phase(11_000L));
    }

    @Test
    void rejectsOutOfRangeOrCoincidentBoundaries() {
        assertThrows(IllegalArgumentException.class, () -> new VillagerDailyWindow(24_000, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new VillagerDailyWindow(10, 10, 20));
    }
}
