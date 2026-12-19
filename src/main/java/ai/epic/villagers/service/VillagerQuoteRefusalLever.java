package ai.epic.villagers.service;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerTradeQuote;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * An operator's test lever: makes the next public trade quote for one resident refuse with counter-terms (the maintainer,
 * 2026-11-22, through the Minds session: "Build a Villagers test lever for it"), so a consumer's handling of a
 * refused bill can be shown where every real quote is accepted.
 *
 * <p>{@link DefaultVillagerRequestService#quote} passes each quote it is about to return through
 * {@link #apply}. While uses remain for the quote's actor, a quote that asked the player for something comes back
 * not acceptable, with refusal {@code price_too_low}, the player's own lines doubled as the counter and no
 * counter on the resident's side; one use is spent. Everything else about the quote is left as judged. Only that
 * public read is changed: the judgement behind a submitted request, a merchant window, the barter gesture and
 * every later quote is untouched, and nothing is moved, opened or priced. Kept in memory only, so a stop clears
 * it. Server-thread only.</p>
 */
public final class VillagerQuoteRefusalLever {
    /** The most uses one command may set. */
    public static final int MAX_USES = 20;
    private final Map<ActorId, Integer> uses = new HashMap<>();

    /**
     * Sets how many of the resident's next public quotes refuse.
     *
     * @param actor the resident's actor
     * @param times uses, 0 to clear
     * @return the uses now set
     */
    public int set(final ActorId actor, final int times) {
        final int bounded = Math.max(0, Math.min(MAX_USES, times));
        if (bounded == 0) {
            this.uses.remove(actor);
        } else {
            this.uses.put(actor, bounded);
        }
        return bounded;
    }

    /** @param actor a resident's actor @return the uses left for it */
    public int remaining(final ActorId actor) {
        return this.uses.getOrDefault(actor, 0);
    }

    /**
     * @param quote a quote as judged
     * @return the same quote, or its refused form while a use remains for its actor and the player was asked to give
     */
    public VillagerTradeQuote apply(final VillagerTradeQuote quote) {
        final int left = this.uses.getOrDefault(quote.actorId(), 0);
        if (left < 1 || quote.playerLines().isEmpty()) {
            return quote;
        }
        this.set(quote.actorId(), left - 1);
        final List<ExchangeLine> doubled = quote.playerLines().stream()
            .map(line -> new ExchangeLine(line.item(), Math.multiplyExact(line.amount(), 2))).toList();
        return new VillagerTradeQuote(quote.actorId(), quote.identityId(), quote.playerId(), quote.quotedTick(), quote.residentLines(),
            quote.playerLines(), quote.gives(), quote.gets(), quote.ask(), false, Optional.of("price_too_low"), Optional.of(doubled),
            Optional.empty(), quote.spare());
    }
}
