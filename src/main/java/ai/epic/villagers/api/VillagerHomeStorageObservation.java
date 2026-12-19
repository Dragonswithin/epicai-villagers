package ai.epic.villagers.api;

import ai.epic.core.api.actor.ActorId;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * A character's last firsthand look into its own original home chest (since 6.8).
 * Historical knowledge only: it certifies no current stock, trade permission or transferable quantity.
 * An empty itemCounts map means the owner actually observed an empty chest; unknown is a failed lookup.
 * No private slot, item component, container coordinates or other character's storage is exposed.
 *
 * @param actorId current resident actor
 * @param identityId original character incarnation
 * @param observedAt time Core captured the last within-reach observation, retained across ordinary restarts
 * @param itemCounts canonical material keys and positive observed quantities
 */
public record VillagerHomeStorageObservation(ActorId actorId, UUID identityId, Instant observedAt, Map<String, Integer> itemCounts) {
    /** Validates and copies the historical facts; absent quantities are omitted. */
    public VillagerHomeStorageObservation {
        Objects.requireNonNull(actorId); Objects.requireNonNull(identityId); Objects.requireNonNull(observedAt);
        itemCounts = Map.copyOf(itemCounts);
        if (itemCounts.size() > 27 || itemCounts.entrySet().stream().anyMatch(entry -> entry.getKey().length() > 128
            || !entry.getKey().matches("[a-z0-9_.-]+:[a-z0-9/._-]+") || entry.getValue() <= 0)) {
            throw new IllegalArgumentException("Invalid single-chest material observation");
        }
    }
}
