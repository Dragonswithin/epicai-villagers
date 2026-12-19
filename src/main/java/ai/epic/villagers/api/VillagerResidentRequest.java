package ai.epic.villagers.api;

import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import java.util.Objects;
import java.util.UUID;

/**
 * One bounded request that a resident do something for the player talking to it (since Villagers
 * API 2.3), submitted through {@link VillagerRequestService#submit}.
 *
 * <p>The holder only asks: Villagers validates the request against its own policy and carries it
 * out through EpicAI-Core as the resident's owner. {@code identityId} pins the character, so a
 * request can never land on a replacement that took the same bed slot.</p>
 *
 * @param holder the consumer plugin asking, which alone may cancel it
 * @param actorId the resident's Core actor
 * @param identityId the character the holder means; refused {@code identity_mismatch} when another
 *     character now occupies the actor
 * @param playerId the player the resident acts for: the leader, the place to come to, the other
 *     party of an item request, or the one defended
 * @param action what to do, with its arguments
 * @param maxTicks server ticks after which the request ends on its own ({@code EXPIRED}), 1 to
 *     {@link VillagerRequestService#MAX_REQUEST_TICKS}; for a {@link VillagerRequestAction.Hire} its length, whole
 *     minutes of 1,200 ticks from 1,200 to {@link VillagerRequestService#MAX_HIRE_TICKS} (since 3.6)
 * <p>Player-item costs are prepared/approved through the owner's one-use offer API. A caller
 * supplies no consent record. Direct submit accepts only actions taking nothing from the player.</p>
 */
public record VillagerResidentRequest(
    PluginKey holder,
    ActorId actorId,
    UUID identityId,
    UUID playerId,
    VillagerRequestAction action,
    int maxTicks
) {
    /** Validates every component. */
    public VillagerResidentRequest {
        Objects.requireNonNull(holder, "holder");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(identityId, "identityId");
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(action, "action");
        if (action instanceof VillagerRequestAction.Hire) {
            if (maxTicks < VillagerRequestService.HIRE_MINUTE_TICKS || maxTicks > VillagerRequestService.MAX_HIRE_TICKS
                || maxTicks % VillagerRequestService.HIRE_MINUTE_TICKS != 0) {
                throw new IllegalArgumentException("A hire lasts whole minutes, " + VillagerRequestService.HIRE_MINUTE_TICKS
                    + " to " + VillagerRequestService.MAX_HIRE_TICKS + " ticks.");
            }
        } else if (maxTicks < 1 || maxTicks > VillagerRequestService.MAX_REQUEST_TICKS) {
            throw new IllegalArgumentException(
                "A request lasts 1 to " + VillagerRequestService.MAX_REQUEST_TICKS + " ticks."
            );
        }
    }
}
