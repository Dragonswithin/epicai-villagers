package ai.epic.villagers.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link VillagerDatabase}: a failed write rolls back whole, a nested write joins its
 * outer transaction, a reopen keeps rows and the schema, a file of a newer schema is refused and left
 * as it was, the schema version is read from the file, and a closed database fails as an {@link IOException}.
 */
final class VillagerDatabaseTest {
    @TempDir
    Path folder;

    private Path file() {
        return this.folder.resolve(VillagerDatabase.FILE_NAME);
    }

    @Test
    void aFailedWriteLeavesNothingBehindAndTheNextWriteStillCommits() throws IOException {
        try (VillagerDatabase database = VillagerDatabase.open(this.file())) {
            final IOException refused = new IOException("refused");
            assertEquals(refused, assertThrows(IOException.class, () -> database.write(connection -> {
                insert(connection, "a");
                throw refused;
            })));
            assertTrue(assertThrows(IOException.class, () -> database.write(connection -> {
                insert(connection, "b");
                throw new IllegalStateException("broken");
            })).getMessage().contains("broken"));
            assertTrue(assertThrows(IOException.class, () -> database.write(connection -> {
                insert(connection, "c");
                insert(connection, "c");
            })).getMessage().contains("Database write failed"));

            assertEquals(Optional.empty(), database.meta("a"));
            assertEquals(Optional.empty(), database.meta("b"));
            assertEquals(Optional.empty(), database.meta("c"));
            database.meta("d", "1");
            assertEquals(Optional.of("1"), database.meta("d"));
        }
    }

    @Test
    void aNestedWriteJoinsItsOuterTransaction() throws IOException {
        try (VillagerDatabase database = VillagerDatabase.open(this.file())) {
            assertThrows(IOException.class, () -> database.write(connection -> {
                database.meta("inner", "1");
                assertEquals(Optional.of("1"), database.meta("inner"), "seen inside the transaction");
                throw new IOException("outer failed after the inner write");
            }));
            assertEquals(Optional.empty(), database.meta("inner"));

            assertThrows(IOException.class, () -> database.write(connection -> {
                database.meta("outer", "1");
                database.write(inner -> {
                    throw new IOException("inner failed");
                });
            }));
            assertEquals(Optional.empty(), database.meta("outer"));

            database.write(connection -> {
                database.meta("outer", "1");
                database.write(inner -> insert(inner, "joined"));
            });
            assertEquals(Optional.of("1"), database.meta("outer"));
            assertEquals(Optional.of("value"), database.meta("joined"));
        }
    }

    @Test
    void aReopenKeepsRowsTheSchemaAndTheWal() throws IOException {
        try (VillagerDatabase database = VillagerDatabase.open(this.file())) {
            database.meta("kept", "first");
            database.meta("kept", "second");
        }
        try (VillagerDatabase database = VillagerDatabase.open(this.file())) {
            assertEquals(Optional.of("second"), database.meta("kept"));
            assertEquals(VillagerDatabase.SCHEMA_VERSION, pragma(database, "user_version"));
            assertEquals("wal", database.read(connection -> {
                try (Statement statement = connection.createStatement();
                    ResultSet row = statement.executeQuery("PRAGMA journal_mode")) {
                    return row.next() ? row.getString(1) : "";
                }
            }));
        }
    }

    @Test
    void refusesANewerSchemaAndLeavesTheFileAlone() throws IOException, SQLException {
        final int newer = VillagerDatabase.SCHEMA_VERSION + 1;
        try (VillagerDatabase database = VillagerDatabase.open(this.file())) {
            database.meta("kept", "yes");
            setUserVersion(database, newer);
        }

        final IOException refused = assertThrows(IOException.class, () -> VillagerDatabase.open(this.file()));
        assertTrue(refused.getMessage().contains(Integer.toString(newer)), refused.getMessage());

        try (Connection raw = DriverManager.getConnection("jdbc:sqlite:" + this.file());
            Statement statement = raw.createStatement()) {
            try (ResultSet row = statement.executeQuery("PRAGMA user_version")) {
                assertTrue(row.next());
                assertEquals(newer, row.getInt(1));
            }
            try (ResultSet row = statement.executeQuery("SELECT value FROM meta WHERE name = 'kept'")) {
                assertTrue(row.next());
                assertEquals("yes", row.getString(1));
            }
        }
    }

    @Test
    void theSchemaVersionIsReadWhileTheDatabaseAnswers() throws IOException {
        final VillagerDatabase database = VillagerDatabase.open(this.file());
        final int version = database.schemaVersion();
        assertTrue(version > 0, "every open database carries one");
        setUserVersion(database, version + 1);
        assertEquals(version + 1, database.schemaVersion(), "the file's own, read each time");
        database.close();
        assertThrows(IOException.class, database::schemaVersion);
    }

    @Test
    void aClosedDatabaseFailsAsAnIoFailure() throws IOException {
        final VillagerDatabase database = VillagerDatabase.open(this.file());
        database.close();

        assertThrows(IOException.class, () -> database.meta("any"));
        assertThrows(IOException.class, () -> database.meta("any", "value"));
    }

    private static void insert(final Connection connection, final String name) throws SQLException {
        try (var statement = connection.prepareStatement("INSERT INTO meta (name, value) VALUES (?, 'value')")) {
            statement.setString(1, name);
            statement.executeUpdate();
        }
    }

    private static int pragma(final VillagerDatabase database, final String name) throws IOException {
        return database.read(connection -> {
            try (Statement statement = connection.createStatement(); ResultSet row = statement.executeQuery("PRAGMA " + name)) {
                return row.next() ? row.getInt(1) : -1;
            }
        });
    }

    private static void setUserVersion(final VillagerDatabase database, final int version) throws IOException {
        database.write(connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA user_version=" + version);
            }
        });
    }
}
