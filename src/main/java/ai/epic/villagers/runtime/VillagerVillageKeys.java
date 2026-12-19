package ai.epic.villagers.runtime;

import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.logging.Logger;

/**
 * Keeps which village each bed belongs to in the {@code village_keys} table, so a village's key stays as beds join it
 * or leave it (Minds, as director, 2026-11-15: the new world's first village took four keys in three minutes as its
 * beds filled, the second five, since a key was its smallest bed key; each key change left the village's wall, dirt
 * pits, water place and woods read under an earlier key, and a quarry under two).
 *
 * <p>{@link VillagerVillageClusterSupport#clusterKeys} asks it for each bed's kept key ({@link #keyOf}): a kept bed keeps
 * its key, a new bed takes its nearest kept neighbour's, and a group of beds none of which is kept, a new village, its
 * smallest bed key, as before, which a world's first start of this build so gives every village it already had. Two
 * villages that grow into each other keep their own keys. A kept village split in two keeps its key in its larger half,
 * and the other half's beds are kept under a new key, said in a line. The roster's pass records every bed's key
 * ({@link #record}), writing only a bed whose key is new or so changed. Rows a village wrote under an earlier key before
 * this build are moved to its kept key once, at enable ({@link VillagerVillageKeyMigration}). Loaded once at start;
 * written on the server thread, a few rows at most, as beds are first seen. Server-thread only.</p>
 */
public final class VillagerVillageKeys implements VillagerVillageClusterSupport.KeyMemory {
    private final VillagerDatabase database;
    private final Logger logger;
    private final Map<String, String> keys = new HashMap<>();

    private VillagerVillageKeys(final VillagerDatabase database, final Logger logger) {
        this.database = Objects.requireNonNull(database, "database");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Loads every kept bed's village key.
     *
     * @param database the open database
     * @param logger the plugin's logger
     * @return the memory
     * @throws IOException when the table cannot be read
     */
    public static VillagerVillageKeys load(final VillagerDatabase database, final Logger logger) throws IOException {
        final VillagerVillageKeys memory = new VillagerVillageKeys(database, logger);
        database.read(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("SELECT bed_slot_key, village_key FROM village_keys");
                ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    memory.keys.put(rows.getString(1), rows.getString(2));
                }
            }
            return null;
        });
        return memory;
    }

    @Override
    public Optional<String> keyOf(final String bedSlotKey) {
        return Optional.ofNullable(this.keys.get(bedSlotKey));
    }

    @Override
    public void record(final Map<String, String> byBed) {
        final Map<String, String> changed = new HashMap<>();
        final Map<String, java.util.List<String>> split = new java.util.LinkedHashMap<>();
        byBed.forEach((bed, key) -> {
            // A kept key changes only where a village split and this bed's half became a new village.
            final String kept = this.keys.get(bed);
            if (!key.equals(kept)) {
                changed.put(bed, key);
                if (kept != null) {
                    split.computeIfAbsent(kept + " -> " + key, ignored -> new java.util.ArrayList<>()).add(bed);
                }
            }
        });
        split.forEach((move, beds) -> this.logger.info("Village " + move.substring(0, move.indexOf(" -> ")) + " split in two: "
            + beds.size() + " of its beds, apart from the rest, are now village " + move.substring(move.indexOf(" -> ") + 4)
            + ", whose works begin afresh."));
        if (changed.isEmpty()) {
            return;
        }
        this.keys.putAll(changed);
        try {
            this.database.write(connection -> {
                try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO village_keys (bed_slot_key, village_key) VALUES (?, ?)"
                        + " ON CONFLICT (bed_slot_key) DO UPDATE SET village_key = excluded.village_key")) {
                    for (Map.Entry<String, String> entry : changed.entrySet()) {
                        statement.setString(1, entry.getKey());
                        statement.setString(2, entry.getValue());
                        statement.addBatch();
                    }
                    statement.executeBatch();
                }
            });
        } catch (IOException failure) {
            // Kept in memory: the keys stay for this run, and are recorded again at the next start's first look.
            this.logger.warning("Village keys of " + changed.size() + " beds could not be kept (" + failure.getMessage() + ").");
        }
    }
}
