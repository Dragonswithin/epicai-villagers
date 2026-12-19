package ai.epic.villagers.storage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

/**
 * Gives the public village publication writer its own SQLite file so a durable append cannot take
 * the gameplay database's writer lock. At enable, the plugin transfers the three bounded journal
 * tables, including their source, gaps and session state. A durable marker in {@link VillagerDatabase}
 * identifies the authoritative copy. Each transfer writes only one database per transaction.
 *
 * <p>The server thread owns opening and closing this store. During service its caller hands
 * {@link #writer()} to a single worker and joins it before closing. A process lease protects against
 * reopening during a live writer session. After a crash, the next gameplay database open restores
 * confirmed rows before world replacement or village-key migration. A clean close likewise puts
 * the original tables back in the gameplay file. Private receipt and resident tables stay there.</p>
 */
public final class VillageJournalStorage implements AutoCloseable {
    private static final String KEY = "village_publication_file";
    private static final String ACTIVE = "active:";
    private static final String IDLE = "idle:";
    private static final List<String> TABLES = List.of("village_event_journal", "village_event_gaps", "village_event_journal_state");
    private final VillagerDatabase main;
    private final VillagerDatabase writer;
    private final FileChannel lease;
    private boolean closed;

    private VillageJournalStorage(VillagerDatabase main, VillagerDatabase writer, FileChannel lease) {
        this.main = main;
        this.writer = writer;
        this.lease = lease;
    }

    /** Returns the journal attached to this gameplay file while the village publisher is active. */
    public static Path pathFor(VillagerDatabase main) {
        return main.file().resolveSibling(main.file().getFileName() + ".village-events.sqlite");
    }

    /** Moves the legacy tables into their isolated writer after startup reset and migration. */
    public static VillageJournalStorage open(VillagerDatabase main) throws IOException {
        final FileChannel lease = acquire(main);
        VillagerDatabase writer = null;
        try {
            recoverHeld(main);
            final Path file = pathFor(main);
            final String marker = main.meta(KEY).orElse(null);
            if (marker == null && Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Village journal exists without its gameplay identity: " + file);
            }
            final UUID token = marker == null ? UUID.randomUUID() : token(marker, IDLE);
            if (marker == null) {
                main.writeDurable(c -> main.meta(KEY, IDLE + token));
            }
            if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
                initialize(file, token);
            }
            verifyFile(file);
            writer = connect(file);
            final VillagerDatabase side = writer;
            side.read(c -> {
                verifyToken(c, "main", token);
                try (var statement = c.createStatement()) {
                    statement.execute("PRAGMA journal_mode=WAL");
                }
                attach(c, main.file());
                return null;
            });
            try {
                side.writeDurable(c -> copy(c, "village_source", "main"));
            } finally {
                detach(side);
            }
            main.writeDurable(c -> {
                requireMarker(main, IDLE + token);
                try (var statement = c.createStatement()) {
                    for (String table : TABLES) {
                        statement.executeUpdate("DELETE FROM " + table);
                    }
                }
                main.meta(KEY, ACTIVE + token);
            });
            return new VillageJournalStorage(main, writer, lease);
        } catch (IOException | RuntimeException failure) {
            if (writer != null) writer.close();
            lease.close();
            throw failure;
        }
    }

    /** The single publication worker's database. Hand it over only after its startup snapshot is read. */
    public VillagerDatabase writer() {
        return this.writer;
    }

    /** Called before gameplay stores load, so ordinary world reset sees the complete bounded history. */
    static void recover(VillagerDatabase main) throws IOException {
        String marker = main.meta(KEY).orElse(null);
        if (marker == null) {
            if (Files.exists(pathFor(main), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Village journal exists without its gameplay identity: " + pathFor(main));
            }
            return;
        }
        if (marker.startsWith(IDLE)) {
            token(marker, IDLE);
            return;
        }
        try (FileChannel ignored = acquire(main)) {
            recoverHeld(main);
        }
    }

    private static void recoverHeld(VillagerDatabase main) throws IOException {
        String marker = main.meta(KEY).orElse(null);
        if (marker == null || marker.startsWith(IDLE)) return;
        UUID token = token(marker, ACTIVE);
        Path file = pathFor(main);
        verifyFile(file);
        // Let SQLite recover any interrupted transaction before attaching a read-only source.
        try (VillagerDatabase source = connect(file)) {
            source.read(c -> { verifyToken(c, "main", token); return null; });
        }
        main.read(c -> { attach(c, file); return null; });
        try {
            main.writeDurable(c -> {
                requireMarker(main, marker);
                verifyToken(c, "village_source", token);
                try (var statement = c.createStatement()) {
                    for (String table : TABLES) {
                        try (var rows = statement.executeQuery("SELECT 1 FROM main." + table + " LIMIT 1")) {
                            if (rows.next()) throw new IOException("Gameplay history changed while the village journal was authoritative.");
                        }
                    }
                }
                copy(c, "village_source", "main");
                main.meta(KEY, IDLE + token);
            });
        } finally {
            detach(main);
        }
    }

    /** Attaches the active read-only journal to an operator dump snapshot. Returns its SQL schema. */
    static String snapshotSchema(VillagerDatabase main, Connection snapshot) throws SQLException, IOException {
        try (var query = snapshot.prepareStatement("SELECT value FROM main.meta WHERE name=?")) {
            query.setString(1, KEY);
            try (var result = query.executeQuery()) {
                if (!result.next()) return "main";
                String marker = result.getString(1);
                if (marker.startsWith(IDLE)) return "main";
                UUID token = token(marker, ACTIVE);
                attach(snapshot, pathFor(main));
                verifyToken(snapshot, "village_source", token);
                return "village_source";
            }
        }
    }

    private static void requireMarker(VillagerDatabase main, String expected) throws IOException {
        if (main.meta(KEY).filter(expected::equals).isEmpty()) {
            throw new IOException("Village journal authority changed during transfer.");
        }
    }

    private static UUID token(String marker, String prefix) throws IOException {
        try {
            if (!marker.startsWith(prefix)) throw new IllegalArgumentException();
            String id = marker.substring(prefix.length());
            UUID uuid = UUID.fromString(id);
            if (!uuid.toString().equals(id)) throw new IllegalArgumentException();
            return uuid;
        } catch (IllegalArgumentException failure) {
            throw new IOException("Malformed village journal identity.", failure);
        }
    }

    private static void verifyToken(Connection c, String schema, UUID token) throws IOException, SQLException {
        try (var statement = c.createStatement();
             var row = statement.executeQuery("SELECT token FROM " + schema + ".journal_owner WHERE id=1")) {
            if (!row.next() || !token.toString().equals(row.getString(1))) {
                throw new IOException("Foreign village publication journal identity.");
            }
        }
    }

    private static void verifyFile(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("The identified village publication file is unavailable: " + file);
        }
    }

    private static void attach(Connection c, Path source) throws SQLException {
        try (var attach = c.prepareStatement("ATTACH DATABASE ? AS village_source")) {
            attach.setString(1, source.toUri() + "?mode=ro");
            attach.execute();
        }
    }

    private static void detach(VillagerDatabase database) throws IOException {
        database.read(c -> {
            try (var statement = c.createStatement()) { statement.execute("DETACH DATABASE village_source"); }
            return null;
        });
    }

    private static void copy(Connection c, String source, String destination) throws SQLException {
        try (var statement = c.createStatement()) {
            for (String table : TABLES) {
                statement.executeUpdate("DELETE FROM " + destination + "." + table);
                statement.executeUpdate("INSERT INTO " + destination + "." + table + " SELECT * FROM " + source + "." + table);
            }
        }
    }

    private static VillagerDatabase connect(Path file) throws IOException {
        try {
            // Reserve the writer before reading its journal head. A deferred read-to-write upgrade
            // can refuse a transient lock immediately after the journal has already inspected state.
            Properties options = new Properties();
            options.setProperty("transaction_mode", "IMMEDIATE");
            Connection c = DriverManager.getConnection("jdbc:sqlite:" + file, options);
            return new VillagerDatabase(c, file);
        } catch (SQLException failure) {
            throw new IOException("Could not open village journal " + file, failure);
        }
    }

    private static void initialize(Path file, UUID token) throws IOException {
        // Only publish a complete SQLite schema/identity. A crash before the move leaves main authoritative.
        Path pending = Files.createTempFile(file.getParent(), ".village-journal-", ".tmp");
        try {
            try (VillagerDatabase db = connect(pending)) {
                db.writeDurable(c -> {
                    try (var statement = c.createStatement()) {
                        for (String sql : VillagerDatabase.VILLAGE_PUBLICATION_SCHEMA) statement.execute(sql);
                        statement.execute("CREATE TABLE journal_owner(id INTEGER PRIMARY KEY CHECK(id=1),token TEXT NOT NULL)");
                    }
                    try (var owner = c.prepareStatement("INSERT INTO journal_owner VALUES(1,?)")) {
                        owner.setString(1, token.toString());
                        owner.executeUpdate();
                    }
                });
            }
            Files.move(pending, file, StandardCopyOption.ATOMIC_MOVE);
            try (var directory = FileChannel.open(file.getParent(), StandardOpenOption.READ)) { directory.force(true); }
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private static FileChannel acquire(VillagerDatabase main) throws IOException {
        Path file = pathFor(main);
        FileChannel channel = FileChannel.open(file.resolveSibling(file.getFileName() + ".lock"),
            StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            if (channel.tryLock() == null) throw new IOException("Another village journal writer holds " + file);
            return channel;
        } catch (OverlappingFileLockException failure) {
            channel.close();
            throw new IOException("Another village journal writer holds " + file, failure);
        } catch (IOException failure) {
            channel.close();
            throw failure;
        }
    }

    /** After the publication worker has joined, restores authoritative tables and releases the process lease. */
    @Override
    public void close() throws IOException {
        if (closed) return;
        closed = true;
        writer.close();
        try {
            recoverHeld(main);
        } finally {
            lease.close();
        }
    }
}
