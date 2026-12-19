package ai.epic.villagers.api;

import ai.epic.core.api.actor.ActorId;
import java.util.Objects;
import java.util.UUID;

/**
 * One of the two residents in an encounter (since Villagers API 2.9).
 *
 * @param actorId Core actor identity of the resident's body, through which a consumer finds the
 *     body and who can hear it
 * @param identityId the character occupying the home, as {@link VillagerResidentProfile#identityId()};
 *     a replacement resident has a new one
 */
public record VillagerEncounterParty(ActorId actorId, UUID identityId) {
    /** Validates the components. */
    public VillagerEncounterParty {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(identityId, "identityId");
    }
}
