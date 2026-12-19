package ai.epic.villagers.runtime;

import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Keeps what {@link VillagerUnattendedGrowth} owes across a restart, in {@link VillagerDatabase}: each cell's span of
 * awake game ticks not yet given to Core ({@code growth_owed}), and the saplings the village's foresters planted, by
 * village and original physical receipt. The active position stays in {@code planted_saplings};
 * {@code sapling_growth_sources} retains completed and retired originals so a restart cannot rearm the old planting. {@link #saveOwed} replaces every owed row
 * at once, so a crash loses at most the time since the last save and nothing is credited twice. Server-thread only.
 */
public class VillagerGrowthStore {
    private final VillagerDatabase database;

    /** @param database the open database */
    public VillagerGrowthStore(final VillagerDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    /** @return a store that keeps nothing, for tests */
    public static VillagerGrowthStore none() {
        return new VillagerGrowthStore() {
            @Override
            public Map<VillagerUnattendedGrowth.Cell, Long> loadOwed() {
                return Map.of();
            }

            @Override
            public void saveOwed(final Map<VillagerUnattendedGrowth.Cell, Long> owed) {
            }

            @Override
            Map<VillagerUnattendedGrowth.Cell, Sapling> loadSaplings() {
                return Map.of();
            }

            @Override
            Adoption planted(final VillagerUnattendedGrowth.Cell cell, final Sapling source) {
                return Adoption.ACTIVE;
            }

            @Override
            void forgetSapling(final VillagerUnattendedGrowth.Cell cell, final Sapling source) {
            }
        };
    }

    private VillagerGrowthStore() {
        this.database = null;
    }

    /**
     * @return each cell's owed span in game ticks
     * @throws IOException when the table cannot be read
     */
    public Map<VillagerUnattendedGrowth.Cell, Long> loadOwed() throws IOException {
        return this.database.read(connection -> {
            final Map<VillagerUnattendedGrowth.Cell, Long> owed = new LinkedHashMap<>();
            try (PreparedStatement statement = connection.prepareStatement("SELECT world_id, x, y, z, span FROM growth_owed");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    owed.put(new VillagerUnattendedGrowth.Cell(UUID.fromString(row.getString("world_id")), row.getInt("x"), row.getInt("y"),
                        row.getInt("z")), row.getLong("span"));
                }
            }
            return owed;
        });
    }

    /**
     * Replaces every owed row.
     *
     * @param owed each cell's owed span
     * @throws IOException when the rows cannot be written
     */
    public void saveOwed(final Map<VillagerUnattendedGrowth.Cell, Long> owed) throws IOException {
        this.database.write(connection -> {
            try (PreparedStatement clear = connection.prepareStatement("DELETE FROM growth_owed")) {
                clear.executeUpdate();
            }
            try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO growth_owed (world_id, x, y, z, span) VALUES (?, ?, ?, ?, ?)")) {
                for (Map.Entry<VillagerUnattendedGrowth.Cell, Long> entry : owed.entrySet()) {
                    insert.setString(1, entry.getKey().worldId().toString());
                    insert.setInt(2, entry.getKey().x());
                    insert.setInt(3, entry.getKey().y());
                    insert.setInt(4, entry.getKey().z());
                    insert.setLong(5, entry.getValue());
                    insert.addBatch();
                }
                insert.executeBatch();
            }
        });
    }

    /** Species and actual native placement time come from a completed original forester receipt. */
    record Sapling(String village, String block, UUID request, Instant time) { }

    /** Result of incorporating one original into the current record for its position. */
    enum Adoption { ACTIVE, RETIRED, UNCHANGED }

    /** Reads only active plantings with an original species. Unmatched historical coordinates stay on disk. */
    Map<VillagerUnattendedGrowth.Cell, Sapling> loadSaplings() throws IOException {
        return this.database.read(connection -> {
            final Map<VillagerUnattendedGrowth.Cell, Sapling> saplings = new LinkedHashMap<>();
            try (var statement = connection.createStatement();
                var row = statement.executeQuery("SELECT * FROM sapling_growth_sources WHERE active=1")) {
                while (row.next()) {
                    saplings.put(position(row), source(row));
                }
            }
            return saplings;
        });
    }

    /** Records the original once, including an old receipt whose previously active coordinate is already gone. */
    Adoption planted(final VillagerUnattendedGrowth.Cell cell, final Sapling seed) throws IOException {
        final Adoption[] result = {Adoption.UNCHANGED};
        this.database.write(connection -> {
            final boolean legacy;
            try (var original = connection.prepareStatement("SELECT * FROM sapling_growth_sources WHERE request_id=?")) {
                original.setString(1, seed.request().toString());
                try (var row = original.executeQuery()) {
                    legacy = row.next();
                    if (legacy && row.getString("block_key") != null) {
                        if (!source(row).equals(seed) || !position(row).equals(cell)) {
                            throw new IOException("Conflicting original sapling receipt " + seed.request());
                        }
                        return;
                    }
                }
            }
            final boolean newer;
            try (var current = connection.prepareStatement("SELECT placed_second,placed_nano FROM sapling_growth_sources "
                + "WHERE world_id=? AND x=? AND y=? AND z=? ORDER BY placed_second DESC,placed_nano DESC LIMIT 1")) {
                bindPosition(current, cell);
                try (var row = current.executeQuery()) {
                    newer = !row.next() || seed.time().isAfter(Instant.ofEpochSecond(row.getLong(1), row.getInt(2)));
                }
            }
            final boolean active = newer && (!legacy || hasLegacyPlant(connection, cell, seed.village()));
            if (newer) {
                try (var retire = connection.prepareStatement("UPDATE sapling_growth_sources SET active=0 "
                    + "WHERE world_id=? AND x=? AND y=? AND z=? AND active=1")) {
                    bindPosition(retire, cell);
                    retire.executeUpdate();
                }
                clearOwed(connection, cell);
                result[0] = active ? Adoption.ACTIVE : Adoption.RETIRED;
            }
            try (var insert = connection.prepareStatement("INSERT OR REPLACE INTO sapling_growth_sources "
                + "(world_id,x,y,z,request_id,village_key,block_key,placed_second,placed_nano,active) VALUES (?,?,?,?,?,?,?,?,?,?)")) {
                bindPosition(insert, cell);
                insert.setString(5, seed.request().toString());
                insert.setString(6, seed.village());
                insert.setString(7, seed.block());
                insert.setLong(8, seed.time().getEpochSecond());
                insert.setInt(9, seed.time().getNano());
                insert.setBoolean(10, active);
                insert.executeUpdate();
            }
            if (active) {
                try (var insert = connection.prepareStatement("INSERT OR REPLACE INTO planted_saplings "
                    + "(world_id,x,y,z,village_key) VALUES (?,?,?,?,?)")) {
                    bindPosition(insert, cell);
                    insert.setString(5, seed.village());
                    insert.executeUpdate();
                }
            }
        });
        return result[0];
    }

    /** Retires precisely the original which no longer matches. Its receipt remains available for replay suppression. */
    void forgetSapling(final VillagerUnattendedGrowth.Cell cell, final Sapling source) throws IOException {
        this.database.write(connection -> {
            try (var update = connection.prepareStatement("UPDATE sapling_growth_sources SET active=0 "
                + "WHERE world_id=? AND x=? AND y=? AND z=? AND request_id=? AND active=1")) {
                bindPosition(update, cell);
                update.setString(5, source.request().toString());
                if (update.executeUpdate() == 0) {
                    return;
                }
            }
            try (var delete = connection.prepareStatement("DELETE FROM planted_saplings WHERE world_id=? AND x=? AND y=? AND z=?")) {
                bindPosition(delete, cell);
                delete.executeUpdate();
            }
            clearOwed(connection, cell);
        });
    }

    private static boolean hasLegacyPlant(Connection connection, VillagerUnattendedGrowth.Cell cell, String village) throws SQLException {
        try (var select = connection.prepareStatement("SELECT 1 FROM planted_saplings WHERE world_id=? AND x=? AND y=? AND z=? AND village_key=?")) {
            bindPosition(select, cell);
            select.setString(5, village);
            try (var row = select.executeQuery()) {
                return row.next();
            }
        }
    }

    private static void clearOwed(Connection connection, VillagerUnattendedGrowth.Cell cell) throws SQLException {
        try (var delete = connection.prepareStatement("DELETE FROM growth_owed WHERE world_id=? AND x=? AND y=? AND z=?")) {
            bindPosition(delete, cell);
            delete.executeUpdate();
        }
    }

    private static void bindPosition(PreparedStatement statement, VillagerUnattendedGrowth.Cell cell) throws SQLException {
        statement.setString(1, cell.worldId().toString());
        statement.setInt(2, cell.x());
        statement.setInt(3, cell.y());
        statement.setInt(4, cell.z());
    }

    private static VillagerUnattendedGrowth.Cell position(ResultSet row) throws SQLException {
        return new VillagerUnattendedGrowth.Cell(UUID.fromString(row.getString("world_id")), row.getInt("x"), row.getInt("y"), row.getInt("z"));
    }

    private static Sapling source(ResultSet row) throws SQLException {
        return new Sapling(row.getString("village_key"), row.getString("block_key"), UUID.fromString(row.getString("request_id")),
            Instant.ofEpochSecond(row.getLong("placed_second"), row.getInt("placed_nano")));
    }
}
