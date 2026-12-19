package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerPriceList;
import ai.epic.villagers.api.VillagerPriceTerms;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * One player's uncommitted, exact one-output/two-input personal merchant bill. The selector UI
 * supplies only the player-clicked tender types and the resident's privately filtered stock.
 * Counts never authorize a price or a transfer. Closing the display drops this state.
 */
final class VillagerTradeSelection {
    enum Part { FIRST_PAYMENT, SECOND_PAYMENT, OUTPUT }
    record Stock(ItemKey item, int available, Optional<VillagerPriceTerms> listedPrice) {}
    private record Pick(ExchangeLine line, int limit) {}
    private final Pick[] picks = new Pick[Part.values().length];
    private Part editing = Part.FIRST_PAYMENT;

    Part editing() { return editing; }
    void edit(Part part) { editing = part; }
    Optional<ExchangeLine> line(Part part) {
        return Optional.ofNullable(picks[part.ordinal()]).map(Pick::line);
    }

    boolean select(Part part, ItemKey key, int max) {
        if (max < 1 || java.util.Arrays.stream(Part.values()).anyMatch(other ->
                other != part && line(other).filter(line -> line.item().equals(key)).isPresent())) { return false; }
        picks[part.ordinal()] = new Pick(new ExchangeLine(key, 1), max);
        editing = part;
        return true;
    }

    void adjust(int delta) {
        Pick pick = picks[editing.ordinal()];
        if (pick != null) {
            int count = Math.clamp((long) pick.line().amount() + delta, 1, pick.limit());
            picks[editing.ordinal()] = new Pick(new ExchangeLine(pick.line().item(), count), pick.limit());
        }
    }

    void clear() { picks[editing.ordinal()] = null; }

    List<ExchangeLine> tender() {
        return java.util.stream.Stream.of(Part.FIRST_PAYMENT, Part.SECOND_PAYMENT)
            .flatMap(part -> line(part).stream()).toList();
    }

    Optional<VillagerRequestAction.Trade> trade() {
        List<ExchangeLine> pay = tender();
        return pay.isEmpty() ? Optional.empty() : line(Part.OUTPUT)
            .map(output -> new VillagerRequestAction.Trade(List.of(output), pay));
    }

    /** Each alternative is an independently selectable output. The same floor and keep rules judge the final bill. */
    static List<Stock> stock(VillagerTradeAppraiser.Trader trader, VillagerPriceList prices,
            List<ExchangeLine> tender, VillagerTradeAppraiser appraiser) {
        var valuation = appraiser.valuation();
        if (valuation.isEmpty()) { return List.of(); }
        boolean forFood = trader.hunger() != VillagerTradeAppraiser.Hunger.FED
            && tender.stream().anyMatch(line -> VillagerNeedsPolicy.FOODS.contains(line.item()));
        List<Stock> goods = new ArrayList<>();
        for (var held : trader.carried().entrySet()) {
            var item = held.getKey();
            if (held.getValue() <= 0 || !valuation.get().priced(item) || tender.stream().anyMatch(line -> line.item().equals(item))
                    || VillagerTradeAppraiser.keepsFood(trader, List.of(new ExchangeLine(item, 1)), tender).isPresent()) { continue; }
            // The amount the resident can spare is monotone for one type. Reuse the owner's actual policy.
            int low = 0, high = Math.min(99, held.getValue());
            while (low < high) {
                int amount = (low + high + 1) / 2;
                if (VillagerRequestPolicy.spares(List.of(new ExchangeLine(item, amount)), trader.carried(),
                        trader.professionId(), trader.foodFloor(), forFood).isEmpty()) { low = amount; }
                else { high = amount - 1; }
            }
            if (low > 0) {
                var price = prices.sells().stream().filter(line -> line.item().equals(item)).findFirst();
                goods.add(new Stock(item, low, price));
            }
        }
        goods.sort(Comparator.comparing(line -> line.item().value()));
        return List.copyOf(goods);
    }
}
