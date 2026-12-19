package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.economy.VillagerTradeTerms;
import ai.epic.villagers.economy.VillagerTradeValues;
import java.util.List;
import java.util.Objects;

/**
 * The rule by which two residents agree on a price (Villagers API 2.13), as pure arithmetic over
 * {@link VillagerTradeAppraiser}, the one owner of what things are worth; no randomness and no model.
 *
 * <p>Every factor is Core's ({@link VillagerTradeTerms}, {@code economy.factors.villagers.*}), read with the values from
 * one {@link VillagerTradeValues.Valuation} for the whole deal; while Core's economy cannot be read no deal is struck
 * ({@value VillagerTradeValues#UNAVAILABLE}). The seller gives one kind of goods and the buyer pays in one kind of item.
 * The seller's floor is the least whole count of the payment item worth, to it as received (wish premiums included), at
 * least what the goods are worth to it as given times its ask ({@link VillagerTradeTerms#askFactor} of its
 * {@code SHREWDNESS}) times its neighbour share ({@link VillagerTradeTerms#neighbourAskShare} of its
 * {@code GENEROSITY}; 1.25 − 0.5 × {@code GENEROSITY} at Core's shipped settings): a generous seller asks less of a
 * neighbour, a stingy one more. The buyer's ceiling is the most whole count of the payment item whose worth to it as
 * given, times its own ask, does not exceed what the goods are worth to it as received, and never more than it can
 * spare or the neighbour maximum. A deal exists when the floor is at least 1 and no greater than the ceiling. The price
 * is then the floor plus the seller's share of the gap, {@code SHREWDNESS ÷ (seller's + buyer's)} (the meek share,
 * half at Core's shipped settings, when both are 0), rounded up, never above the ceiling. {@code rounds}, 1 to 4 (1 for a deal whose floor equals its ceiling), says how hard the haggle was
 * ({@code 1 + 2 × (seller's + buyer's SHREWDNESS)}, rounded), for the telling only.</p>
 */
public final class VillagerNeighbourDealRule {
    private static final double EPSILON = 1.0E-9D;

    private final VillagerTradeAppraiser appraiser;

    /**
     * Creates the rule.
     *
     * @param appraiser values each side's lines
     */
    public VillagerNeighbourDealRule(final VillagerTradeAppraiser appraiser) {
        this.appraiser = Objects.requireNonNull(appraiser, "appraiser");
    }

    /**
     * Prices one trade.
     *
     * @param seller the seller as the appraiser reads it
     * @param sellerGenerosity the seller's {@code GENEROSITY}
     * @param buyer the buyer as the appraiser reads it
     * @param goods what the seller would give
     * @param payment the item the buyer would pay in
     * @param buyerSpare how many of the payment item the buyer can spare
     * @return the terms
     */
    public Terms terms(
        final VillagerTradeAppraiser.Trader seller,
        final double sellerGenerosity,
        final VillagerTradeAppraiser.Trader buyer,
        final ExchangeLine goods,
        final ItemKey payment,
        final int buyerSpare
    ) {
        final double sellerShrewd = VillagerTradeTerms.unit(seller.shrewdness());
        final double buyerShrewd = VillagerTradeTerms.unit(buyer.shrewdness());
        final int rounds = (int) Math.max(1L, Math.min(4L, 1L + Math.round(2.0D * (sellerShrewd + buyerShrewd))));
        final java.util.Optional<VillagerTradeValues.Valuation> valuation = this.appraiser.valuation();
        if (valuation.isEmpty()) {
            return new Terms(false, VillagerTradeValues.UNAVAILABLE, 1, 0, 0, rounds);
        }
        final VillagerTradeValues.Valuation v = valuation.orElseThrow();
        final VillagerTradeTerms factors = v.terms();
        final int maxPayment = factors.neighbourMaxPayment();
        final double ask = this.appraiser.givenWorth(v, seller, goods) * factors.askFactor(sellerShrewd)
            * VillagerStandings.askShare(v, seller.toward()) * factors.neighbourAskShare(sellerGenerosity);
        int floor = 0;
        if (ask > EPSILON && this.appraiser.receivedWorth(v, seller, List.of(new ExchangeLine(payment, 1))) > 0.0D) {
            floor = 1;
            while (floor <= maxPayment
                && this.appraiser.receivedWorth(v, seller, List.of(new ExchangeLine(payment, floor))) + EPSILON < ask) {
                floor++;
            }
        }
        final double payEach = this.appraiser.givenWorth(v, buyer, new ExchangeLine(payment, 1)) * factors.askFactor(buyerShrewd)
            * VillagerStandings.askShare(v, buyer.toward());
        final double goodsWorth = this.appraiser.receivedWorth(v, buyer, List.of(goods));
        final int willing = payEach <= EPSILON ? 0 : (int) Math.min(maxPayment, Math.floor(goodsWorth / payEach + EPSILON));
        final int ceiling = Math.max(0, Math.min(willing, buyerSpare));
        if (floor < 1 || floor > maxPayment) {
            return new Terms(false, "price_too_low", Math.max(1, Math.min(floor, maxPayment)), ceiling, 0, rounds);
        }
        if (floor > ceiling) {
            return new Terms(false, floor <= willing ? "nothing_to_pay" : "price_too_low", floor, ceiling, 0, rounds);
        }
        final double share = sellerShrewd + buyerShrewd <= EPSILON ? factors.neighbourGapShareWhenBothMeek()
            : sellerShrewd / (sellerShrewd + buyerShrewd);
        final int price = Math.min(ceiling, floor + (int) Math.ceil((ceiling - floor) * share - EPSILON));
        // With floor and ceiling the same whole count there was no gap to haggle over (live 2026-11-11: two oak logs
        // for one sweet berry, told as a haggle that ended where it began).
        return new Terms(true, "agreed", floor, ceiling, price, floor == ceiling ? 1 : rounds);
    }

    /**
     * What the rule found for one trade.
     *
     * @param deal whether the two agree
     * @param code {@code agreed}, or why not: {@code price_too_low} (the buyer would not pay the
     *     floor, or the seller puts no value on the goods or the payment), {@code nothing_to_pay}
     *     (it would, but cannot spare that many) or {@value VillagerTradeValues#UNAVAILABLE}
     * @param sellerFloor the least of the payment item the seller takes, at least 1
     * @param buyerCeiling the most of it the buyer gives and can spare, at least 0
     * @param price the agreed count of the payment item, 0 without a deal
     * @param rounds how hard the haggle was, 1 to 4
     */
    public record Terms(boolean deal, String code, int sellerFloor, int buyerCeiling, int price, int rounds) {
    }
}
