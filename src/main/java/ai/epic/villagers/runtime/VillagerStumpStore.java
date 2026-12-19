package ai.epic.villagers.runtime;

import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Keeps the felled trees whose stumps still wait for a sapling in the {@code stumps} table of
 * {@link VillagerDatabase}, so a restart does not forget them and the woods are replanted (live
 * 2026-10-28: every restart cleared {@link VillagerForestWorkCoordinator}'s stumps, and none was
 * ever replanted).
 *
 * <p>Each row is one tree of one village, with its world, trunk, kind, height and stand cell.
 * {@link #save} replaces only the named village's rows, so a new stump touches one village. A row
 * this build cannot read is an {@link IOException}; the coordinator then starts with no stumps.
 * {@link #none} keeps nothing, for tests. {@link #savedTrees} is the same store over the
 * {@code saved_trees} table, where {@link VillagerSavedTrees} keeps each village's last woods read,
 * so a restart knows a village's trees before its woods are read again. Server-thread only.</p>
 */
public class VillagerStumpStore {
    private final VillagerDatabase database;
    private final String table;

    /**
     * Creates the store.
     *
     * @param database the open database
     */
    public VillagerStumpStore(final VillagerDatabase database) {
        this(database, "stumps");
    }

    private VillagerStumpStore(final VillagerDatabase database, final String table) {
        this.database = database;
        this.table = table;
    }

    /**
     * @param database the open database
     * @return the store of each village's last woods read, over the {@code saved_trees} table
     */
    public static VillagerStumpStore savedTrees(final VillagerDatabase database) {
        return new VillagerStumpStore(database, "saved_trees");
    }

    /** @return a store that keeps nothing */
    public static VillagerStumpStore none() {
        return new VillagerStumpStore(null) {
            @Override
            public Map<String, List<VillagerTree>> load() {
                return Map.of();
            }

            @Override
            public void save(final String villageKey, final List<VillagerTree> stumps) {
            }
        };
    }

    /**
     * Reads every stored stump.
     *
     * @return felled trees by village key
     * @throws IOException on an unreadable row
     */
    public Map<String, List<VillagerTree>> load() throws IOException {
        return this.database.read(connection -> {
            final Map<String, List<VillagerTree>> stumps = new LinkedHashMap<>();
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT village_key, world_id, x, base_y, z, kind, height, stand_x, stand_z FROM " + this.table + " ORDER BY rowid");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    final String key = row.getString("village_key");
                    try {
                        stumps.computeIfAbsent(key, ignored -> new ArrayList<>()).add(new VillagerTree(
                            UUID.fromString(row.getString("world_id")), row.getInt("x"), row.getInt("base_y"), row.getInt("z"),
                            VillagerTreeKind.valueOf(row.getString("kind")), row.getInt("height"), row.getInt("stand_x"),
                            row.getInt("stand_z")));
                    } catch (IllegalArgumentException malformed) {
                        throw new IOException("Malformed stump for village " + key + ".", malformed);
                    }
                }
            }
            return stumps;
        });
    }

    /**
     * Replaces one village's stored stumps.
     *
     * @param villageKey the village
     * @param stumps its felled trees waiting for a sapling; empty to keep none
     * @throws IOException when the rows cannot be written; the village keeps its earlier rows
     */
    public void save(final String villageKey, final List<VillagerTree> stumps) throws IOException {
        this.database.write(connection -> {
            try (PreparedStatement clear = connection.prepareStatement("DELETE FROM " + this.table + " WHERE village_key = ?")) {
                clear.setString(1, villageKey);
                clear.executeUpdate();
            }
            try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO " + this.table + " (village_key, world_id, x, base_y, z, kind, height, stand_x, stand_z)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                for (VillagerTree tree : stumps) {
                    insert.setString(1, villageKey);
                    insert.setString(2, tree.worldId().toString());
                    insert.setInt(3, tree.x());
                    insert.setInt(4, tree.baseY());
                    insert.setInt(5, tree.z());
                    insert.setString(6, tree.kind().name());
                    insert.setInt(7, tree.height());
                    insert.setInt(8, tree.standX());
                    insert.setInt(9, tree.standZ());
                    insert.executeUpdate();
                }
            }
        });
    }
}
