package ai.epic.villagers.population;

import ai.epic.core.api.PluginKey;
import ai.epic.villagers.api.VillagerDisposition;
import ai.epic.villagers.api.VillagerDispositions;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Keeps characters' dispositions (Villagers API 2.5) in the {@code dispositions} table of
 * {@link VillagerDatabase}, one row per character and disposition, and in memory for the behavior
 * passes that read them.
 *
 * <p>{@link #load} reads every row once at startup, dropping rows of characters no longer in the
 * roster and rows naming a disposition this build does not know. {@link #set} replaces a character's
 * whole set in one transaction and only then updates memory, so a failed write leaves both as they
 * were. {@link #of} reads memory and answers neutral for a character with no row; behaviors call it
 * every pass, the runtime host's through {@link #forActors}. {@link #forget} drops a retired character (its death, replacement or removal).
 * {@link #none} keeps everything in memory only, for tests. Server-thread only.</p>
 */
public class VillagerDispositionStore {
    private final VillagerDatabase database;
    private final Map<UUID, VillagerDispositions> byIdentity = new HashMap<>();

    /**
     * Creates the store.
     *
     * @param database the open database, or null for {@link #none}
     */
    public VillagerDispositionStore(final VillagerDatabase database) {
        this.database = database;
    }

    /** @return a store that keeps nothing on disk */
    public static VillagerDispositionStore none() {
        return new VillagerDispositionStore(null);
    }

    /**
     * Reads every stored disposition of the given characters.
     *
     * @param living the identities in the roster; rows of anyone else are deleted
     * @throws IOException when the table cannot be read or cleaned
     */
    public void load(final Set<UUID> living) throws IOException {
        this.byIdentity.clear();
        if (this.database == null) {
            return;
        }
        final Map<UUID, Map<VillagerDisposition, Double>> values = new HashMap<>();
        final Map<UUID, PluginKey> setters = new HashMap<>();
        this.database.read(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                "SELECT identity_id, disposition, value, set_by FROM dispositions");
                ResultSet row = statement.executeQuery()) {
                while (row.next()) {
                    final UUID identity;
                    final VillagerDisposition kind;
                    try {
                        identity = UUID.fromString(row.getString("identity_id"));
                        kind = VillagerDisposition.valueOf(row.getString("disposition"));
                    } catch (IllegalArgumentException unknown) {
                        continue;
                    }
                    final double value = row.getDouble("value");
                    if (!living.contains(identity) || !(value >= 0.0D && value <= 1.0D)) {
                        continue;
                    }
                    values.computeIfAbsent(identity, ignored -> new EnumMap<>(VillagerDisposition.class)).put(kind, value);
                    setters.put(identity, new PluginKey(row.getString("set_by")));
                }
            }
            return null;
        });
        values.forEach((identity, set) ->
            this.byIdentity.put(identity, new VillagerDispositions(identity, set, Optional.of(setters.get(identity)))));
        this.database.write(connection -> {
            try (PreparedStatement select = connection.prepareStatement("SELECT DISTINCT identity_id FROM dispositions");
                ResultSet row = select.executeQuery();
                PreparedStatement delete = connection.prepareStatement("DELETE FROM dispositions WHERE identity_id = ?")) {
                while (row.next()) {
                    final String identity = row.getString(1);
                    if (!this.byIdentity.containsKey(parse(identity))) {
                        delete.setString(1, identity);
                        delete.addBatch();
                    }
                }
                delete.executeBatch();
            }
        });
    }

    /**
     * Replaces a character's whole set.
     *
     * @param dispositions the new set; an empty one clears the character's rows
     * @throws IOException when the rows cannot be written; nothing changes then
     */
    public void set(final VillagerDispositions dispositions) throws IOException {
        if (this.database != null) {
            this.database.write(connection -> {
                try (PreparedStatement clear = connection.prepareStatement("DELETE FROM dispositions WHERE identity_id = ?")) {
                    clear.setString(1, dispositions.identityId().toString());
                    clear.executeUpdate();
                }
                try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO dispositions (identity_id, disposition, value, set_by) VALUES (?, ?, ?, ?)")) {
                    for (Map.Entry<VillagerDisposition, Double> entry : dispositions.values().entrySet()) {
                        insert.setString(1, dispositions.identityId().toString());
                        insert.setString(2, entry.getKey().name());
                        insert.setDouble(3, entry.getValue());
                        insert.setString(4, dispositions.setBy().map(PluginKey::value).orElse(""));
                        insert.executeUpdate();
                    }
                }
            });
        }
        if (dispositions.values().isEmpty()) {
            this.byIdentity.remove(dispositions.identityId());
        } else {
            this.byIdentity.put(dispositions.identityId(), dispositions);
        }
    }

    /**
     * Reads a character's dispositions.
     *
     * @param identityId the character
     * @return its set, or neutral when none is stored
     */
    public VillagerDispositions of(final UUID identityId) {
        final VillagerDispositions stored = this.byIdentity.get(identityId);
        return stored != null ? stored : VillagerDispositions.neutral(identityId);
    }

    /**
     * Reads one disposition for the behaviors that know residents by actor.
     *
     * @param residents the resident a Core actor carries, as the live binding index knows it
     * @param kind the disposition
     * @return each actor's value, {@link VillagerDisposition#NEUTRAL} for an actor that is no resident
     */
    public java.util.function.ToDoubleFunction<ai.epic.core.api.actor.ActorId> forActors(
        final java.util.function.Function<ai.epic.core.api.actor.ActorId, Optional<VillagerResident>> residents,
        final VillagerDisposition kind
    ) {
        return actorId -> residents.apply(actorId)
            .map(resident -> this.of(resident.identityId()).value(kind))
            .orElse(VillagerDisposition.NEUTRAL);
    }

    /**
     * Forgets a retired character.
     *
     * @param identityId the character
     * @throws IOException when its rows cannot be deleted; memory forgets it anyway
     */
    public void forget(final UUID identityId) throws IOException {
        final boolean held = this.byIdentity.remove(identityId) != null;
        if (held && this.database != null) {
            this.database.write(connection -> {
                try (PreparedStatement delete = connection.prepareStatement("DELETE FROM dispositions WHERE identity_id = ?")) {
                    delete.setString(1, identityId.toString());
                    delete.executeUpdate();
                }
            });
        }
    }

    private static UUID parse(final String identity) {
        try {
            return UUID.fromString(identity);
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }
}
