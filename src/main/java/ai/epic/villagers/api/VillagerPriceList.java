package ai.epic.villagers.api;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * What a resident would sell and buy now, priced in one currency (since Villagers API 2.11), from
 * {@link VillagerRequestService#prices}. The terms come from the same rule as
 * {@link VillagerTradeQuote} and a {@code TRADE} request, so an exchange made from them passes unless
 * something changed meanwhile.
 *
 * @param actorId the resident's Core actor
 * @param identityId the character
 * @param currency the item prices are counted in, as asked
 * @param currencyCarried how many of the currency the resident carries
 * @param spare everything it can part with now, valued (the currency included)
 * @param sells one entry per spare item it values above nothing, the currency excepted, in the
 *     order of {@code spare}
 * @param buys one entry per item one of its wishes accepts that the catalog prices, the currency
 *     excepted, needs first; listed even when it carries too little currency to pay
 */
public record VillagerPriceList(
    ActorId actorId,
    UUID identityId,
    ItemKey currency,
    int currencyCarried,
    List<VillagerQuoteLine> spare,
    List<VillagerPriceTerms> sells,
    List<VillagerPriceTerms> buys
) {
    /** Validates and copies the components. */
    public VillagerPriceList {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(identityId, "identityId");
        Objects.requireNonNull(currency, "currency");
        spare = List.copyOf(Objects.requireNonNull(spare, "spare"));
        sells = List.copyOf(Objects.requireNonNull(sells, "sells"));
        buys = List.copyOf(Objects.requireNonNull(buys, "buys"));
        if (currencyCarried < 0) {
            throw new IllegalArgumentException("currencyCarried must not be negative.");
        }
    }
}
