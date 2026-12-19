package ai.epic.villagers.mining;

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
 * Keeps every village's dirt pits in the {@code dirt_pits} table of {@link VillagerDatabase}, so a
 * restart neither moves a pit nor digs its cells again.
 *
 * <p>Each row holds a pit's number within its village (0 for its first), its world, the corner and
 * surface height that name its square ({@link VillagerDirtPitLayout}), the index of its next cell,
 * how many cells of the layer under way were really dug, and whether it is spent. A pit topped by sand instead of dirt
 * also has a row in {@code dirt_pit_tops} naming its top block; a pit without one is a dirt pit. {@link #save}
 * writes one pit's rows, the cost of a dug block. Server-thread only.</p>
 */
public final class VillagerDirtPitStore {
    /**
     * One pit.
     *
     * @param number its number within its village, 0 for the first
     * @param worldId its world
     * @param x the corner's x, the lowest of the square
     * @param z the corner's z, the lowest of the square
     * @param surfaceY the height of the ground's top block when it was sited
     * @param next the index of the next cell in digging order
     * @param layerDug cells of the layer under way that were dug, not passed
     * @param spent whether nothing more is dug here
     * @param top the block the pit was topped by when sited, the drop of its own ground and its top layer's fill:
     *     {@link VillagerDirtPitLayout#DROP} for a dirt pit, sand or red sand for one where its village has no dirt ground
     */
    public record Pit(int number, UUID worldId, int x, int z, int surfaceY, int next, int layerDug, boolean spent, String top) {
        /** Validates the world and top. */
        public Pit {
            Objects.requireNonNull(worldId, "worldId");
            Objects.requireNonNull(top, "top");
        }

        /** @return the pit with other progress */
        public Pit with(final int nextCell, final int dugInLayer, final boolean nowSpent) {
            return new Pit(this.number, this.worldId, this.x, this.z, this.surfaceY, nextCell, dugInLayer, nowSpent, this.top);
        }

        /** @return whether it is topped by dirt, the kind every pit was before sand pits */
        public boolean dirt() {
            return VillagerDirtPitLayout.DROP.equals(this.top);
        }
    }

    private final VillagerDatabase database;

    /**
     * Creates the store.
     *
     * @param database the open database
     */
    public VillagerDirtPitStore(final VillagerDatabase database) {
        this.database = Objects.requireNonNull(database, "database");
    }

    /**
     * Reads every stored pit.
     *
     * @return each village's pits in the order they were sited
     * @throws IOException on a failed read
     */
    public Map<String, List<Pit>> load() throws IOException {
        return this.database.read(connection -> {
            final Map<String, List<Pit>> pits = new LinkedHashMap<>();
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT p.village_key, p.number, p.world_id, p.x, p.z, p.surface_y, p.next_cell, p.layer_dug, p.spent, t.top"
                    + " FROM dirt_pits p LEFT JOIN dirt_pit_tops t ON t.village_key = p.village_key AND t.number = p.number"
                    + " ORDER BY p.village_key, p.number");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    pits.computeIfAbsent(row.getString("village_key"), ignored -> new ArrayList<>()).add(new Pit(
                        row.getInt("number"), UUID.fromString(row.getString("world_id")), row.getInt("x"), row.getInt("z"),
                        row.getInt("surface_y"), row.getInt("next_cell"), row.getInt("layer_dug"), row.getBoolean("spent"),
                        Objects.requireNonNullElse(row.getString("top"), VillagerDirtPitLayout.DROP)));
                }
            }
            return pits;
        });
    }

    /**
     * Writes one pit.
     *
     * @param villageKey the village
     * @param pit its pit
     * @throws IOException when the row cannot be written
     */
    public void save(final String villageKey, final Pit pit) throws IOException {
        this.database.write(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "INSERT OR REPLACE INTO dirt_pits (village_key, number, world_id, x, z, surface_y, next_cell, layer_dug, spent)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                statement.setString(1, villageKey);
                statement.setInt(2, pit.number());
                statement.setString(3, pit.worldId().toString());
                statement.setInt(4, pit.x());
                statement.setInt(5, pit.z());
                statement.setInt(6, pit.surfaceY());
                statement.setInt(7, pit.next());
                statement.setInt(8, pit.layerDug());
                statement.setBoolean(9, pit.spent());
                statement.executeUpdate();
            }
            if (!pit.dirt()) {
                try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT OR REPLACE INTO dirt_pit_tops (village_key, number, top) VALUES (?, ?, ?)")) {
                    statement.setString(1, villageKey);
                    statement.setInt(2, pit.number());
                    statement.setString(3, pit.top());
                    statement.executeUpdate();
                }
            }
        });
    }
}
