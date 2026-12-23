package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link VillagerParkingStore}: the pause before the next try grows with each failed return up to its bound,
 * the missing residents and the state survive a new store over the same file, also a parked state with the failures counted so
 * far, a file from before they were kept reads as before, a write that fails changes nothing, and a file it cannot trust fails
 * the load.
 */
final class VillagerParkingStoreTest {
    private static final long NOW = 1_766_400_000_000L;
    private static final UUID ADA = UUID.fromString("6b1f0f5e-55f3-4a7c-9c5e-0a8b3e1f7a01");
    private static final UUID RHYS = UUID.fromString("6b1f0f5e-55f3-4a7c-9c5e-0a8b3e1f7a02");

    @TempDir
    private Path folder;

    @Test
    void thePauseDoublesWithEachFailureUpToItsBound() throws IOException {
        final VillagerParkingStore store = this.load();
        final List<Long> seconds = new ArrayList<>();
        for (int failure = 1; failure <= 40; failure++) {
            final VillagerParkingStore.Missing missing = store.failed(ADA, "Ada", "safe_spawn_unavailable", NOW + failure);
            assertEquals(failure, missing.failures());
            assertEquals(NOW + 1L, missing.sinceMillis(), "missed since the first failure");
            assertFalse(missing.due(missing.nextTryMillis() - 1L));
            assertTrue(missing.due(missing.nextTryMillis()));
            seconds.add(missing.waitMillis(NOW + failure) / 1_000L);
        }
        assertEquals(List.of(30L, 60L, 120L, 240L, 480L, 600L, 600L), seconds.subList(0, 7));
        assertEquals(List.of(600L), seconds.subList(6, 40).stream().distinct().toList(), "never longer, and never over the number range");
    }

    @Test
    void aClockSetBackHoldsNobodyLongerThanTheLongestPause() throws IOException {
        final VillagerParkingStore.Missing missing = this.load().failed(ADA, "Ada", "safe_spawn_unavailable", NOW);
        assertEquals(VillagerParkingStore.LONGEST_PAUSE_MILLIS, missing.waitMillis(missing.nextTryMillis() - VillagerParkingStore.LONGEST_PAUSE_MILLIS));
        assertTrue(missing.due(NOW - 86_400_000L), "a day back, so the next try is due instead of a day away");
    }

    @Test
    void whoIsMissingOutlivesARestartWithTheStateAndTheNextTry() throws IOException {
        final VillagerParkingStore store = this.load();
        store.failed(RHYS, "Rhys", "world_unavailable", NOW);
        store.failed(ADA, "Ada", "exact_stance_unsafe", NOW + 5L);
        store.failed(ADA, "Ada", "safe_spawn_unavailable", NOW + 40_000L);
        assertTrue(this.load().missing().isEmpty(), "in memory until it is written");
        store.save(VillagerResidentParking.State.RESTORING);

        final VillagerParkingStore reloaded = this.load();
        assertEquals(VillagerResidentParking.State.RESTORING, reloaded.state());
        assertEquals(store.missing(), reloaded.missing());
        assertEquals(List.of(RHYS, ADA), List.copyOf(reloaded.missing().keySet()), "in the order they were first missed");
        assertEquals(new VillagerParkingStore.Missing("Ada", 2, "safe_spawn_unavailable", NOW + 5L, NOW + 100_000L),
            reloaded.missing(ADA).orElseThrow());

        reloaded.forget(RHYS);
        reloaded.expect(ADA, "Ada", "return_not_on_record", NOW + 200_000L);
        reloaded.saveChanges();
        assertEquals(List.of(ADA), List.copyOf(this.load().missing().keySet()));
        assertTrue(this.load().missing(ADA).orElseThrow().due(NOW + 200_000L), "one without a failed return is tried at once");
    }

    @Test
    void nothingIsWrittenWhileNothingChanged() throws IOException {
        final VillagerParkingStore store = this.load();
        store.saveChanges();
        store.forget(ADA);
        store.saveChanges();
        assertFalse(Files.exists(this.file()));
    }

    @Test
    void aParkKeepsWhoWasMissingWithTheFailuresCountedSoFar() throws IOException {
        final VillagerParkingStore store = this.load();
        store.failed(ADA, "Ada", "safe_spawn_unavailable", NOW);
        store.save(VillagerResidentParking.State.PARKED);
        final VillagerParkingStore reloaded = this.load();
        assertEquals(VillagerResidentParking.State.PARKED, reloaded.state());
        assertEquals(store.missing(), reloaded.missing());
        reloaded.save(VillagerResidentParking.State.RESTORING);
        assertEquals(2, reloaded.failed(ADA, "Ada", "safe_spawn_unavailable", NOW + 5L).failures(), "the next unpark counts on");
    }

    @Test
    void aFileFromBeforeTheMissingWereKeptReadsAsBefore() throws IOException {
        Files.writeString(this.file(), "schema-version: 1\nstate: parked\n");
        assertEquals(VillagerResidentParking.State.PARKED, this.load().state());
        assertTrue(this.load().missing().isEmpty());
    }

    @Test
    void aWriteThatFailsKeepsTheStateAndTheMissing() throws IOException {
        final Path inTheWay = this.folder.resolve("in-the-way");
        final VillagerParkingStore store = VillagerParkingStore.load(inTheWay.resolve(VillagerResidentParking.FILE_NAME));
        store.failed(ADA, "Ada", "safe_spawn_unavailable", NOW);
        Files.writeString(inTheWay, "a file where the folder should be");
        assertThrows(IOException.class, () -> store.save(VillagerResidentParking.State.PARKED));
        assertEquals(VillagerResidentParking.State.ACTIVE, store.state());
        assertEquals(List.of(ADA), List.copyOf(store.missing().keySet()));
        Files.delete(inTheWay);
        store.saveChanges();
        assertEquals(store.missing(), VillagerParkingStore.load(inTheWay.resolve(VillagerResidentParking.FILE_NAME)).missing(),
            "and it is written once it can be");
    }

    @Test
    void anEntryItCannotReadFailsTheLoad() throws IOException {
        final String whole = "schema-version: 1\nstate: active\nmissing:\n  " + ADA + ":\n    name: Ada\n    failures: 2\n"
            + "    refusal: safe_spawn_unavailable\n    since-millis: 5\n    next-try-millis: 9\n";
        Files.writeString(this.file(), whole);
        assertEquals(new VillagerParkingStore.Missing("Ada", 2, "safe_spawn_unavailable", 5L, 9L), this.load().missing(ADA).orElseThrow());
        for (String broken : List.of(
            whole.replace(ADA.toString(), "not-an-id"),
            whole.replace("    failures: 2\n", ""),
            whole.replace("failures: 2", "failures: -1"),
            whole.replace("since-millis: 5", "since-millis: yesterday"),
            whole.replace("    refusal: safe_spawn_unavailable\n", ""),
            "schema-version: 1\nstate: active\nmissing:\n  " + ADA + ": gone\n"
        )) {
            Files.writeString(this.file(), broken);
            assertThrows(IOException.class, this::load, broken);
        }
    }

    private VillagerParkingStore load() throws IOException {
        return VillagerParkingStore.load(this.file());
    }

    private Path file() {
        return this.folder.resolve(VillagerResidentParking.FILE_NAME);
    }
}
