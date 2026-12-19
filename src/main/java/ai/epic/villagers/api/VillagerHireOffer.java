package ai.epic.villagers.api;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * What a resident would take to be hired by a player now, priced in one currency (since Villagers API 3.6), from
 * {@link VillagerRequestService#hireOffer}.
 *
 * @param actorId the resident's Core actor
 * @param identityId the character
 * @param currency the item prices are counted in, as asked
 * @param works one entry per work it would take now
 * @param unavailable each work it would not take now, with why ({@code not_armed}, {@code on_duty}, {@code last_guard_on_watch})
 * @param maxTicks the longest hire it takes now, whole minutes: {@link VillagerRequestService#MAX_HIRE_TICKS}, or for
 *     a resident that is not a guard the whole minutes left before its night (since 3.14)
 */
public record VillagerHireOffer(
    ActorId actorId,
    UUID identityId,
    ItemKey currency,
    List<VillagerHireTerms> works,
    Map<VillagerHireWork, String> unavailable,
    int maxTicks
) {
    /** Validates and copies the components. */
    public VillagerHireOffer {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(identityId, "identityId");
        Objects.requireNonNull(currency, "currency");
        works = List.copyOf(Objects.requireNonNull(works, "works"));
        unavailable = Map.copyOf(Objects.requireNonNull(unavailable, "unavailable"));
        if (maxTicks < 0) {
            throw new IllegalArgumentException("maxTicks must not be negative.");
        }
    }
}
