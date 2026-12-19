package ai.epic.villagers.api;

import ai.epic.core.api.actor.ActorId;
import java.util.Objects;
import java.util.Optional;

/**
 * Two residents of one village who have stopped to face each other for a bounded time (since
 * Villagers API 2.9). Villagers starts every encounter by its own policy and holds both residents
 * itself; what they say is the consumer's.
 *
 * @param encounterId identity
 * @param villageKey the village, as {@link VillagerResidentProfile#villageKey()}
 * @param first one resident
 * @param second the other resident; for {@link VillagerEncounterCause#HAND_OVER} the receiver, the
 *     first being the giver; for {@link VillagerEncounterCause#TRADE} the buyer, the first being the
 *     seller
 * @param cause the occasion
 * @param startedTick server tick the encounter began
 * @param endsTick server tick it ends on its own unless extended
 *     ({@link VillagerEncounterService#extend}), never past
 *     {@code startedTick + }{@link VillagerEncounterService#MAX_ENCOUNTER_TICKS} * @param deal for {@link VillagerEncounterCause#TRADE}, the deal the two tried (since 2.13), as it
 *     stands now: {@link VillagerDealOutcome#AGREED} until Core has moved the goods, then final;
 *     empty for the other causes
 */
public record VillagerEncounter(
    VillagerEncounterId encounterId,
    String villageKey,
    VillagerEncounterParty first,
    VillagerEncounterParty second,
    VillagerEncounterCause cause,
    long startedTick,
    long endsTick,
    Optional<VillagerDeal> deal
) {
    /** Validates the components. */
    public VillagerEncounter {
        Objects.requireNonNull(encounterId, "encounterId");
        Objects.requireNonNull(villageKey, "villageKey");
        Objects.requireNonNull(first, "first");
        Objects.requireNonNull(second, "second");
        Objects.requireNonNull(cause, "cause");
        deal = deal == null ? Optional.empty() : deal;
        if (first.actorId().equals(second.actorId())) {
            throw new IllegalArgumentException("An encounter needs two residents.");
        }
        if (endsTick <= startedTick || endsTick - startedTick > VillagerEncounterService.MAX_ENCOUNTER_TICKS) {
            throw new IllegalArgumentException("An encounter lasts 1 to "
                + VillagerEncounterService.MAX_ENCOUNTER_TICKS + " ticks.");
        }
    }

    /**
     * An encounter without a deal.
     *
     * @param encounterId identity
     * @param villageKey the village
     * @param first one resident
     * @param second the other resident
     * @param cause the occasion
     * @param startedTick server tick the encounter began
     * @param endsTick server tick it ends on its own unless extended
     */
    public VillagerEncounter(
        final VillagerEncounterId encounterId,
        final String villageKey,
        final VillagerEncounterParty first,
        final VillagerEncounterParty second,
        final VillagerEncounterCause cause,
        final long startedTick,
        final long endsTick
    ) {
        this(encounterId, villageKey, first, second, cause, startedTick, endsTick, Optional.empty());
    }

    /**
     * @param newDeal the deal as it now stands
     * @return this encounter carrying it
     */
    public VillagerEncounter withDeal(final VillagerDeal newDeal) {
        return new VillagerEncounter(this.encounterId, this.villageKey, this.first, this.second, this.cause, this.startedTick,
            this.endsTick, Optional.of(newDeal));
    }

    /**
     * @param newEndsTick the new end
     * @return this encounter ending then
     */
    public VillagerEncounter endingAt(final long newEndsTick) {
        return new VillagerEncounter(this.encounterId, this.villageKey, this.first, this.second, this.cause, this.startedTick,
            newEndsTick, this.deal);
    }

    /**
     * @param currentTick server tick
     * @return ticks until the encounter ends on its own, 0 once it is due
     */
    public long ticksLeft(final long currentTick) {
        return Math.max(0L, this.endsTick - currentTick);
    }

    /**
     * @param actorId a resident
     * @return true when it is one of the two
     */
    public boolean involves(final ActorId actorId) {
        return this.first.actorId().equals(actorId) || this.second.actorId().equals(actorId);
    }
}
