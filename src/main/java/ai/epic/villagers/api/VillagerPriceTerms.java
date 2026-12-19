package ai.epic.villagers.api;

import ai.epic.core.api.inventory.ItemKey;
import java.util.Objects;

/**
 * One whole-number price a resident would deal at (since Villagers API 2.11), from
 * {@link VillagerPriceList}: "{@code items} of this for {@code currencyAmount} of the currency".
 * It is the smallest whole pair that meets the resident's ask, so one side is always 1, rounded in
 * the resident's favour: when it sells, the player gets fewer items or pays more currency; when it
 * buys, it gets more items or pays less currency.
 *
 * @param item the item sold or bought
 * @param items how many of it, at least 1
 * @param currencyAmount for how many of the currency, at least 1
 * @param available how many it can sell (its spare), or how many it still wishes for (a buy)
 */
public record VillagerPriceTerms(ItemKey item, int items, int currencyAmount, int available) {
    /** Validates the components. */
    public VillagerPriceTerms {
        Objects.requireNonNull(item, "item");
        if (items < 1 || currencyAmount < 1 || available < 1) {
            throw new IllegalArgumentException("Price terms name at least one item, one currency and one available.");
        }
    }
}
