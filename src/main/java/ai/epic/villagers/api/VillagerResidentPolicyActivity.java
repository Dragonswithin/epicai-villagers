package ai.epic.villagers.api;

import ai.epic.core.api.actor.ActorId;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable recorded owner intentions from one completed policy pass (API5.1).
 *
 * <p>Reservations may be postponed while the resident is engaged. They never certify native
 * execution, idleness, terrain, wetness, pose or why the body occupies its current place.
 * An empty list means only no reservation was recorded, not that all possible work is absent.
 * Join Core evidence separately by the exact actor/body and time; character identity is distinct.
 * Missing/stale policy evidence is UNAVAILABLE, never an empty successful snapshot.</p>
 *
 * @param actorId Core actor identity
 * @param identityId Villagers character identity
 * @param bodyId actual Core-reported body UUID validated when read
 * @param capturedTick tick when the completed policy pass recorded these reservations
 * @param reservations recorded owners, with unknown targets explicitly absent
 */
public record VillagerResidentPolicyActivity(
    ActorId actorId, UUID identityId, UUID bodyId, long capturedTick,
    List<VillagerPolicyReservation> reservations
) {
    /** Defensively copies the recorded intentions. */
    public VillagerResidentPolicyActivity {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(identityId, "identityId");
        Objects.requireNonNull(bodyId, "bodyId");
        reservations = List.copyOf(Objects.requireNonNull(reservations, "reservations"));
    }
}
