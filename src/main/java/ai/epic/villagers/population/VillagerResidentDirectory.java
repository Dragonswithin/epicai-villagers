package ai.epic.villagers.population;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorSnapshot;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * In-memory index from Core actors to the Villagers residents the last reconciliation observed.
 *
 * <p>The runtime uses it to tell a resident Core currently registers from a stranger (deaths,
 * reflex episodes, engagements, activity). It also names the Paper mannequin's provider key
 * convention, {@code paper-mannequin:<entity uuid>}, which Core documents for
 * {@code actors().byProviderKey} and its lifecycle events. Server-thread only.</p>
 */
public final class VillagerResidentDirectory {
    /** Provider namespace Core's Paper mannequin adapter keys its entity bindings with. */
    public static final String PAPER_MANNEQUIN_PROVIDER = "paper-mannequin";

    private final Map<ActorId, VillagerResident> byActor = new HashMap<>();

    /**
     * Replaces the index with the residents observed in one reconciliation pass.
     *
     * @param live residents paired with their current Core snapshots
     */
    public void refresh(final Collection<LiveResident> live) {
        this.byActor.clear();
        for (LiveResident entry : live) {
            this.byActor.put(entry.snapshot().actorId(), entry.resident());
        }
    }

    /**
     * Resolves the resident bound to a Core actor.
     *
     * @param actorId actor identity
     * @return the resident or empty
     */
    public Optional<VillagerResident> residentForActor(final ActorId actorId) {
        return Optional.ofNullable(this.byActor.get(actorId));
    }

    /** @return residents indexed in the last refresh */
    public List<VillagerResident> residents() {
        return List.copyOf(this.byActor.values());
    }

    /** Forgets every indexed binding. */
    public void clear() {
        this.byActor.clear();
    }

    /**
     * Extracts the Paper entity UUID from a mannequin provider key.
     *
     * @param snapshot actor snapshot
     * @return entity UUID or empty for another provider or an unparseable key
     */
    public static Optional<UUID> providerEntityId(final ActorSnapshot snapshot) {
        if (!PAPER_MANNEQUIN_PROVIDER.equals(snapshot.providerKey().namespace())) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(snapshot.providerKey().value()));
        } catch (IllegalArgumentException exception) {
            return Optional.empty();
        }
    }

    /**
     * One resident with the Core snapshot observed for it.
     *
     * @param resident roster resident
     * @param snapshot Core snapshot captured in the same pass
     */
    public record LiveResident(VillagerResident resident, ActorSnapshot snapshot) {
        /** Validates both halves. */
        public LiveResident {
            Objects.requireNonNull(resident, "resident");
            Objects.requireNonNull(snapshot, "snapshot");
        }
    }
}
