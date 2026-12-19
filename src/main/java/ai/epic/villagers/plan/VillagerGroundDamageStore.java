package ai.epic.villagers.plan;

import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Stores positively witnessed explosion (a creeper's or any other destructive one) and Enderman terrain losses and player edit precedence for
 * {@link ai.epic.villagers.runtime.VillagerGroundDamage}. Ordinary server-thread reads and writes
 * use {@link VillagerDatabase}. Each player veto and removal of active work at its world block
 * coordinate commit in one transaction. A failed physical approach or a refused placement records the world game tick
 * and how many such failures the cell has had in a row on the surviving mob claim, so deleting or replacing that row
 * also ends its retry delay and its count. Legacy mixed-cause ground rows remain historical data.
 */
public final class VillagerGroundDamageStore {
    /** The two native removal events that can authorize a new repair. */
    public enum Cause {
        /** A creeper's destructive blast. */
        CREEPER,
        /** An Enderman taking a block. */
        ENDERMAN,
        /** Any other destructive explosion: TNT, a bed or respawn anchor, a fireball, a wither. */
        EXPLOSION
    }

    /** A physical coordinate shared by every village operating in the same world. */
    public record Position(UUID world, int x, int y, int z) {
        /** Requires an identified world. */
        public Position {
            Objects.requireNonNull(world, "world");
        }
    }

    /**
     * One emptied cell.
     *
     * @param worldId its world
     * @param x block x
     * @param y block y
     * @param z block z
     * @param blockData the original native state when persisted, or the selected material in a repair view
     * @param approachFailedTick world game tick of the last confirmed approach failure or refused placement, or -1
     *     before any
     * @param approachFailures how many such failures the cell has had in a row; 0 before any, and in a row saved
     *     before the count was kept
     */
    public record Cell(UUID worldId, int x, int y, int z, String blockData, long approachFailedTick, int approachFailures) {
        /** An original block or material projection without a recorded approach failure. */
        public Cell(final UUID worldId, final int x, final int y, final int z, final String blockData) {
            this(worldId, x, y, z, blockData, -1L, 0);
        }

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
    public VillagerGroundDamageStore(final VillagerDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    /**
     * Reads the original native block data from each surviving witnessed event.
     *
     * @return cells by village key, in the order kept
     * @throws IOException on an unreadable row
     */
    public Map<String, List<Cell>> load() throws IOException {
        return this.database.read(connection -> {
            final Map<String, List<Cell>> cells = new LinkedHashMap<>();
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT village_key, world_id, x, y, z, original_block_data, approach_failed_tick, approach_failures FROM mob_ground_damage AS d WHERE NOT EXISTS (SELECT 1 FROM player_ground_edits AS p"
                    + " WHERE p.world_id=d.world_id AND p.x=d.x AND p.y=d.y AND p.z=d.z) ORDER BY d.rowid");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    final String key = row.getString("village_key");
                    try {
                        cells.computeIfAbsent(key, ignored -> new ArrayList<>()).add(new Cell(
                            UUID.fromString(row.getString("world_id")), row.getInt("x"), row.getInt("y"), row.getInt("z"),
                            row.getString("original_block_data"), row.getLong("approach_failed_tick"),
                            row.getInt("approach_failures")));
                    } catch (IllegalArgumentException malformed) {
                        throw new IOException("Malformed ground damage for village " + key + ".", malformed);
                    }
                }
            }
            return cells;
        });
    }

    /**
     * Keeps witnessed cells of a village; an existing original stays first and a player veto wins.
     *
     * @param villageKey the village
     * @param cells the cells
     * @param cause the witnessed removal
     * @return the new rows committed for this village
     * @throws IOException when the rows cannot be written
     */
    public List<Cell> add(final String villageKey, final List<Cell> cells, final Cause cause) throws IOException {
        final List<Cell> accepted = new ArrayList<>();
        this.database.write(connection -> {
            try (PreparedStatement insert = connection.prepareStatement(
                """
                INSERT OR IGNORE INTO mob_ground_damage (village_key, world_id, x, y, z, original_block_data, cause)
                SELECT ?1, ?2, ?3, ?4, ?5, ?6, ?7 WHERE NOT EXISTS
                    (SELECT 1 FROM player_ground_edits WHERE world_id=?2 AND x=?3 AND y=?4 AND z=?5)
                """)) {
                for (Cell cell : cells) {
                    insert.setString(1, villageKey);
                    insert.setString(2, cell.worldId().toString());
                    insert.setInt(3, cell.x());
                    insert.setInt(4, cell.y());
                    insert.setInt(5, cell.z());
                    insert.setString(6, cell.blockData());
                    insert.setString(7, cause.name());
                    if (insert.executeUpdate() == 1) {
                        accepted.add(cell);
                    }
                }
            }
        });
        return accepted;
    }

    /**
     * Marks only a surviving mob row after its runtime owner matched the original claim by identity.
     * @param village village that witnessed the removal
     * @param cell matching physical claim
     * @param gameTick world game tick when the submitted request actually ended or was refused
     * @param failures how many such failures the cell has now had in a row, which sets how long it waits
     * @throws IOException when the write fails
     */
    public void approachFailed(final String village, final Cell cell, final long gameTick, final int failures) throws IOException {
        this.database.write(connection -> {
            try (var statement = connection.prepareStatement(
                "UPDATE mob_ground_damage SET approach_failed_tick=?, approach_failures=? WHERE village_key=? AND world_id=? AND x=? AND y=? AND z=?")) {
                statement.setLong(1, gameTick);
                statement.setInt(2, failures);
                statement.setString(3, village);
                statement.setString(4, cell.worldId().toString());
                statement.setInt(5, cell.x());
                statement.setInt(6, cell.y());
                statement.setInt(7, cell.z());
                if (statement.executeUpdate() != 1) throw new IOException("Original mob damage row is missing");
            }
        });
    }

    /** Restores every protected coordinate or throws before returning a partial set. */
    public Set<Position> playerEdits() throws IOException {
        return this.database.read(connection -> {
            final Set<Position> edited = new HashSet<>();
            try (var query = connection.prepareStatement("SELECT world_id, x, y, z FROM player_ground_edits");
                    var rows = query.executeQuery()) {
                while (rows.next()) {
                    try {
                        edited.add(new Position(UUID.fromString(rows.getString(1)), rows.getInt(2),
                            rows.getInt(3), rows.getInt(4)));
                    } catch (IllegalArgumentException malformed) {
                        throw new IOException("Malformed world in player ground edits.", malformed);
                    }
                }
            }
            return edited;
        });
    }

    /** Records a real player edit and withdraws every village's active mob-damage claim at that coordinate. */
    public void playerEdited(final Position at) throws IOException {
        this.database.write(connection -> {
            try (var mark = connection.prepareStatement(
                    "INSERT OR IGNORE INTO player_ground_edits (world_id,x,y,z) VALUES (?,?,?,?)");
                    var remove = connection.prepareStatement(
                    "DELETE FROM mob_ground_damage WHERE world_id=? AND x=? AND y=? AND z=?")) {
                for (var statement : List.of(mark, remove)) {
                    statement.setString(1, at.world().toString());
                    statement.setInt(2, at.x());
                    statement.setInt(3, at.y());
                    statement.setInt(4, at.z());
                    statement.executeUpdate();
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
                "DELETE FROM mob_ground_damage WHERE village_key = ? AND x = ? AND y = ? AND z = ?")) {
                delete.setString(1, villageKey);
                delete.setInt(2, x);
                delete.setInt(3, y);
                delete.setInt(4, z);
                delete.executeUpdate();
            }
        });
    }

    /**
     * Drops every cell of a village.
     *
     * @param villageKey the village
     * @throws IOException when the rows cannot be removed
     */
    public void forget(final String villageKey) throws IOException {
        this.database.write(connection -> {
            try (PreparedStatement delete = connection.prepareStatement("DELETE FROM mob_ground_damage WHERE village_key = ?")) {
                delete.setString(1, villageKey);
                delete.executeUpdate();
            }
        });
    }
}
