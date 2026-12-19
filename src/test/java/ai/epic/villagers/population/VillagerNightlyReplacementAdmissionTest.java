package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerNightlyReplacementAdmission}: one attempt per village per night,
 * at that night's dawn or the early morning after it, never by day or in the dark.
 */
final class VillagerNightlyReplacementAdmissionTest {
    @Test
    void admitsOneAttemptPerVillagePerNightAtItsDawn() {
        final VillagerNightlyReplacementAdmission admission = new VillagerNightlyReplacementAdmission();

        assertFalse(admission.tryAcquire("village", 6_000L), "by day");
        assertFalse(admission.tryAcquire("village", 14_000L), "in the dark");
        assertTrue(admission.tryAcquire("village", 23_600L), "at dawn");
        assertFalse(admission.tryAcquire("village", 24_000L + 500L), "the same night, after midnight's tick 0");
        assertTrue(admission.tryAcquire("other", 24_000L + 500L));
        assertTrue(admission.tryAcquire("village", 48_000L + 1_000L), "the next night's morning");
        assertFalse(admission.tryAcquire("", 23_600L));
    }
}
