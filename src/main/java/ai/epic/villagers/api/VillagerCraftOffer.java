package ai.epic.villagers.api;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * What a crafter would make to a player's order now, priced in one currency (since Villagers API 3.5), from
 * {@link VillagerRequestService#craftOffer}. A resident that makes nothing to order now has no {@code makes} and says
 * why in {@code unavailable}: {@code not_a_crafter}, {@code crafter_has_order} (it holds an order of its village),
 * {@code village_needs_first} (a hoe, a pickaxe or a furnace it would make waits; while only another need waits it makes
 * to order still, but a quote whose materials would come from its village's store is refused with that code), or
 * {@code no_table} (everything it makes needs a
 * crafting table its village lacks).
 *
 * @param actorId the resident's Core actor
 * @param identityId the character
 * @param currency the item prices are counted in, as asked
 * @param makes one entry per item it would make, by item key
 * @param unavailable why it makes nothing to order now, or empty
 */
public record VillagerCraftOffer(
    ActorId actorId,
    UUID identityId,
    ItemKey currency,
    List<VillagerCraftTerms> makes,
    Optional<String> unavailable
) {
    /** Validates and copies the components. */
    public VillagerCraftOffer {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(identityId, "identityId");
        Objects.requireNonNull(currency, "currency");
        makes = List.copyOf(Objects.requireNonNull(makes, "makes"));
        Objects.requireNonNull(unavailable, "unavailable");
    }
}
