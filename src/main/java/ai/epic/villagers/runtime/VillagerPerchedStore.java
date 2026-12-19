package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Persists the actor, world and roster character whose terrain {@link VillagerPerchExit} read.
 * A legacy actor/world row without a character is only a prompt to read the current body's ground.
 * Both parts of a new reading use one ordinary SQLite transaction on the server thread. Replacing
 * or deleting the original two-column row invalidates its character stamp even from an older build.
 */
final class VillagerPerchedStore {
    /** The world of the physical reading and, since character-bound saves, its original occupant. */
    record Reading(UUID world, Optional<UUID> character) { }

    private final VillagerDatabase database;
    private final Logger logger;

    VillagerPerchedStore(final VillagerDatabase database, final Logger logger) {
        this.database = Objects.requireNonNull(database, "database");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    Map<ActorId, Reading> load() {
        try {
            return this.database.read(connection -> {
                final Map<ActorId, Reading> saved = new HashMap<>();
                try (var query = connection.prepareStatement("""
                    SELECT p.actor_id,p.world_id,c.identity_id FROM perched_residents p
                    LEFT JOIN perched_characters c ON p.actor_id=c.actor_id""");
                     var rows = query.executeQuery()) {
                    while (rows.next()) {
                        saved.put(new ActorId(UUID.fromString(rows.getString(1))), new Reading(
                            UUID.fromString(rows.getString(2)), Optional.ofNullable(rows.getString(3)).map(UUID::fromString)));
                    }
                }
                return Map.copyOf(saved);
            });
        } catch (IOException | RuntimeException failure) {
            this.logger.warning("Residents on perches could not be read: " + failure.getMessage());
            return Map.of();
        }
    }

    void put(final ActorId actor, final UUID world, final UUID character) {
        try {
            this.database.write(connection -> {
                try (var reading = connection.prepareStatement("INSERT OR REPLACE INTO perched_residents(actor_id,world_id) VALUES (?,?)");
                     var occupant = connection.prepareStatement("INSERT INTO perched_characters(actor_id,identity_id) VALUES (?,?)")) {
                    reading.setString(1, actor.value().toString());
                    reading.setString(2, world.toString());
                    reading.executeUpdate();
                    occupant.setString(1, actor.value().toString());
                    occupant.setString(2, character.toString());
                    occupant.executeUpdate();
                }
            });
        } catch (IOException | RuntimeException failure) {
            this.logger.warning("A resident's perch could not be saved: " + failure.getMessage());
        }
    }

    void remove(final ActorId actor) {
        try {
            this.database.write(connection -> {
                try (var statement = connection.prepareStatement("DELETE FROM perched_residents WHERE actor_id=?")) {
                    statement.setString(1, actor.value().toString());
                    statement.executeUpdate();
                }
            });
        } catch (IOException | RuntimeException failure) {
            this.logger.warning("A resident's perch could not be removed: " + failure.getMessage());
        }
    }
}
