package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerHireOffer;
import ai.epic.villagers.api.VillagerHireTerms;
import ai.epic.villagers.api.VillagerHireWork;
import ai.epic.villagers.api.VillagerQuoteLine;
import ai.epic.villagers.api.VillagerRequestService;
import ai.epic.villagers.api.VillagerTradeQuote;
import ai.epic.villagers.economy.VillagerTradeValues;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.UUID;

/**
 * Prices a player's hire of a resident (Villagers API 3.6) by {@link VillagerHireRule}'s wage, through the trade
 * appraiser's valuation: the offer a conversation turn reads ({@link #offer}) and the quote a hire is judged by
 * ({@link #quote}). What the player pays is valued at Core's worth, no wish raising it
 * ({@link VillagerTradeAppraiser.Source#ORDER}); the wage is asked at the resident's shrewdness. Deterministic for the
 * same values; reads one valuation a call. Server-thread only, as its callers are.
 */
final class VillagerHirePrices {
    private final VillagerTradeAppraiser appraiser;

    /** @param appraiser the trade appraiser, for Core's valuation and the worth of what the player pays */
    VillagerHirePrices(final VillagerTradeAppraiser appraiser) {
        this(appraiser, view -> false);
    }

    /**
     * @param appraiser prices the work
     * @param lastOnWatch whether a guard is its village's last unhired guard on watch ({@link VillagerHireRule#lastOnWatch})
     */
    VillagerHirePrices(final VillagerTradeAppraiser appraiser, final java.util.function.Predicate<VillagerResidentView> lastOnWatch) {
        this.appraiser = Objects.requireNonNull(appraiser, "appraiser");
        this.lastOnWatch = Objects.requireNonNull(lastOnWatch, "lastOnWatch");
    }

    private final java.util.function.Predicate<VillagerResidentView> lastOnWatch;

    /** Why a resident is not hired for that work now, the last guard on watch included. */
    private Optional<String> unavailable(final VillagerHireWork work, final VillagerResidentView view, final Map<ItemKey, Integer> carried) {
        return VillagerHireRule.unavailable(work, view, carried).or(() -> work == VillagerHireWork.GUARD && this.lastOnWatch.test(view)
            ? Optional.of(VillagerHireRule.LAST_GUARD_ON_WATCH) : Optional.empty());
    }

    /**
     * What a resident would take to be hired now, in one currency.
     *
     * @param view the resident
     * @param identityId its character
     * @param carried what it carries
     * @param currency the item to price in
     * @param shrewdness its shrewdness
     * @param toward how it stands toward the player (API 3.8)
     * @param dayTime the world's time of day
     * @return the offer; empty while Core's economy cannot be read, prices no loaf or currency, or lacks a hire factor
     */
    Optional<VillagerHireOffer> offer(
        final VillagerResidentView view, final UUID identityId, final Map<ItemKey, Integer> carried, final ItemKey currency,
        final double shrewdness, final VillagerStandings.Toward toward, final long dayTime
    ) {
        final Optional<VillagerTradeValues.Valuation> valuation = this.appraiser.valuation();
        if (valuation.isEmpty() || !valuation.orElseThrow().priced(currency)) {
            return Optional.empty();
        }
        final VillagerTradeValues.Valuation v = valuation.orElseThrow();
        final double one = this.appraiser.receivedWorth(v, payer(view, shrewdness), List.of(new ExchangeLine(currency, 1)));
        final int longest = VillagerHireRule.longest(view, dayTime);
        final List<VillagerHireTerms> works = new ArrayList<>();
        final Map<VillagerHireWork, String> unavailable = new EnumMap<>(VillagerHireWork.class);
        for (VillagerHireWork work : VillagerHireWork.values()) {
            final OptionalDouble minute = VillagerHireRule.minuteWorth(v, work);
            if (minute.isEmpty() || one <= 0.0D) {
                return Optional.empty();
            }
            final Optional<String> refusal = this.unavailable(work, view, carried)
                .or(() -> longest < VillagerRequestService.HIRE_MINUTE_TICKS ? Optional.of("resting") : Optional.empty());
            if (refusal.isPresent()) {
                unavailable.put(work, refusal.orElseThrow());
                continue;
            }
            works.add(VillagerHireRule.terms(work, minute.getAsDouble() * v.terms().askFactor(shrewdness) * VillagerStandings.askShare(v, toward), one,
                longest / VillagerRequestService.HIRE_MINUTE_TICKS));
        }
        return Optional.of(new VillagerHireOffer(view.actorId(), identityId, currency, works, unavailable, longest));
    }

    /**
     * Prices a proposed hire.
     *
     * @param view the resident
     * @param identityId its character
     * @param playerId the player
     * @param carried what the resident carries
     * @param work the work
     * @param ticks the hire's length, whole minutes
     * @param pay what the player pays
     * @param shrewdness the resident's shrewdness
     * @param toward how it stands toward the player (API 3.8)
     * @param dayTime the world's time of day
     * @param quotedTick server tick now
     * @return the quote; empty while the wage cannot be priced
     */
    Optional<VillagerTradeQuote> quote(
        final VillagerResidentView view, final UUID identityId, final UUID playerId, final Map<ItemKey, Integer> carried,
        final VillagerHireWork work, final int ticks, final List<ExchangeLine> pay, final double shrewdness,
        final VillagerStandings.Toward toward, final long dayTime, final long quotedTick
    ) {
        final Optional<VillagerTradeValues.Valuation> valuation = this.appraiser.valuation();
        final OptionalDouble minute = valuation.map(v -> VillagerHireRule.minuteWorth(v, work)).orElse(OptionalDouble.empty());
        if (minute.isEmpty()) {
            return Optional.empty();
        }
        final VillagerTradeValues.Valuation v = valuation.orElseThrow();
        final VillagerTradeAppraiser.Trader payer = payer(view, shrewdness);
        final List<VillagerQuoteLine> playerLines = this.appraiser.received(v, payer, pay);
        final double gives = minute.getAsDouble() * ticks / VillagerRequestService.HIRE_MINUTE_TICKS;
        final double gets = playerLines.stream().mapToDouble(VillagerQuoteLine::worth).sum();
        final double ask = gives * v.terms().askFactor(shrewdness) * VillagerStandings.askShare(v, toward);
        final Optional<String> refusal = this.unavailable(work, view, carried)
            .or(() -> ticks > VillagerHireRule.longest(view, dayTime) ? Optional.of(VillagerHireRule.HIRE_TOO_LONG) : Optional.empty())
            .or(() -> gets + 1.0E-9D >= ask ? Optional.empty() : Optional.of("price_too_low"));
        final boolean price = refusal.map("price_too_low"::equals).orElse(false);
        return Optional.of(new VillagerTradeQuote(view.actorId(), identityId, playerId, quotedTick, List.of(), playerLines, gives, gets, ask,
            refusal.isEmpty(), refusal, price ? this.appraiser.counterPlayer(v, payer, pay, ask) : Optional.empty(), Optional.empty(),
            List.of()));
    }

    /** The resident as one paid for work: what it is paid is worth Core's value, raised by no wish. */
    private static VillagerTradeAppraiser.Trader payer(final VillagerResidentView view, final double shrewdness) {
        return new VillagerTradeAppraiser.Trader(view.professionId(), Map.of(), 0, shrewdness, VillagerTradeAppraiser.Source.ORDER);
    }
}
