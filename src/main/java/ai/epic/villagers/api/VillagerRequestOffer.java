package ai.epic.villagers.api;

import ai.epic.core.api.actor.ActorId;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * What a consumer may offer a language model for one resident and one player right now (since
 * Villagers API 2.3), read through {@link VillagerRequestService#offer}.
 *
 * <p>Every {@link VillagerRequestKind} is in exactly one of {@link #available()} and
 * {@link #unavailable()}. An available kind passes the operator's switch and the resident's and
 * player's present state; its arguments (items carried, a target seen, consent) are still
 * checked when the request is submitted. An unavailable kind maps to the refusal code a submission
 * would get now, such as {@code kind_disabled}, {@code asleep} or {@code on_duty}, which the
 * character may explain in its own words. Inventory and the visible scene come from Core.</p>
 *
 * @param actorId the resident's Core actor
 * @param identityId the character occupying it now
 * @param available kinds that may be asked now, in {@link VillagerRequestKind} order
 * @param unavailable every other kind with the code a submission would be refused with
 * @param places the {@link VillagerRequestAction.GoTo} targets valid now, with plain labels
 * @param running the resident's live request, whoever holds it
 */
public record VillagerRequestOffer(
    ActorId actorId,
    UUID identityId,
    List<VillagerRequestKind> available,
    Map<VillagerRequestKind, String> unavailable,
    List<VillagerPlaceOption> places,
    Optional<VillagerRequestStatus> running
) {
    /** Copies the collections and checks that each kind is placed exactly once. */
    public VillagerRequestOffer {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(identityId, "identityId");
        available = List.copyOf(Objects.requireNonNull(available, "available"));
        unavailable = Map.copyOf(Objects.requireNonNull(unavailable, "unavailable"));
        places = List.copyOf(Objects.requireNonNull(places, "places"));
        running = running == null ? Optional.empty() : running;
        for (VillagerRequestKind kind : VillagerRequestKind.values()) {
            if (available.contains(kind) == unavailable.containsKey(kind)) {
                throw new IllegalArgumentException(kind + " must be either available or unavailable.");
            }
        }
    }
}
