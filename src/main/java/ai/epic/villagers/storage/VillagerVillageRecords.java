package ai.epic.villagers.storage;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Finds one village's saved rows in a read-only snapshot of the plugin's database. It decides which rows are a village's for
 * both who ask: {@link VillagerVillageDump}, which writes them all to a file ({@code /epicaivillagers dump}), and the AI
 * tools' {@code village_records}, which counts them and reads one table a page at a time ({@link #read}).
 *
 * <p>A table's rows are the village's by the first of these columns the table has: the village's key, either end of a
 * trader's trip, a farm plot's key, or the bed or the character of a resident recorded in the village now. Every other
 * table is named as unscoped: it may hold something of the village, and nothing in it says so. While a publisher session
 * is open the village's event journal stands in a file of its own, which {@link VillageJournalStorage} attaches.</p>
 *
 * <p>{@link #read} opens its own read-only connection ({@link VillagerDatabase#snapshot}), so it may run on any thread
 * beside the runtime's writer. It writes nothing. A binary value is given by its size and a long text by its start.</p>
 */
public final class VillagerVillageRecords {
    /** The longest text given whole, in characters. */
    static final int MAX_TEXT = 2_000;
    /** The longest village key looked for. */
    private static final int MAX_KEY = 256;

    /**
     * What tells a table's rows apart by village.
     *
     * @param code its name in the dump
     * @param predicate the SQL condition, with one parameter or more, each the village's key
     */
    record Scope(String code, String predicate) {
    }

    /**
     * One table of the snapshot.
     *
     * @param name its name
     * @param columns its columns in order
     * @param scope what tells its rows apart by village, empty when nothing does
     */
    record Table(String name, List<String> columns, Optional<Scope> scope) {
    }

    /**
     * A binary value, which is not given out.
     *
     * @param bytes its size
     */
    public record Binary(int bytes) {
    }

    /**
     * A text too long to be given whole.
     *
     * @param start its first characters
     * @param characters its whole length
     */
    public record LongText(String start, int characters) {
    }

    /**
     * What is saved of a village.
     *
     * @param counts its rows in every table that can be told apart by village, by table; all zero for a key nothing is saved under
     * @param unscoped the tables that cannot
     * @param rows the asked page of the asked table, in the order the rows were written: values by column, each a text, a
     *     number, null, a {@link Binary} or a {@link LongText}. Empty when no table was asked for or it is not in {@code counts}
     */
    public record Records(SortedMap<String, Integer> counts, List<String> unscoped, List<Map<String, Object>> rows) {
        /** Copies the collections; a row's values may be null. */
        public Records {
            counts = Collections.unmodifiableSortedMap(new TreeMap<>(counts));
            unscoped = List.copyOf(unscoped);
            rows = List.copyOf(rows);
        }

        /** @return whether anything is saved under the village's key */
        public boolean known() {
            return this.counts.values().stream().anyMatch(count -> count > 0);
        }
    }

    private final VillagerDatabase database;

    /** @param database the plugin's database */
    public VillagerVillageRecords(final VillagerDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    /**
     * Counts a village's saved rows and reads some of one table.
     *
     * @param village its exact saved key
     * @param table the table to read rows of, empty for the counts alone
     * @param offset how many of its rows to pass over
     * @param limit how many to read at most
     * @return what is saved
     * @throws IOException for a key that cannot be one, or when the snapshot cannot be read
     */
    public Records read(final String village, final Optional<String> table, final int offset, final int limit) throws IOException {
        requireKey(village);
        return this.database.snapshot(connection -> {
            final String journal = VillageJournalStorage.snapshotSchema(this.database, connection);
            final SortedMap<String, Integer> counts = new TreeMap<>();
            final List<String> unscoped = new ArrayList<>();
            final List<Map<String, Object>> rows = new ArrayList<>();
            for (final Table found : tables(connection)) {
                if (found.scope().isEmpty()) {
                    unscoped.add(found.name());
                    continue;
                }
                try (var query = select(connection, found, village, journal, "count(*)", ""); var data = query.executeQuery()) {
                    counts.put(found.name(), data.next() ? data.getInt(1) : 0);
                }
                if (table.filter(found.name()::equals).isPresent()) {
                    try (var query = select(connection, found, village, journal, "*",
                        " ORDER BY rowid LIMIT " + limit + " OFFSET " + offset); var data = query.executeQuery()) {
                        while (data.next()) {
                            rows.add(row(found, data));
                        }
                    }
                }
            }
            return new Records(counts, unscoped, rows);
        });
    }

    /** Refuses a key no village can have. */
    static void requireKey(final String village) throws IOException {
        if (village == null || village.isBlank() || village.length() > MAX_KEY) {
            throw new IOException("An exact bounded village key is required.");
        }
    }

    /**
     * Lists the snapshot's tables, each with what tells its rows apart by village.
     *
     * @param connection the snapshot
     * @return the tables by name
     * @throws SQLException when they cannot be read
     * @throws IOException for a name this plugin never gives
     */
    static List<Table> tables(final Connection connection) throws SQLException, IOException {
        final List<String> names = new ArrayList<>();
        try (var query = connection.prepareStatement(
            "SELECT name FROM sqlite_schema WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name"); var data = query.executeQuery()) {
            while (data.next()) {
                names.add(data.getString(1));
            }
        }
        final List<Table> tables = new ArrayList<>();
        for (final String name : names) {
            requireIdentifier(name);
            final List<String> columns = new ArrayList<>();
            try (var query = connection.prepareStatement("PRAGMA table_info(\"" + name + "\")"); var data = query.executeQuery()) {
                while (data.next()) {
                    columns.add(requireIdentifier(data.getString("name")));
                }
            }
            tables.add(new Table(name, List.copyOf(columns), scope(columns)));
        }
        return tables;
    }

    /**
     * Prepares a query of one table's rows of a village.
     *
     * @param connection the snapshot
     * @param table a table with a scope
     * @param village the village's key
     * @param journal the schema the village's event journal stands in
     * @param selected what to select
     * @param tail what follows the condition: order and limit
     * @return the query, for the caller to run and close
     * @throws SQLException when it cannot be prepared
     */
    static PreparedStatement select(
        final Connection connection, final Table table, final String village, final String journal, final String selected, final String tail
    ) throws SQLException {
        final String predicate = table.scope().orElseThrow().predicate();
        final PreparedStatement query = connection.prepareStatement("SELECT " + selected + " FROM "
            + ("village_event_journal".equals(table.name()) ? journal : "main") + ".\"" + table.name() + "\" WHERE " + predicate + tail);
        try {
            for (int parameter = 1; parameter <= predicate.chars().filter(character -> character == '?').count(); parameter++) {
                query.setString(parameter, village);
            }
            return query;
        } catch (final SQLException failure) {
            query.close();
            throw failure;
        }
    }

    private static Map<String, Object> row(final Table table, final ResultSet data) throws SQLException {
        final Map<String, Object> values = new LinkedHashMap<>();
        for (int index = 1; index <= table.columns().size(); index++) {
            final Object value = data.getObject(index);
            values.put(table.columns().get(index - 1), switch (value) {
                case byte[] binary -> new Binary(binary.length);
                case String text when text.length() > MAX_TEXT -> new LongText(text.substring(0, MAX_TEXT), text.length());
                case null, default -> value;
            });
        }
        return Collections.unmodifiableMap(values);
    }

    /** Opaque and world-only journals cannot safely be given to a village from who lives there now, so they have no scope. */
    private static Optional<Scope> scope(final List<String> columns) {
        if (columns.contains("village_key")) {
            return Optional.of(new Scope("village_key", "village_key=?"));
        }
        if (columns.contains("home_village") && columns.contains("host_village")) {
            // In brackets, because an order and a limit may follow.
            return Optional.of(new Scope("trip_endpoint", "(home_village=? OR host_village=?)"));
        }
        if (columns.contains("plot_key")) {
            return Optional.of(new Scope("recorded_plot_key", "(plot_key=? OR substr(plot_key,1,length(?)+1)=?||'|')"));
        }
        if (columns.contains("bed_slot_key")) {
            return Optional.of(new Scope("current_member_bed", "bed_slot_key IN (SELECT bed_slot_key FROM village_keys WHERE village_key=?)"));
        }
        if (columns.contains("identity_id")) {
            return Optional.of(new Scope("current_member_identity", "identity_id IN (SELECT identity_id FROM residents WHERE bed_slot_key IN "
                + "(SELECT bed_slot_key FROM village_keys WHERE village_key=?))"));
        }
        return Optional.empty();
    }

    private static String requireIdentifier(final String name) throws IOException {
        if (name == null || !name.matches("[a-z][a-z0-9_]*")) {
            throw new IOException("Unknown table or column identifier in the village snapshot.");
        }
        return name;
    }
}
