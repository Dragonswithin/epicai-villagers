package ai.epic.villagers.defence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link VillagerHostilityLedger} and {@link VillagerHostilityStore}: a seen
 * trespass warns, another after the grace turns the village hostile; strikes are weighed by
 * damage, so light hits only warn and a kill turns hostile at once; a warning is forgiven three
 * minutes after the latest offence and hostility five Minecraft days after it, one village at a
 * time; a pardon; and the standings surviving a save and load.
 */
final class VillagerHostilityLedgerTest {
    private static final UUID PLAYER = UUID.randomUUID();
    private static final long FIVE_DAYS = VillagerHostilityLedger.FORGIVENESS_TICKS;
    private static final long WARNING = VillagerHostilityLedger.WARNING_TICKS;

    @Test
    void aStandingMadeBeforeTheClockWasSetBackIsOver() {
        final VillagerHostilityLedger ledger = new VillagerHostilityLedger();
        ledger.trespass(PLAYER, "north", 100_000L);
        ledger.trespass(PLAYER, "north", 101_000L);
        assertTrue(ledger.hostile(PLAYER, "north", 102_000L));
        // An operator sets the morning: the full time is back at 1,000, and the standing would run 220,000 ticks more.
        assertFalse(ledger.hostile(PLAYER, "north", 1_000L));
        assertEquals(VillagerHostilityLedger.Verdict.WARNED, ledger.trespass(PLAYER, "north", 1_000L));
    }

    @Test
    void aSecondTrespassAfterTheGraceTurnsTheVillageHostileUntilFiveDaysAfterTheLast() {
        final VillagerHostilityLedger ledger = new VillagerHostilityLedger();

        assertEquals(VillagerHostilityLedger.Verdict.WARNED, ledger.trespass(PLAYER, "north", 1_000L));
        assertFalse(ledger.hostile(PLAYER, "north", 1_000L));
        assertEquals(VillagerHostilityLedger.Verdict.IN_GRACE, ledger.trespass(PLAYER, "north", 1_050L));
        assertEquals(VillagerHostilityLedger.Verdict.HOSTILE, ledger.trespass(PLAYER, "north", 2_000L));
        assertTrue(ledger.hostile(PLAYER, "north", 2_000L));
        assertFalse(ledger.hostile(PLAYER, "south", 2_000L));

        assertEquals(VillagerHostilityLedger.Verdict.STILL_HOSTILE, ledger.trespass(PLAYER, "north", 10_000L));
        assertTrue(ledger.hostile(PLAYER, "north", 10_000L + FIVE_DAYS - 1L));
        assertFalse(ledger.hostile(PLAYER, "north", 10_000L + FIVE_DAYS));
        assertEquals(VillagerHostilityLedger.Verdict.WARNED, ledger.trespass(PLAYER, "north", 10_000L + FIVE_DAYS));
    }

    @Test
    void lightStrikesOnlyWarnUntilTheirDamageAddsUpAndTheWarningLapsesAfterThreeMinutes() {
        final VillagerHostilityLedger ledger = new VillagerHostilityLedger();

        assertEquals(VillagerHostilityLedger.Verdict.WARNED, ledger.strike(PLAYER, "north", 9.0D, false, 0L));
        assertFalse(ledger.hostile(PLAYER, "north", 0L));
        assertTrue(ledger.standings().containsKey(new VillagerHostilityLedger.Key(PLAYER, "north")));
        assertFalse(ledger.hostile(PLAYER, "north", WARNING));
        assertTrue(ledger.standings().isEmpty());

        assertEquals(VillagerHostilityLedger.Verdict.WARNED, ledger.strike(PLAYER, "north", 1.0D, false, WARNING));
        assertEquals(VillagerHostilityLedger.Verdict.CAUTIONED, ledger.strike(PLAYER, "north", 3.0D, false, WARNING + 20L));
        assertEquals(VillagerHostilityLedger.Verdict.CAUTIONED, ledger.strike(PLAYER, "north", 3.0D, false, WARNING + 40L));
        assertFalse(ledger.hostile(PLAYER, "north", WARNING + 40L));
        assertEquals(VillagerHostilityLedger.Verdict.HOSTILE, ledger.strike(PLAYER, "north", 1.0D, false, WARNING + 60L));
        assertTrue(ledger.hostile(PLAYER, "north", WARNING + 60L));
        assertEquals(8.0D, ledger.standings().get(new VillagerHostilityLedger.Key(PLAYER, "north")).damage());
    }

    @Test
    void aKillingStrikeTurnsTheVillageHostileAtOnceAndAPardonForgivesEverywhere() {
        final VillagerHostilityLedger ledger = new VillagerHostilityLedger();
        assertEquals(VillagerHostilityLedger.Verdict.HOSTILE, ledger.strike(PLAYER, "south", 2.0D, true, 0L));
        assertTrue(ledger.hostile(PLAYER, "south", FIVE_DAYS - 1L));

        assertEquals(VillagerHostilityLedger.Verdict.WARNED, ledger.trespass(PLAYER, "north", 0L));
        assertTrue(ledger.pardon(PLAYER));
        assertFalse(ledger.hostile(PLAYER, "south", 10L));
        assertTrue(ledger.standings().isEmpty());
        assertFalse(ledger.pardon(PLAYER));
    }

    @Test
    void standingsSurviveASaveAndLoad(@TempDir final Path directory) throws Exception {
        final VillagerHostilityStore store = new VillagerHostilityStore(directory.resolve(VillagerHostilityStore.FILE_NAME));
        assertTrue(store.load().standings().isEmpty());
        final VillagerHostilityLedger ledger = new VillagerHostilityLedger();
        ledger.trespass(PLAYER, "north", 0L);
        ledger.trespass(PLAYER, "north", 500L);
        final UUID other = UUID.randomUUID();
        ledger.strike(other, "south", 2.5D, false, 700L);

        store.save(ledger);
        final VillagerHostilityLedger loaded = store.load();

        assertEquals(ledger.standings(), loaded.standings());
        assertTrue(loaded.hostile(PLAYER, "north", 1_000L));
        assertFalse(loaded.hostile(other, "south", 1_000L));
        assertEquals(2.5D, loaded.standings().get(new VillagerHostilityLedger.Key(other, "south")).damage());
    }

    @Test
    void aMalformedFileFailsTheLoad(@TempDir final Path directory) throws Exception {
        final Path file = directory.resolve(VillagerHostilityStore.FILE_NAME);
        Files.writeString(file, "schema-version: 1\nstandings:\n  - player: not-a-uuid\n    village: north\n    warned-at: 1\n");
        final VillagerHostilityStore store = new VillagerHostilityStore(file);
        assertThrows(IOException.class, store::load);
    }
}
