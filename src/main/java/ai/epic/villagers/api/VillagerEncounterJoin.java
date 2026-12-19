package ai.epic.villagers.api;

import java.util.Objects;
import java.util.UUID;

/**
 * A single player's temporary membership of an original conversation between two residents.
 * The server-thread encounter owner keeps both original resident holds. Minds owns the player's
 * explicit gesture, ordinary chat routing, and the private dialogue. Membership is process-local.
 *
 * @param joinId unique lease for this admission; an earlier lease cannot release a later membership
 * @param playerId player who joined the conversation
 * @param encounter original encounter with both actor and character identities
 * @param expiresTick exclusive server-tick deadline of this player's lease
 */
public record VillagerEncounterJoin(UUID joinId, UUID playerId, VillagerEncounter encounter, long expiresTick) {
    /** Requires the original lease, player and encounter. */
    public VillagerEncounterJoin {
        Objects.requireNonNull(joinId, "joinId");
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(encounter, "encounter");
    }
}
