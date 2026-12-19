package ai.epic.villagers.runtime;

import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Keeps the beds a village still has standing that no resident may have, so they go on joining their village's beds
 * together (villagers-review, 2026-11-15, on 421f90d: a bed with no room over it, retired at its resident's death, would
 * leave the roster, and under the rule that a village split by a bed lost for good is two villages, a buried bed in
 * the middle of a village would split it; a bed that still stands is part of the place, and only one that is gone may
 * split it).
 *
 * <p>{@code VillagerReplacementCoordinator} hands it each bed it retires as no home ({@link #keep}); the roster's pass
 * adds them to the beds whose village keys it works out ({@link #chaining}). A bed whose chunk is loaded and whose block
 * is no longer a bed is gone, and is dropped, said once; one in an unloaded chunk is kept; one the roster has again,
 * given to a resident, is dropped as the roster's. Each change is written through to {@code standing_beds}, cleared with
 * a new world. Server-thread only.</p>
 */
public final class VillagerStandingBeds {
    private final VillagerDatabase database;
    private final Logger logger;
    private final Map<String, VillageBedOwnerKey> beds = new LinkedHashMap<>();

    private VillagerStandingBeds(final VillagerDatabase database, final Logger logger) {
        this.database = database;
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * @param logger the activity log
     * @return beds kept in memory only, for this run
     */
    public static VillagerStandingBeds inMemory(final Logger logger) {
        return new VillagerStandingBeds(null, logger);
    }

    /**
     * @param database the open database
     * @param logger the activity log
     * @return the beds kept, every change written through
     * @throws IOException when the table cannot be read
     */
    public static VillagerStandingBeds load(final VillagerDatabase database, final Logger logger) throws IOException {
        final VillagerStandingBeds standing = new VillagerStandingBeds(Objects.requireNonNull(database, "database"), logger);
        database.read(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("SELECT owner_key FROM standing_beds");
                ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    VillageBedOwnerKey.parse(new ai.epic.core.api.actor.OwnerKey(
                            ai.epic.villagers.subject.VillagerOwnership.OWNER_NAMESPACE, rows.getString(1)))
                        .ifPresent(owner -> standing.beds.put(owner.bedSlotKey(), owner));
                }
            }
            return null;
        });
        return standing;
    }

    /** @param owner the bed retired as no home, still standing */
    public void keep(final VillageBedOwnerKey owner) {
        if (this.beds.putIfAbsent(owner.bedSlotKey(), owner) == null) {
            this.write("INSERT INTO standing_beds (owner_key, world_id) VALUES (?, ?) ON CONFLICT (owner_key) DO NOTHING", owner);
        }
    }

    /**
     * @param roster the beds the roster has
     * @param worlds world by id
     * @return the beds still standing that the roster does not have, which join their village's beds as any bed does
     */
    List<VillageBedOwnerKey> chaining(final Collection<VillageBedOwnerKey> roster, final Function<UUID, World> worlds) {
        final Set<String> rostered = new java.util.HashSet<>();
        roster.forEach(owner -> rostered.add(owner.bedSlotKey()));
        final List<VillageBedOwnerKey> chaining = new ArrayList<>();
        for (VillageBedOwnerKey owner : List.copyOf(this.beds.values())) {
            if (rostered.contains(owner.bedSlotKey())) {
                this.drop(owner, null);
                continue;
            }
            final World world = worlds.apply(owner.worldUuid());
            if (world != null && world.isChunkLoaded(owner.bedX() >> 4, owner.bedZ() >> 4)
                && !ai.epic.villagers.population.VillagerBedBlocks.isBed(world.getBlockAt(owner.bedX(), owner.bedY(), owner.bedZ()).getType())) {
                this.drop(owner, "Bed " + owner.bedSlotKey() + ", no home, is gone; it joins its village's beds no more.");
                continue;
            }
            chaining.add(owner);
        }
        return chaining;
    }

    private void drop(final VillageBedOwnerKey owner, final String said) {
        this.beds.remove(owner.bedSlotKey());
        this.write("DELETE FROM standing_beds WHERE owner_key = ?", owner);
        if (said != null) {
            this.logger.info(said);
        }
    }

    private void write(final String sql, final VillageBedOwnerKey owner) {
        if (this.database == null) {
            return;
        }
        try {
            this.database.write(connection -> {
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    statement.setString(1, owner.ownerKey().value());
                    if (sql.startsWith("INSERT")) {
                        statement.setString(2, owner.worldUuid().toString());
                    }
                    statement.executeUpdate();
                }
            });
        } catch (IOException failure) {
            // Kept in memory for this run.
            this.logger.warning("Bed " + owner.bedSlotKey() + ", no home, could not be kept (" + failure.getMessage() + ").");
        }
    }
}
