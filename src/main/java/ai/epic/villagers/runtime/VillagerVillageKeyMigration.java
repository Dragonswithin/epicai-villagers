package ai.epic.villagers.runtime;

import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerWorldReset;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Moves what a village wrote under an earlier key to the key it keeps, once, at enable and before any store loads
 * (Minds, as director, 2026-11-15: on the new world the first village took four keys in three minutes as its beds
 * filled, a key then being its smallest bed key, and the test server' read found its wall under the first, a dirt pit, a
 * water place and 44 to 49 woods rows under each earlier one, and its quarry under two).
 *
 * <p>An earlier key of a village was always one of its own beds' slot keys. {@link #run} reads every resident's bed,
 * gives each its kept key through {@link VillagerVillageClusterSupport#recordClusterKeys} (the {@link VillagerVillageKeys}
 * memory must be set), and for every bed whose slot key is not its village's key moves the rows written under that slot
 * key to the village's, in one transaction. A table holding one row a village ({@link #SINGLE}) keeps the kept key's
 * row where it has one and drops the earlier, but a second quarry becomes one of the village's retired quarries, its
 * pit and stairs being dug in the world; a woods read under an earlier key is dropped where the kept key has its own,
 * since the newer read stands for the same trees; dirt pits are renumbered after the kept key's own; every other row is
 * moved, one the kept key already holds at the same place being dropped. Trader trips to or from an earlier key are
 * turned to the kept one. Of two wall plans the kept key's survives: it was drawn round every bed the village now has,
 * where an earlier one was drawn round some of them, and how much of either is built is not kept but read from the world,
 * where what an earlier plan's builders set stands and the kept plan's builders pass a cell that holds a building's
 * block (villagers-review on ec8f67e asked for the more built or a merge; a merge of two rings drawn round different
 * beds is no wall). Of two quarries the kept key's survives, being the one the village digs now; the other was dug
 * too, so it stays as a retired quarry, whose pit is kept clear and whose stairs are a way up; that quarry's stairs row
 * and iron branch row are dropped with it. A village's mountain iron row ({@code mountain_trips}) is one row a village
 * too: the kept key's survives. One line a village gives
 * its counts; rows under a key no present bed or village has, a village whose beds are all gone, are left alone with a
 * warning. A village whose beds were never re-keyed moves nothing. The half of a split village that takes a new key
 * ({@code VillagerVillageClusterSupport}) moves nothing either: the village's works stay with its larger half.
 * Server-thread only, at enable.</p>
 */
public final class VillagerVillageKeyMigration {
    /** Tables holding one row a village, by {@code village_key}. */
    static final Set<String> SINGLE = Set.of("quarries", "walls", "village_plans", "quarry_stairs", "quarry_branches", "mountain_trips", "farm_frame_waits", "village_names",
        "relief_set_out", "relief_sent_from", "garden_plans", "farm_water_places");
    /** A cache the kept key's own read supersedes. */
    static final Set<String> SUPERSEDED = Set.of("saved_trees");
    /** Tables numbered within a village. */
    static final Set<String> NUMBERED = Set.of("dirt_pits", "dirt_pit_tops");

    /**
     * What was moved.
     *
     * @param villages villages that had rows under an earlier key
     * @param rows rows moved or merged, by table
     */
    public record Report(int villages, Map<String, Integer> rows) {
        /** Copies the map. */
        public Report {
            rows = Map.copyOf(rows);
        }
    }

    private VillagerVillageKeyMigration() {
    }

    /**
     * @param database the open database, before any store loads from it
     * @param logger the plugin's logger
     * @return what was moved, empty when nothing was
     * @throws IOException when the residents cannot be read or the move fails, which leaves every row where it was
     */
    public static Optional<Report> run(final VillagerDatabase database, final Logger logger) throws IOException {
        final List<VillageBedOwnerKey> beds = database.read(VillagerVillageKeyMigration::beds);
        final Map<String, String> keys = VillagerVillageClusterSupport.recordClusterKeys(beds);
        final Map<String, String> earlier = new LinkedHashMap<>();
        keys.forEach((bed, key) -> {
            if (!bed.equals(key)) {
                earlier.put(bed, key);
            }
        });
        final Map<String, Map<String, Integer>> byVillage = new java.util.TreeMap<>();
        final Map<String, Integer> unclaimed = new java.util.TreeMap<>();
        database.write(connection -> {
            for (Map.Entry<String, String> move : earlier.entrySet()) {
                migrate(connection, move.getKey(), move.getValue(), byVillage.computeIfAbsent(move.getValue(), ignored -> new LinkedHashMap<>()));
            }
            // Rows under a key that is no present bed's and no village's: a village whose beds are all gone. Left alone.
            final Set<String> known = new java.util.HashSet<>(keys.keySet());
            known.addAll(keys.values());
            for (String table : VillagerWorldReset.VILLAGE_TABLES) {
                if ("village_keys".equals(table)) {
                    continue;
                }
                try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT village_key, COUNT(*) FROM " + table + " GROUP BY village_key"); ResultSet row = statement.executeQuery()) {
                    while (row.next()) {
                        if (!known.contains(row.getString(1))) {
                            unclaimed.merge(row.getString(1), row.getInt(2), Integer::sum);
                        }
                    }
                }
            }
        });
        byVillage.values().forEach(rows -> rows.values().removeIf(count -> count == 0));
        byVillage.values().removeIf(Map::isEmpty);
        if (!unclaimed.isEmpty()) {
            logger.warning("EpicAI Villagers keeps rows under " + unclaimed.size() + " village keys no present bed or village has, and"
                + " leaves them alone: " + unclaimed + ".");
        }
        if (byVillage.isEmpty()) {
            return Optional.empty();
        }
        final Map<String, Integer> rows = new LinkedHashMap<>();
        byVillage.forEach((village, moved) -> {
            moved.forEach((table, count) -> rows.merge(table, count, Integer::sum));
            logger.info("EpicAI Villagers moved village " + village + "'s rows from its earlier keys to the key it keeps: " + moved + ".");
        });
        return Optional.of(new Report(byVillage.size(), rows));
    }

    private static List<VillageBedOwnerKey> beds(final Connection connection) throws SQLException {
        final List<VillageBedOwnerKey> beds = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT world_id, bed_x, bed_y, bed_z, profession, gender FROM residents"); ResultSet row = statement.executeQuery()) {
            while (row.next()) {
                beds.add(new VillageBedOwnerKey(UUID.fromString(row.getString(1)), row.getInt(2), row.getInt(3), row.getInt(4),
                    row.getString(5), row.getString(6)));
            }
        }
        return beds;
    }

    private static void migrate(final Connection connection, final String from, final String to, final Map<String, Integer> rows)
        throws SQLException {
        boolean retired = false;
        for (String table : VillagerWorldReset.VILLAGE_TABLES) {
            if ("village_keys".equals(table) || count(connection, table, from) == 0) {
                continue;
            }
            final int moved;
            if (("quarry_stairs".equals(table) || "quarry_branches".equals(table)) && retired) {
                // The stairs of a quarry kept as retired, and its iron branch, went with it.
                moved = update(connection, "DELETE FROM " + table + " WHERE village_key = ?", from);
            } else if (SINGLE.contains(table)) {
                if (count(connection, table, to) == 0) {
                    moved = update(connection, "UPDATE " + table + " SET village_key = ? WHERE village_key = ?", to, from);
                } else {
                    if ("quarries".equals(table)) {
                        retire(connection, from, to);
                        retired = true;
                    }
                    moved = update(connection, "DELETE FROM " + table + " WHERE village_key = ?", from);
                }
            } else if (SUPERSEDED.contains(table)) {
                moved = count(connection, table, to) == 0
                    ? update(connection, "UPDATE " + table + " SET village_key = ? WHERE village_key = ?", to, from)
                    : update(connection, "DELETE FROM " + table + " WHERE village_key = ?", from);
            } else if (NUMBERED.contains(table)) {
                // Pits are renumbered with their tops; a top left with no pit of its own is dropped, so that no orphan can
                // stop the move at every start (villagers-review on ec8f67e).
                moved = "dirt_pits".equals(table) ? renumber(connection, from, to)
                    : update(connection, "DELETE FROM dirt_pit_tops WHERE village_key = ?", from);
            } else {
                moved = update(connection, "UPDATE OR IGNORE " + table + " SET village_key = ? WHERE village_key = ?", to, from);
                update(connection, "DELETE FROM " + table + " WHERE village_key = ?", from);
            }
            rows.merge(table, moved, Integer::sum);
        }
        for (String table : VillagerWorldReset.PLOT_TABLES) {
            final int moved;
            try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE OR IGNORE " + table + " SET plot_key = ? || substr(plot_key, ?) WHERE substr(plot_key, 1, ?) = ?")) {
                statement.setString(1, to);
                statement.setInt(2, from.length() + 1);
                statement.setInt(3, from.length() + 1);
                statement.setString(4, from + "|");
                moved = statement.executeUpdate();
            }
            try (PreparedStatement statement = connection.prepareStatement("DELETE FROM " + table + " WHERE substr(plot_key, 1, ?) = ?")) {
                statement.setInt(1, from.length() + 1);
                statement.setString(2, from + "|");
                statement.executeUpdate();
            }
            rows.merge(table, moved, Integer::sum);
        }
        rows.merge("trader_trips", update(connection, "UPDATE trader_trips SET home_village = ? WHERE home_village = ?", to, from)
            + update(connection, "UPDATE trader_trips SET host_village = ? WHERE host_village = ?", to, from), Integer::sum);
    }

    /** A second quarry of a village, dug in the world, is kept as one it left: for its pit's keep-clear and its stairs' way up. */
    private static void retire(final Connection connection, final String from, final String to) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "INSERT INTO retired_quarries (village_key, x, z, surface_y, bottom_y, first_direction, stairs)"
                + " SELECT ?, q.x, q.z, q.surface_y, q.bottom_y, COALESCE(s.first_direction, q.direction), COALESCE(s.stairs, 1 << q.direction)"
                + " FROM quarries q LEFT JOIN quarry_stairs s ON s.village_key = q.village_key WHERE q.village_key = ?")) {
            statement.setString(1, to);
            statement.setString(2, from);
            statement.executeUpdate();
        }
    }

    /** Moves an earlier key's dirt pits after the kept key's own numbers, their tops with them. */
    private static int renumber(final Connection connection, final String from, final String to) throws SQLException {
        int next = 0;
        try (PreparedStatement statement = connection.prepareStatement("SELECT MAX(COALESCE((SELECT MAX(number) FROM dirt_pits"
            + " WHERE village_key = ?), 0), COALESCE((SELECT MAX(number) FROM dirt_pit_tops WHERE village_key = ?), 0))")) {
            statement.setString(1, to);
            statement.setString(2, to);
            try (ResultSet row = statement.executeQuery()) {
                next = row.next() ? row.getInt(1) : 0;
            }
        }
        final List<Integer> numbers = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("SELECT number FROM dirt_pits WHERE village_key = ? ORDER BY number")) {
            statement.setString(1, from);
            try (ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    numbers.add(row.getInt(1));
                }
            }
        }
        for (int number : numbers) {
            next++;
            for (String table : List.of("dirt_pits", "dirt_pit_tops")) {
                try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE OR IGNORE " + table + " SET village_key = ?, number = ? WHERE village_key = ? AND number = ?")) {
                    statement.setString(1, to);
                    statement.setInt(2, next);
                    statement.setString(3, from);
                    statement.setInt(4, number);
                    statement.executeUpdate();
                }
            }
        }
        // Whatever a clash left under the earlier key goes, so the move never fails on it.
        for (String table : List.of("dirt_pits", "dirt_pit_tops")) {
            update(connection, "DELETE FROM " + table + " WHERE village_key = ?", from);
        }
        return numbers.size();
    }

    private static int count(final Connection connection, final String table, final String key) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM " + table + " WHERE village_key = ?")) {
            statement.setString(1, key);
            try (ResultSet row = statement.executeQuery()) {
                return row.next() ? row.getInt(1) : 0;
            }
        }
    }

    private static int update(final Connection connection, final String sql, final String... arguments) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < arguments.length; index++) {
                statement.setString(index + 1, arguments[index]);
            }
            return statement.executeUpdate();
        }
    }
}
