package ai.epic.villagers.api;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import java.util.List;
import java.util.Objects;

/**
 * One item a crafter would make to a player's order now, and its price (since Villagers API 3.5), from
 * {@link VillagerCraftOffer}: "{@code items} of this for {@code currencyAmount} of the currency", the smallest whole
 * pair in lots of the recipe's yield that meets the crafter's ask, rounded in the crafter's favour, as
 * {@link VillagerPriceTerms} are. Raw materials the player brings count toward the price at their worth, so the
 * currency a {@code CraftToOrder} needs is less by that ({@link VillagerRequestService#craftQuote} says how much).
 *
 * @param item the item it would make
 * @param items how many of it, a whole number of the recipe's yield
 * @param currencyAmount for how many of the currency, at least 1
 * @param available how many it could make from its own pockets and its village's store, without the player's materials;
 *     0 when the player must bring them
 * @param bill the raw materials {@code items} of it take, any wood's logs named by one of them
 * @param estimatedTicks roughly how long an order of {@code items} takes, fetching and crafting, in server ticks
 */
public record VillagerCraftTerms(ItemKey item, int items, int currencyAmount, int available, List<ExchangeLine> bill, int estimatedTicks) {
    /** Validates and copies the components. */
    public VillagerCraftTerms {
        Objects.requireNonNull(item, "item");
        bill = List.copyOf(Objects.requireNonNull(bill, "bill"));
        if (items < 1 || currencyAmount < 1 || available < 0 || estimatedTicks < 0) {
            throw new IllegalArgumentException("Craft terms name at least one item and one currency, and nothing negative.");
        }
    }
}
