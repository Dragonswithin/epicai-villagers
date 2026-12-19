package ai.epic.villagers.population;

import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Keeps the places where a mob killed a resident and that no resident has since seen clear, in the
 * {@code death_places} table of {@link VillagerDatabase}, for the runtime's
 * {@code VillagerDeathPlaces}. They must outlive a restart: live 2026-11-12 on the test server a restart
 * thirteen minutes after a death cleared everything Villagers remembered of it, and a replacement
 * appeared in the house where the zombie still stood.
 *
 * <p>The few rows are read once ({@link #load}) and rewritten whole whenever the set changes
 * ({@link #replace}). {@link #none} keeps nothing, for tests. Not thread-safe; used on the server
 * thread.</p>
 */
public class VillagerDeathPlaceStore {
    private final VillagerDatabase database;

    /**
     * Creates the store.
     *
     * @param database Villagers' database, or null to keep nothing
     */
    public VillagerDeathPlaceStore(final VillagerDatabase database) {
        this.database = database;
    }

    /** @return a store that keeps nothing */
    public static VillagerDeathPlaceStore none() {
        return new VillagerDeathPlaceStore(null);
    }

    /**
     * Reads every stored place.
     *
     * @return the places, in the order stored
     * @throws IOException when the table cannot be read or a row cannot be understood
     */
    public List<Row> load() throws IOException {
        if (this.database == null) {
            return List.of();
        }
        return this.database.read(connection -> {
            final List<Row> rows = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT world_id, x, y, z, until_full_time FROM death_places ORDER BY rowid");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    try {
                        rows.add(new Row(UUID.fromString(row.getString("world_id")), row.getDouble("x"), row.getDouble("y"),
                            row.getDouble("z"), row.getLong("until_full_time")));
                    } catch (IllegalArgumentException malformed) {
                        throw new IOException("A stored death place cannot be read: " + malformed.getMessage(), malformed);
                    }
                }
            }
            return rows;
        });
    }

    /**
     * Stores the places as they now stand, in place of every earlier row.
     *
     * @param rows the places still held
     * @throws IOException when they cannot be written
     */
    public void replace(final List<Row> rows) throws IOException {
        if (this.database == null) {
            return;
        }
        this.database.write(connection -> {
            try (PreparedStatement delete = connection.prepareStatement("DELETE FROM death_places")) {
                delete.executeUpdate();
            }
            try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO death_places (world_id, x, y, z, until_full_time) VALUES (?, ?, ?, ?, ?)")) {
                for (Row row : rows) {
                    insert.setString(1, row.worldId().toString());
                    insert.setDouble(2, row.x());
                    insert.setDouble(3, row.y());
                    insert.setDouble(4, row.z());
                    insert.setLong(5, row.untilFullTime());
                    insert.executeUpdate();
                }
            }
        });
    }

    /**
     * One place a mob killed a resident at.
     *
     * @param worldId the world
     * @param x where the resident stood
     * @param y where the resident stood
     * @param z where the resident stood
     * @param untilFullTime the world's full time at which the place is given up, seen clear or not
     */
    public record Row(UUID worldId, double x, double y, double z, long untilFullTime) {
        /** Validates the world. */
        public Row {
            Objects.requireNonNull(worldId, "worldId");
        }
    }
}
