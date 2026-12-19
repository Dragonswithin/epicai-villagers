package ai.epic.villagers.api;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.trade.ExchangeLine;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * A resident's price for one proposed exchange with a player, now (since Villagers API 2.11), from
 * {@link VillagerRequestService#quote}. A {@code TRADE} request is judged by the same rule when it
 * is submitted, so an acceptable quote passes unless the resident's inventory, wishes or
 * dispositions changed meanwhile.
 *
 * <p>Worths are in EpicAI-Core's economy unit, one diamond at base (since 2.20). {@code ask} is the least the resident
 * would take for what it gives: {@code gives × (0.75 + 0.5 × SHREWDNESS)} at Core's shipped factors, so a neutral
 * character swaps at value, a shrewd
 * one wants up to a quarter more and an easy-going one takes up to a quarter less. The counters are
 * offered only when the price is the reason for refusal, and are rounded in the resident's favour:
 * up for what the player gives, down for what the resident gives.</p>
 *
 * @param actorId the resident's Core actor
 * @param identityId the character
 * @param playerId the player
 * @param quotedTick server tick of the quote
 * @param residentLines the lines the resident would give, valued, in the order asked
 * @param playerLines the lines the player would give, valued, in the order asked
 * @param gives what the resident gives up, in its eyes (the sum of {@code residentLines})
 * @param gets what it receives, in its eyes (the sum of {@code playerLines})
 * @param ask the least {@code gets} it would take for {@code residentLines}
 * @param acceptable whether it would make this exchange now
 * @param refusal why not ({@code item_not_carried}, {@code item_needed}, {@code price_too_low}, in
 *     that precedence); empty when acceptable
 * @param counterPlayerGives on {@code price_too_low}, the player's own lines scaled up in whole
 *     amounts to the least that meets the ask; empty otherwise or when the player offered nothing
 *     the resident values
 * @param counterResidentGives on {@code price_too_low}, the most of the resident's own lines, in
 *     whole amounts, that the player's offer pays for; empty otherwise or when not even one item is
 *     paid for
 * @param spare everything the resident can part with now, valued
 */
public record VillagerTradeQuote(
    ActorId actorId,
    UUID identityId,
    UUID playerId,
    long quotedTick,
    List<VillagerQuoteLine> residentLines,
    List<VillagerQuoteLine> playerLines,
    double gives,
    double gets,
    double ask,
    boolean acceptable,
    Optional<String> refusal,
    Optional<List<ExchangeLine>> counterPlayerGives,
    Optional<List<ExchangeLine>> counterResidentGives,
    List<VillagerQuoteLine> spare
) {
    /** Validates and copies the components. */
    public VillagerTradeQuote {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(identityId, "identityId");
        Objects.requireNonNull(playerId, "playerId");
        residentLines = List.copyOf(Objects.requireNonNull(residentLines, "residentLines"));
        playerLines = List.copyOf(Objects.requireNonNull(playerLines, "playerLines"));
        refusal = refusal == null ? Optional.empty() : refusal;
        counterPlayerGives = counterPlayerGives == null ? Optional.empty() : counterPlayerGives.map(List::copyOf);
        counterResidentGives = counterResidentGives == null ? Optional.empty() : counterResidentGives.map(List::copyOf);
        spare = List.copyOf(Objects.requireNonNull(spare, "spare"));
        if (acceptable == refusal.isPresent()) {
            throw new IllegalArgumentException("A quote is acceptable exactly when it names no refusal.");
        }
    }
}
