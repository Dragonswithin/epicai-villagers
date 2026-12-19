package ai.epic.villagers.plan;

import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Stores the witnessed damage to each village's recorded plan that is not yet put back, in the
 * {@code plan_damage} table of {@link VillagerDatabase}, so a restart does not forget a broken house,
 * door or path ("All the village built": "Keep house, door and path damage across
 * restarts").
 *
 * <p>A row is one plan cell a creeper blast, an Enderman pickup or a door-breaking zombie emptied,
 * with the block data the plan records there. {@code ai.epic.villagers.runtime.VillagerVillagePlans}
 * owns the claims and mirrors them here through {@code VillagerPlanDamageJournal}: a row is added
 * when the damage is admitted, every row is read at start, and a row is removed when its cell is
 * mended, found whole or replaced, edited by a player, or no longer recorded by a tracked piece. A
 * row grants nothing by itself; the owner checks it against the plan and the world again before any
 * repair. Rows go with their world or village through {@code VillagerWorldReset}'s table lists.
 * Server-thread only; each call is one transaction.</p>
 */
public final class VillagerPlanDamageStore {
    /**
     * One damaged plan cell.
     *
     * @param worldId its world
     * @param x block x
     * @param y block y
     * @param z block z
     * @param blockData the block data the plan records there
     */
    public record Cell(UUID worldId, int x, int y, int z, String blockData) {
        /** Requires the parts. */
        public Cell {
            Objects.requireNonNull(worldId, "worldId");
            Objects.requireNonNull(blockData, "blockData");
        }
    }

    private final VillagerDatabase database;

    /**
     * Creates the store.
     *
     * @param database the open database
     */
    public VillagerPlanDamageStore(final VillagerDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    /**
     * Reads every kept cell.
     *
     * @return cells by village key, in the order kept
     * @throws IOException on an unreadable row
     */
    public Map<String, List<Cell>> load() throws IOException {
        return this.database.read(connection -> {
            final Map<String, List<Cell>> cells = new LinkedHashMap<>();
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT village_key, world_id, x, y, z, original_block_data FROM plan_damage ORDER BY rowid");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    final String key = row.getString("village_key");
                    try {
                        cells.computeIfAbsent(key, ignored -> new ArrayList<>()).add(new Cell(
                            UUID.fromString(row.getString("world_id")), row.getInt("x"), row.getInt("y"), row.getInt("z"),
                            row.getString("original_block_data")));
                    } catch (IllegalArgumentException malformed) {
                        throw new IOException("Malformed plan damage for village " + key + ".", malformed);
                    }
                }
            }
            return cells;
        });
    }

    /**
     * Keeps cells of a village; a cell kept before takes the newer block data.
     *
     * @param villageKey the village
     * @param cells the cells
     * @throws IOException when the rows cannot be written; none is then kept
     */
    public void add(final String villageKey, final List<Cell> cells) throws IOException {
        this.database.write(connection -> {
            try (PreparedStatement insert = connection.prepareStatement(
                "INSERT OR REPLACE INTO plan_damage (village_key, world_id, x, y, z, original_block_data) VALUES (?, ?, ?, ?, ?, ?)")) {
                for (Cell cell : cells) {
                    insert.setString(1, villageKey);
                    insert.setString(2, cell.worldId().toString());
                    insert.setInt(3, cell.x());
                    insert.setInt(4, cell.y());
                    insert.setInt(5, cell.z());
                    insert.setString(6, cell.blockData());
                    insert.executeUpdate();
                }
            }
        });
    }

    /**
     * Drops one cell of a village.
     *
     * @param villageKey the village
     * @param x block x
     * @param y block y
     * @param z block z
     * @throws IOException when the row cannot be removed
     */
    public void remove(final String villageKey, final int x, final int y, final int z) throws IOException {
        this.database.write(connection -> {
            try (PreparedStatement delete = connection.prepareStatement(
                "DELETE FROM plan_damage WHERE village_key = ? AND x = ? AND y = ? AND z = ?")) {
                delete.setString(1, villageKey);
                delete.setInt(2, x);
                delete.setInt(3, y);
                delete.setInt(4, z);
                delete.executeUpdate();
            }
        });
    }
}
