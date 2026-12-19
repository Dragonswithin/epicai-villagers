package ai.epic.villagers.api;

import ai.epic.core.api.actor.ActorId;
import java.util.Objects;
import java.util.UUID;

/** Immutable at-event recorded village member; this certifies identity/provenance, not physical sight or hearing. */
public record VillagerEventWitness(ActorId actorId,UUID characterId) {
    /** Requires both historical identities; never resolve one through today's occupant of the actor slot. */
    public VillagerEventWitness { Objects.requireNonNull(actorId,"actorId");Objects.requireNonNull(characterId,"characterId"); }
}
