package ai.epic.villagers.storage;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Exercises the authority handoff between the original gameplay tables, a live village journal and startup recovery. */
final class VillageJournalStorageTest {
    @TempDir Path directory;

    @Test
    void migratesTheOriginalSourceRowsAndGapsAndDumpsLiveHistory() throws Exception {
        Path file = directory.resolve("villagers.db");
        UUID source = UUID.randomUUID();
        UUID world = UUID.randomUUID();
        String village = world + ":1:65:2";
        try (var db = VillagerDatabase.open(file)) {
            seed(db, source, world, village);
            try (var journal = VillageJournalStorage.open(db)) {
                assertEquals(0, count(db, "village_event_journal"));
                assertState(journal.writer(), source, 2);
                assertEquals(1, count(journal.writer(), "village_event_gaps"));
                append(journal.writer(), world, village);
                var dump = new VillagerVillageDump(db, directory.resolve("dump")).capture(village);
                assertEquals(2, dump.rows());
                assertTrue(Files.readString(dump.file()).contains("village_event_journal"));
                assertThrows(IOException.class, () -> VillagerDatabase.open(file));
                assertThrows(IOException.class, () -> VillageJournalStorage.open(db));
            }
            assertState(db, source, 3);
            assertEquals(2, count(db, "village_event_journal"));
            assertEquals(1, count(db, "village_event_gaps"));
            try (var journal = VillageJournalStorage.open(db)) {
                assertState(journal.writer(), source, 3);
                assertEquals(2, count(journal.writer(), "village_event_journal"));
            }
        }
    }

    @Test
    void reopensAnInterruptedHandoffBeforeTheWorldReset() throws Exception {
        Path file = directory.resolve("villagers.db");
        UUID source = UUID.randomUUID();
        UUID world = UUID.randomUUID();
        String village = world + ":1:65:2";
        try (var db = VillagerDatabase.open(file)) {
            seed(db, source, world, village);
            var journal = VillageJournalStorage.open(db);
            append(journal.writer(), world, village);
            // Lose the main connection before the final merge. Its durable active marker survives.
            db.close();
            assertThrows(IOException.class, journal::close);
        }
        try (var restarted = VillagerDatabase.open(file)) {
            assertState(restarted, source, 3);
            var report = VillagerWorldReset.run(restarted, directory, held -> Set.of(world), Logger.getAnonymousLogger());
            assertEquals(Set.of(world), report.orElseThrow().worlds());
            try (var journal = VillageJournalStorage.open(restarted)) {
                assertEquals(0, count(journal.writer(), "village_event_journal"));
                assertState(journal.writer(), source, 4);
            }
        }
    }

    @Test
    void anActiveMissingOrForeignJournalCannotRewindTheGameplayHistory() throws Exception {
        Path file = directory.resolve("villagers.db");
        Path side;
        UUID original = UUID.randomUUID();
        UUID world = UUID.randomUUID();
        try (var db = VillagerDatabase.open(file)) {
            seed(db, original, world, world + ":1:65:2");
            var journal = VillageJournalStorage.open(db);
            side = VillageJournalStorage.pathFor(db);
            db.close();
            assertThrows(IOException.class, journal::close);
        }
        Path saved = Files.move(side, directory.resolve("original.sqlite"));
        assertThrows(IOException.class, () -> VillagerDatabase.open(file));
        assertTrue(Files.notExists(side));
        Path other = directory.resolve("other.db");
        try (var foreign = VillagerDatabase.open(other); var unused = VillageJournalStorage.open(foreign)) {
            // Closing returns the foreign copy to its own main file but retains its unique token.
        }
        Files.copy(directory.resolve("other.db.village-events.sqlite"), side);
        assertThrows(IOException.class, () -> VillagerDatabase.open(file));
        Files.move(saved, side, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        try (var db = VillagerDatabase.open(file)) {
            assertState(db, original, 2);
            assertEquals(1, count(db, "village_event_journal"));
        }
    }

    private static void seed(VillagerDatabase db, UUID source, UUID world, String village) throws IOException {
        db.writeDurable(c -> {
            try (var s = c.prepareStatement("INSERT INTO village_event_journal_state VALUES(1,?,1,0)")) {
                s.setString(1, source.toString());
                s.executeUpdate();
            }
            try (var s = c.createStatement()) { s.executeUpdate("INSERT INTO village_event_gaps VALUES(1,'prior_history')"); }
        });
        append(db, world, village);
    }

    private static void append(VillagerDatabase db, UUID world, String village) throws IOException {
        db.writeDurable(c -> {
            try (var s = c.createStatement()) { s.executeUpdate("UPDATE village_event_journal_state SET head=head+1"); }
            try (var s = c.prepareStatement("INSERT INTO village_event_journal SELECT head,?,?,?,X'01','sample' FROM village_event_journal_state")) {
                s.setString(1, UUID.randomUUID().toString());
                s.setString(2, world.toString());
                s.setString(3, village);
                s.executeUpdate();
            }
        });
    }

    private static int count(VillagerDatabase db, String table) throws IOException {
        return db.read(c -> {
            try (var s = c.createStatement(); var r = s.executeQuery("SELECT COUNT(*) FROM " + table)) {
                r.next(); return r.getInt(1);
            }
        });
    }

    private static void assertState(VillagerDatabase db, UUID source, long head) throws IOException {
        db.read(c -> {
            try (var s = c.createStatement(); var r = s.executeQuery("SELECT source_id,head FROM village_event_journal_state")) {
                assertTrue(r.next());
                assertEquals(source.toString(), r.getString(1));
                assertEquals(head, r.getLong(2));
            }
            return null;
        });
    }
}
