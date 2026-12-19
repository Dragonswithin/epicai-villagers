package ai.epic.villagers.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * Clears what Villagers keeps of a world that has been replaced by a new one, at enable and before any resident, village
 * or trip is loaded (asked how a world reset is to reach every plugin: "Automatic on a new world"; the
 * cost named to him was that a world swapped by mistake, or restored under a new id, silently wipes every village,
 * resident and memory of it).
 *
 * <p>Villagers keeps world ids, never world names: a resident's {@code world_id}, and every village key, plot key and
 * bed slot key, which begin with {@code <worldUuid>:}. {@link #run} reads every world id it holds data for and asks
 * {@link Replacements} (Core's read of the worlds it has seen by name) which of them a new world has replaced. For each
 * such id it deletes, in one transaction, every row bound to it: rows with that {@code world_id}, rows whose village or
 * plot key begins with it, and the rows of the characters who lived there and of trader trips to or from its villages
 * (dispositions, relations, standings, trips, obligations, those owed to players included); when every world it held
 * was replaced, every character's rows go, those of characters long dead with them. The meta table is kept, and
 * nothing else is read or changed. When every world Villagers held data for was replaced, its file stores are removed as
 * well ({@link #STORES}, the old files no build reads any more among them); the same world-scoped removal covers player repair exclusions and witnessed mob damage. Each store is created empty again when its owner
 * next writes. With another world's data still held they are kept, since they are not kept by world, and the report says
 * so. Configuration ({@code config.yml} and its copies) and players' label settings are never touched. One warning block gives the counts. Nothing
 * here runs when no world was replaced: an unchanged world and a first start load as ever. Runs on the server thread at
 * enable; blocking file and database work, once.</p>
 */
public final class VillagerWorldReset {
    /** Tables with a {@code world_id} column. */
    public static final List<String> WORLD_TABLES = List.of("guest_slots", "relocations", "forgotten_beds", "forgotten_identities", "resident_bodies", "perched_residents", "personal_storage_observations", "personal_storage_moves", "personal_storage", "found_player_items", "smelt_deliveries", "smelt_recipients", "cooking_movements", "cooking_batches", "directed_smelts", "store_merchant_orders", "store_transfer_accounts", "merchant_receipt_journal", "gift_receipt_journal", "player_handover_reservations", "player_item_results", "player_item_operations", "player_item_authorizations", "residents", "replacement_debts", "stumps", "player_saplings", "growth_owed",
        "sapling_growth_sources", "planted_saplings", "ground_damage", "mob_ground_damage", "plan_damage", "player_ground_edits", "death_places", "held_errands", "dirt_pits", "saved_trees", "barricade_cells", "quarry_break_intents", "quarry_pickup_owed", "mountain_trips",
        "standing_beds", "tree_replant_denials", "tree_replant_steps", "tree_felling_tasks", "tree_felling_evidence", "carried_boat_tasks", "resident_event_journal", "village_event_journal", "mount_attempts", "craft_tasks", "craft_uses", "obligation_returns", "guest_beds", "guest_bed_crafts", "animal_pens", "pen_stocking", "trader_trip_loading");
    /** Tables with a {@code village_key} column. */
    public static final List<String> VILLAGE_TABLES = List.of("guest_slots", "relocations", "forgotten_beds", "forgotten_identities", "cooking_batches", "directed_smelts", "tree_felling_tasks", "farm_plots", "quarries", "stumps", "walls", "village_plans", "quarry_stairs",
        "quarry_branches", "mountain_trips", "retired_quarries", "quarry_ores", "quarry_break_intents", "quarry_pickup_owed", "farm_frame_waits", "ground_damage", "mob_ground_damage", "plan_damage", "village_names", "village_name_beds", "relief_set_out",
        "relief_sent_from", "held_errands", "garden_plans", "dirt_pits", "dirt_pit_tops", "saved_trees", "farm_water_places",
        "sapling_growth_sources", "planted_saplings", "village_keys", "village_event_journal", "animal_pens", "pen_stocking");
    /** Tables keyed by a farm plot's key, which begins with its village's. */
    public static final List<String> PLOT_TABLES = List.of("farm_plot_waits", "farm_plot_frames", "farm_plot_reframes");
    /** Tables keyed by a character's identity. */
    static final List<String> IDENTITY_TABLES = List.of("perched_characters", "relocations", "forgotten_identities", "personal_storage_observations", "personal_storage_moves", "personal_storage", "cooking_batches", "directed_smelts", "store_merchant_orders", "store_transfer_accounts", "merchant_receipt_journal", "gift_receipt_journal", "dispositions", "relations", "resident_player_contacts", "trader_trip_before", "trader_trip_relief", "trader_trip_loading",
        "tree_replant_denials", "tree_replant_steps", "tree_felling_tasks", "tree_felling_evidence", "carried_boat_tasks", "trader_days", "obligations", "trader_trips", "relation_standing", "relation_met_players", "resident_event_journal", "mount_attempts", "craft_tasks", "craft_uses", "obligation_returns", "guest_beds", "guest_bed_crafts", "pen_stocking");
    /**
     * The file stores of the plugin's data folder, today's and the old ones no build reads, removed when every world held
     * was replaced; {@code plans} is a folder. {@code label-preferences.yml} is not among them: which players hide the
     * residents' labels is a player's setting, not the world's, and survives a reset (Minds, as director, 2026-11-15).
     */
    static final List<String> STORES = List.of("hostility.yml", "parking.yml", "parked-inventories.yml",
        "parked-bodies.yml", "population-provisions.yml", "trader-road-inventories.yml", "residents.yml", "farms.yml", "quarries.yml",
        "walls.yml", "stumps.yml", "replacement-debts.yml", "plans");

    /** Which of the world ids Villagers holds data for have been replaced by a new world of the same name. */
    @FunctionalInterface
    public interface Replacements {
        /**
         * @param held the world ids Villagers holds data for
         * @return those of them a new world has replaced; empty when none was, or when Core has no record of any
         * @throws IOException when the answer cannot be had, which leaves everything as it is
         */
        Set<UUID> replaced(Set<UUID> held) throws IOException;
    }

    /**
     * What a reset cleared.
     *
     * @param worlds the replaced world ids, cleared
     * @param rows rows deleted, by table
     * @param residents characters whose rows were deleted
     * @param owedToPlayers obligations to players dropped among them
     * @param stores file stores removed
     * @param storesKept whether the file stores were kept because another world's data is still held
     */
    public record Report(Set<UUID> worlds, Map<String, Integer> rows, int residents, int owedToPlayers, List<String> stores,
        boolean storesKept) {
        /** Copies the collections. */
        public Report {
            worlds = Set.copyOf(worlds);
            rows = Map.copyOf(rows);
            stores = List.copyOf(stores);
        }
    }

    private VillagerWorldReset() {
    }

    /**
     * Reads Core's record of replaced worlds (API 3.11, {@code WorldIdentityService.replacements}: every replacement it has
     * seen, oldest first, kept across restarts): the held ids that are a replacement's previous id. A world Core first
     * records, or one whose id is unchanged, is in no replacement and keeps its data.
     *
     * @param replacements Core's answer
     * @return the port over it; a call Core does not answer fails, and nothing is cleared
     */
    public static Replacements fromCore(
        final java.util.function.Supplier<ai.epic.core.api.ApiResult<List<ai.epic.core.api.world.WorldReplacement>>> replacements
    ) {
        Objects.requireNonNull(replacements, "replacements");
        return held -> {
            final ai.epic.core.api.ApiResult<List<ai.epic.core.api.world.WorldReplacement>> answer = replacements.get();
            if (answer.value().isEmpty()) {
                throw new IOException("Core did not answer which worlds were replaced: " + answer.code());
            }
            final Set<UUID> replaced = new LinkedHashSet<>();
            answer.value().orElseThrow().stream().map(ai.epic.core.api.world.WorldReplacement::previousId)
                .filter(held::contains).forEach(replaced::add);
            return replaced;
        };
    }

    /**
     * Clears what Villagers keeps of every replaced world, and says so in one warning block.
     *
     * @param database the open database, before any store has loaded from it
     * @param folder the plugin's data folder
     * @param replacements Core's read of replaced worlds
     * @param logger the plugin's logger
     * @return what was cleared, empty when no world was replaced
     * @throws IOException when the held worlds cannot be read, the answer cannot be had, or the clearing fails; the
     *     database is then as it was
     */
    public static Optional<Report> run(
        final VillagerDatabase database, final Path folder, final Replacements replacements, final Logger logger
    ) throws IOException {
        Objects.requireNonNull(folder, "folder");
        final Set<UUID> held = database.read(VillagerWorldReset::heldWorlds);
        if (held.isEmpty()) {
            return Optional.empty();
        }
        final Set<UUID> replaced = new LinkedHashSet<>(replacements.replaced(Set.copyOf(held)));
        replaced.retainAll(held);
        if (replaced.isEmpty()) {
            return Optional.empty();
        }
        final Map<String, Integer> rows = new LinkedHashMap<>();
        final int[] residents = {0};
        final int[] owed = {0};
        final boolean everyWorld = replaced.containsAll(held);
        database.write(connection -> {
            publicationHistoryReset(connection,"resident_event");
            publicationHistoryReset(connection,"village_event");
            if (everyWorld) {
                // Every obligation to a player goes, a long-dead character's among them.
                try (PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM obligations WHERE player_id <> ''");
                    ResultSet counted = statement.executeQuery()) {
                    owed[0] = counted.next() ? counted.getInt(1) : 0;
                }
            }
            for (UUID world : replaced) {
                final Set<String> identities = identities(connection, world);
                residents[0] += count(connection, "SELECT COUNT(*) FROM residents WHERE world_id = ?", world.toString());
                if (!everyWorld) {
                    owed[0] += owedToPlayers(connection, identities);
                }
                for (String table : IDENTITY_TABLES) {
                    for (String identity : identities) {
                        rows.merge(table, delete(connection, "DELETE FROM " + table + " WHERE identity_id = ?", identity), Integer::sum);
                        if ("relation_standing".equals(table)) {
                            rows.merge(table, delete(connection, "DELETE FROM relation_standing WHERE other_id = ?", identity), Integer::sum);
                        }
                    }
                }
                final String prefix = world + ":%";
                rows.merge("trader_trips", delete(connection,
                    "DELETE FROM trader_trips WHERE home_village LIKE ? OR host_village LIKE ?", prefix, prefix), Integer::sum);
                for (String table : WORLD_TABLES) {
                    rows.merge(table, delete(connection, "DELETE FROM " + table + " WHERE world_id = ?", world.toString()), Integer::sum);
                }
                for (String table : VILLAGE_TABLES) {
                    rows.merge(table, delete(connection, "DELETE FROM " + table + " WHERE village_key LIKE ?", prefix), Integer::sum);
                }
                for (String table : PLOT_TABLES) {
                    rows.merge(table, delete(connection, "DELETE FROM " + table + " WHERE plot_key LIKE ?", prefix), Integer::sum);
                }
            }
            if (everyWorld) {
                // No world of Villagers' is left, so no character is: rows of one that died and was replaced long ago,
                // found in no resident, debt or trip, go too (the test server' pre-stop counts, 2026-11-15).
                for (String table : IDENTITY_TABLES) {
                    rows.merge(table, delete(connection, "DELETE FROM " + table), Integer::sum);
                }
            }
        });
        rows.values().removeIf(count -> count == 0);
        final List<String> removed = new ArrayList<>();
        if (everyWorld) {
            for (String store : STORES) {
                if (remove(folder.resolve(store))) {
                    removed.add(store);
                }
            }
        }
        final Report report = new Report(replaced, rows, residents[0], owed[0], removed, !everyWorld);
        logger.warning(block(report));
        return Optional.of(report);
    }

    /** A consumer at the old high-water must see replacement even when all event rows were cleared. */
    private static void publicationHistoryReset(final Connection connection,final String prefix) throws SQLException,IOException {
        final long head;
        try(var query=connection.prepareStatement("SELECT head FROM "+prefix+"_journal_state WHERE id=1");var row=query.executeQuery()) {
            if(!row.next()) { return; }
            head=row.getLong(1);
        }
        final long next;
        try { next=Math.addExact(head,1); }catch(ArithmeticException overflow){throw new IOException("Publication event reset cursor overflow.",overflow);}
        try(var insert=connection.prepareStatement("INSERT INTO "+prefix+"_gaps VALUES(?,'world_history_replaced')")) { insert.setLong(1,next);insert.executeUpdate(); }
        try(var update=connection.prepareStatement("UPDATE "+prefix+"_journal_state SET head=? WHERE id=1 AND head=?")) {
            update.setLong(1,next);update.setLong(2,head);if(update.executeUpdate()!=1){throw new SQLException("Publication event source changed during world reset.");}
        }
    }

    /** The world ids of every row Villagers holds: {@code world_id} columns and the world part of every village key. */
    private static Set<UUID> heldWorlds(final Connection connection) throws SQLException {
        final Set<UUID> held = new LinkedHashSet<>();
        for (String table : WORLD_TABLES) {
            collect(connection, "SELECT DISTINCT world_id FROM " + table, held);
        }
        for (String table : VILLAGE_TABLES) {
            collect(connection, "SELECT DISTINCT substr(village_key, 1, 36) FROM " + table, held);
        }
        collect(connection, "SELECT DISTINCT substr(home_village, 1, 36) FROM trader_trips", held);
        return held;
    }

    private static void collect(final Connection connection, final String sql, final Set<UUID> into) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql); ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                final String value = rows.getString(1);
                if (value != null) {
                    try {
                        into.add(UUID.fromString(value));
                    } catch (IllegalArgumentException notAnId) {
                        // A key that does not begin with a world id holds no world's data.
                    }
                }
            }
        }
    }

    /** The characters bound to a world: its residents, their replacements due, and its villages' traders. */
    private static Set<String> identities(final Connection connection, final UUID world) throws SQLException {
        final Set<String> identities = new LinkedHashSet<>();
        strings(connection, "SELECT identity_id FROM residents WHERE world_id = ?", world.toString(), identities);
        strings(connection, "SELECT replacement_id FROM replacement_debts WHERE world_id = ?", world.toString(), identities);
        strings(connection, "SELECT identity_id FROM trader_trips WHERE home_village LIKE ?", world + ":%", identities);
        return identities;
    }

    private static void strings(final Connection connection, final String sql, final String argument, final Set<String> into)
        throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, argument);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    into.add(rows.getString(1));
                }
            }
        }
    }

    private static int owedToPlayers(final Connection connection, final Set<String> identities) throws SQLException {
        int owed = 0;
        for (String identity : identities) {
            owed += count(connection, "SELECT COUNT(*) FROM obligations WHERE identity_id = ? AND player_id <> ''", identity);
        }
        return owed;
    }

    private static int count(final Connection connection, final String sql, final String argument) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, argument);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getInt(1) : 0;
            }
        }
    }

    private static int delete(final Connection connection, final String sql, final String... arguments) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < arguments.length; index++) {
                statement.setString(index + 1, arguments[index]);
            }
            return statement.executeUpdate();
        }
    }

    /** Removes a store, a folder with what it holds; whether there was one. */
    private static boolean remove(final Path path) throws IOException {
        if (!Files.exists(path)) {
            return false;
        }
        if (Files.isDirectory(path)) {
            final List<Path> inside;
            try (Stream<Path> walk = Files.walk(path)) {
                inside = walk.sorted(Comparator.reverseOrder()).toList();
            }
            for (Path file : inside) {
                Files.deleteIfExists(file);
            }
            return true;
        }
        return Files.deleteIfExists(path);
    }

    private static String block(final Report report) {
        final StringBuilder text = new StringBuilder("EpicAI Villagers: a new world has replaced ")
            .append(report.worlds().size() == 1 ? "the world " : "the worlds ").append(report.worlds())
            .append(" its villages lived in; everything Villagers kept of ")
            .append(report.worlds().size() == 1 ? "it" : "them").append(" is cleared.");
        text.append("\n  residents: ").append(report.residents());
        text.append("\n  obligations owed to players dropped: ").append(report.owedToPlayers());
        text.append("\n  rows deleted: ").append(report.rows());
        text.append("\n  stores removed: ").append(report.stores().isEmpty() ? "none" : report.stores());
        if (report.storesKept()) {
            text.append("\n  stores kept: another world's villages are still held, and the stores are not kept by world");
        }
        text.append("\n  config.yml, every setting and players' label choices are kept.");
        return text.toString();
    }
}
