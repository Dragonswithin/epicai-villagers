package ai.epic.villagers.api;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * One trip of a travelling trader to another village (since Villagers API 2.15;
 * villagers who go from village to village to trade, so a village gets what it cannot make).
 *
 * <p>A trader is a resident of the merchant or trader role. It stays a resident of its own village,
 * with its bed and identity, while away. It carries its village's surplus out and a list of what its
 * village needs and cannot make, sells and buys in the host village by the resident-trade rule
 * ({@link VillagerDeal}), and brings what it bought back to its village's storehouse. Barter only.
 * Ticks are server ticks of the process that reports them: after a server restart a resumed trip's
 * {@code startedTick} and {@code arrivedTick} are counted from that restart. Immutable and
 * Bukkit-free.</p>
 *
 * @param visitId the trip's identity
 * @param trader the trader's actor and character
 * @param homeVillage the trader's own village, as {@link VillagerResidentProfile#villageKey()}
 * @param hostVillage the village it visits
 * @param state where the trip stands
 * @param carried what it took from its village's storehouse to sell
 * @param wanted the items its village's residents lack and its own chests cannot fill, which it looks to buy
 *     (since Villagers API 2.16: raw goods too, whoever at home could make them)
 * @param startedTick server tick the trip was decided
 * @param arrivedTick server tick it arrived in the host village, empty before that
 * @param endedTick server tick the trip ended, empty while under way
 * @param outcome why the trip ended, empty while under way: {@code returned}, {@code died}, or
 *     {@code abandoned_<reason>} ({@code too_late}, {@code danger}, {@code road}, {@code parked})
 */
public record VillagerVisit(
    VillagerVisitId visitId,
    VillagerEncounterParty trader,
    String homeVillage,
    String hostVillage,
    VillagerVisitState state,
    List<ExchangeLine> carried,
    List<ItemKey> wanted,
    long startedTick,
    Optional<Long> arrivedTick,
    Optional<Long> endedTick,
    Optional<String> outcome
) {
    /** Validates and copies the components. */
    public VillagerVisit {
        Objects.requireNonNull(visitId, "visitId");
        Objects.requireNonNull(trader, "trader");
        Objects.requireNonNull(homeVillage, "homeVillage");
        Objects.requireNonNull(hostVillage, "hostVillage");
        Objects.requireNonNull(state, "state");
        carried = List.copyOf(Objects.requireNonNull(carried, "carried"));
        wanted = List.copyOf(Objects.requireNonNull(wanted, "wanted"));
        arrivedTick = arrivedTick == null ? Optional.empty() : arrivedTick;
        endedTick = endedTick == null ? Optional.empty() : endedTick;
        outcome = outcome == null ? Optional.empty() : outcome;
        if ((state == VillagerVisitState.HOME) != outcome.isPresent()) {
            throw new IllegalArgumentException("Exactly an ended trip names its outcome.");
        }
    }
}
