package ai.epic.villagers.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerScheduleCatalog}: windows, duty, cues, and guard shifts. */
final class VillagerScheduleCatalogTest {
    @Test
    void everyRhythmHasAWindowAndADescription() {
        for (VillagerScheduleKind kind : VillagerScheduleKind.values()) {
            assertTrue(VillagerScheduleCatalog.window(kind).isActive(6_000L) || kind == VillagerScheduleKind.NIGHT_GUARD, kind.name());
            assertFalse(VillagerScheduleCatalog.description(kind).isBlank(), kind.name());
        }
        assertEquals(VillagerScheduleCatalog.window(VillagerScheduleKind.STANDARD), VillagerScheduleCatalog.window(null));
    }

    @Test
    void nightGuardWorksAtNightAndSleepsDuringDay() {
        assertTrue(VillagerScheduleCatalog.onGuardDuty(VillagerScheduleKind.NIGHT_GUARD, 13_000L));
        assertFalse(VillagerScheduleCatalog.onGuardDuty(VillagerScheduleKind.NIGHT_GUARD, 2_000L));
        assertFalse(VillagerScheduleCatalog.onGuardDuty(VillagerScheduleKind.STANDARD, 6_000L));
        assertTrue(VillagerScheduleCatalog.onGuardDuty(VillagerScheduleKind.DAY_GUARD, 6_000L));
    }

    @Test
    void roleAndCharacterCuesSelectTheNamedRhythm() {
        final UUID subject = UUID.fromString("00000000-0000-4000-8000-000000000071");

        assertEquals(VillagerScheduleKind.DAY_GUARD, VillagerScheduleCatalog.defaultKind(subject, "watchman", "", List.of()));
        assertEquals(VillagerScheduleKind.NIGHT_OWL, VillagerScheduleCatalog.defaultKind(subject, "merchant", "ambient", List.of("friendly night owl", "sleeps in")));
        assertEquals(VillagerScheduleKind.EARLY_RISER, VillagerScheduleCatalog.defaultKind(subject, "farmer", "ambient", List.of("patient early riser", "up before dawn")));
    }

    @Test
    void villageGuardCoverageStartsAtNightAndAlternates() {
        assertEquals(VillagerScheduleKind.NIGHT_GUARD, VillagerScheduleCatalog.guardShiftForIndex(0));
        assertEquals(VillagerScheduleKind.DAY_GUARD, VillagerScheduleCatalog.guardShiftForIndex(1));
        assertEquals(VillagerScheduleKind.NIGHT_GUARD, VillagerScheduleCatalog.guardShiftForIndex(2));
    }
}
