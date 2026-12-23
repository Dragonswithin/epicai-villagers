package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerReplacementWaits}: each rule that holds a pending replacement is given with the value it was
 * read at and what ends it, in the order the rules are read; one that nothing holds has no wait; and the refusal the
 * coordinator last recorded is said to be the past's, an unknown code kept as it is.
 */
final class VillagerReplacementWaitsTest {
    private static final long COOLDOWN = VillagerReplacementCoordinator.DEATH_COOLDOWN_MILLIS;
    private static final OptionalLong DAWN = OptionalLong.of(5L * VillagerNightlyReplacementAdmission.TICKS_PER_DAY
        + VillagerNightlyReplacementAdmission.DAWN_START_TICKS);
    private final VillagerReplacementDebt debt = new VillagerReplacementDebt(UUID.randomUUID(),
        new VillageBedOwnerKey(VillagerCoreApiFixture.WORLD_ID, 4, 64, 0, "farmer", "male"), VillagerScheduleKind.STANDARD, "Dot", "Eve",
        1_000L, 1_000L + COOLDOWN, false);

    private List<VillagerWait> waits(
        final VillagerResidentParking.State parking, final long now, final OptionalLong worldTime, final Optional<String> refusal
    ) {
        return VillagerReplacementWaits.of(new VillagerPopulationStatus.Pending(this.debt, refusal),
            new VillagerReplacementWaits.Facts(parking, now, worldTime));
    }

    @Test
    void nothingHoldsOneWhoseCooldownIsOverAtDawn() {
        assertTrue(this.waits(VillagerResidentParking.State.ACTIVE, 1_000L + COOLDOWN, DAWN, Optional.empty()).isEmpty());
    }

    @Test
    void theRulesReadNowComeFirstEachWithItsValue() {
        final List<VillagerWait> waits = this.waits(VillagerResidentParking.State.PARKED, 1_000L, OptionalLong.of(6_000L),
            Optional.of("replacement_bed_missing:No bed stands there."));

        assertEquals(4, waits.size());
        assertEquals(new VillagerWait("No replacement is tried while residents are parked.", "parking is parked",
            "an operator runs /epicaivillagers unpark"), waits.get(0));
        assertEquals("A death's replacement waits " + COOLDOWN / 1_000L + " s.", waits.get(1).rule());
        assertEquals(COOLDOWN / 1_000L + " s are left", waits.get(1).saw());
        assertTrue(waits.get(1).satisfiedBy().endsWith("at " + java.time.Instant.ofEpochMilli(1_000L + COOLDOWN)), waits.get(1).satisfiedBy());
        assertEquals("the time of day is 6000 ticks", waits.get(2).saw());
        assertEquals("the world's clock reaches dawn, in " + (VillagerNightlyReplacementAdmission.DAWN_START_TICKS - 6_000) + " ticks",
            waits.get(2).satisfiedBy());
        assertEquals(new VillagerWait("A bed must stand at the resident's bed place.",
            "at its last try: replacement_bed_missing:No bed stands there. (it may have cleared since)",
            "a bed stands at that block again"), waits.get(3));
    }

    @Test
    void aWorldThatIsNotLoadedHasNoTimeOfDay() {
        final List<VillagerWait> waits = this.waits(VillagerResidentParking.State.ACTIVE, 1_000L + COOLDOWN, OptionalLong.empty(), Optional.empty());

        assertEquals(List.of(new VillagerWait("The bed's world must be loaded.", "world " + VillagerCoreApiFixture.WORLD_ID + " is not loaded",
            "the world loads")), waits);
    }

    @Test
    void aRestoreUnderWayEndsByItselfAndAnUnknownRefusalKeepsItsCode() {
        final List<VillagerWait> waits = this.waits(VillagerResidentParking.State.RESTORING, 1_000L + COOLDOWN, DAWN, Optional.of("core_says_no"));

        assertEquals("the restore ends", waits.getFirst().satisfiedBy());
        assertEquals(2, waits.size());
        assertTrue(waits.getLast().saw().contains("core_says_no"), waits.getLast().saw());
        assertTrue(waits.getLast().satisfiedBy().startsWith("not known here"), waits.getLast().satisfiedBy());
    }

    @Test
    void aWaitWithoutItsEvidenceIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new VillagerWait("a rule", " ", "something"));
    }
}
