package ai.epic.villagers.api;

import ai.epic.core.api.trade.ExchangeLine;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * One trade two residents of a village tried with each other (since Villagers API 2.13). Villagers
 * decides and carries out every deal by its own rule ({@code docs/consumer-api.md}, "Trades Between
 * Residents"); a consumer reads it from the encounter the two stopped for
 * ({@link VillagerEncounter#deal()}), from {@link VillagerEncounterService#deals}, or from a
 * {@link VillagerEncounterEventKind#DEAL} event, so a resident can speak of it.
 *
 * <p>The buyer wished for the goods and went to the seller; it pays in one kind of item.
 * {@code sellerFloor} and {@code buyerCeiling} are whole counts of that payment item: the least the
 * seller would take for the goods and the most the buyer would give. For {@link
 * VillagerDealOutcome#NO_DEAL}, {@code buyerGives} is the buyer's best offer ({@code buyerCeiling}
 * of the payment item, possibly none) and {@code sellerFloor} is what the seller asked, so a
 * resident can say "she wanted three, I offered two". For the other outcomes {@code buyerGives} is
 * the agreed payment, between the two.</p>
 *
 * @param dealId identity, the same from {@code AGREED} to its final outcome
 * @param villageKey the village
 * @param encounterId the encounter the two stopped for
 * @param seller the resident that gives the goods
 * @param buyer the resident that wished for them and pays
 * @param sellerGives the goods, one line
 * @param buyerGives the payment, one line, or none for a {@code NO_DEAL} in which the buyer could
 *     offer nothing
 * @param outcome where the deal stands
 * @param code a stable lowercase code: {@code agreed}, {@code struck}, for {@code NO_DEAL}
 *     {@code price_too_low} (the buyer would not pay the seller's floor) or {@code nothing_to_pay}
 *     (it would, but cannot spare that much), and for {@code FAILED} Core's exchange code or
 *     {@code exchange_timed_out} or {@code cancelled}
 * @param rounds how hard the haggle was, 1 to 4, for the telling only
 * @param sellerFloor the least of the payment item the seller would take, at least 1
 * @param buyerCeiling the most of the payment item the buyer would give and can spare, at least 0
 * @param decidedTick server tick the two agreed or failed to
 * @param endedTick server tick the outcome became final; empty while {@code AGREED}
 */
public record VillagerDeal(
    VillagerDealId dealId,
    String villageKey,
    VillagerEncounterId encounterId,
    VillagerEncounterParty seller,
    VillagerEncounterParty buyer,
    List<ExchangeLine> sellerGives,
    List<ExchangeLine> buyerGives,
    VillagerDealOutcome outcome,
    String code,
    int rounds,
    int sellerFloor,
    int buyerCeiling,
    long decidedTick,
    Optional<Long> endedTick
) {
    /** Validates and copies the components. */
    public VillagerDeal {
        Objects.requireNonNull(dealId, "dealId");
        Objects.requireNonNull(villageKey, "villageKey");
        Objects.requireNonNull(encounterId, "encounterId");
        Objects.requireNonNull(seller, "seller");
        Objects.requireNonNull(buyer, "buyer");
        sellerGives = List.copyOf(Objects.requireNonNull(sellerGives, "sellerGives"));
        buyerGives = List.copyOf(Objects.requireNonNull(buyerGives, "buyerGives"));
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(code, "code");
        endedTick = endedTick == null ? Optional.empty() : endedTick;
        if (sellerGives.size() != 1 || buyerGives.size() > 1) {
            throw new IllegalArgumentException("A deal moves one kind of goods for at most one kind of payment.");
        }
        if (buyerGives.isEmpty() && outcome != VillagerDealOutcome.NO_DEAL) {
            throw new IllegalArgumentException("Only a deal that was not struck may lack a payment.");
        }
        if (rounds < 1 || rounds > 4 || sellerFloor < 1 || buyerCeiling < 0) {
            throw new IllegalArgumentException("Rounds lie within 1 to 4, the floor is at least 1 and the ceiling at least 0.");
        }
        if (outcome.isFinal() != endedTick.isPresent()) {
            throw new IllegalArgumentException("Exactly a final deal carries its end tick.");
        }
    }

    /**
     * @param identityId a character
     * @return true when it is the seller or the buyer
     */
    public boolean involves(final java.util.UUID identityId) {
        return this.seller.identityId().equals(identityId) || this.buyer.identityId().equals(identityId);
    }

    /**
     * This deal at its final outcome.
     *
     * @param finalOutcome {@link VillagerDealOutcome#STRUCK} or {@link VillagerDealOutcome#FAILED}
     * @param finalCode the code that goes with it
     * @param tick server tick it became final
     * @return the final deal
     */
    public VillagerDeal ended(final VillagerDealOutcome finalOutcome, final String finalCode, final long tick) {
        return new VillagerDeal(this.dealId, this.villageKey, this.encounterId, this.seller, this.buyer, this.sellerGives,
            this.buyerGives, finalOutcome, finalCode, this.rounds, this.sellerFloor, this.buyerCeiling, this.decidedTick,
            Optional.of(tick));
    }
}
