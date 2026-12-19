package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerWish;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * What {@link VillagerCrafting} remembers of an order another owner cut short, which the crafting order lifecycle asks
 * when the same crafter takes an order again.
 *
 * <p>A cut-short order keeps its receiver, its item, its progress clock and the materials it still needed
 * ({@link #record}): taken again by the same crafter, the same order keeps its clock (Minds, 2026-11-13: Willow's bow,
 * waiting on string nobody had, was cut short by every trade encounter and taken again with a new clock, so it was
 * never shelved), and until then its materials stay an open need of the crafter. A rest or park shifts every clock
 * ({@link #idled}). A crafter kept from taking it again says so once until it is free ({@link #sayHeldOnce}). A craft
 * Core still runs after a cancel did not stop it keeps its crafter draining ({@link #drainUntil}) until Core ends it or
 * its step's timeout passes ({@link #drain}). Memory only. Server-thread only.</p>
 */
final class VillagerCutShortOrders {
    /**
     * An order cut short by another owner: whose it was, what it made, its progress clock, and the materials it still
     * needed.
     */
    record CutShort(ActorId receiver, ItemKey target, long progressTick, List<VillagerWish> materials) {
        CutShort {
            materials = List.copyOf(materials);
        }
    }

    /** A craft Core still runs for a crafter whose order was cut short, until its end or {@code untilTick}. */
    private record Drain(UUID requestId, long untilTick,boolean craft) {
    }

    private final VillagerWorkOutcomes outcomes;
    private final VillagerCraftDispatch crafts;
    private final Map<ActorId, CutShort> cut = new HashMap<>();
    private final Set<ActorId> heldSaid = new HashSet<>();
    private final Map<ActorId, Drain> draining = new HashMap<>();

    /** @param outcomes Core step ends, for a craft still draining */
    VillagerCutShortOrders(final VillagerWorkOutcomes outcomes,final VillagerCraftDispatch crafts) {
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");this.crafts=Objects.requireNonNull(crafts);
    }

    /** Remembers an order cut short for its crafter. */
    void record(final ActorId crafter, final ActorId receiver, final ItemKey target, final long progressTick, final List<VillagerWish> materials) {
        this.cut.put(crafter, new CutShort(receiver, target, progressTick, materials));
    }

    /** @return a crafter's cut-short order, if any */
    Optional<CutShort> of(final ActorId crafter) {
        return Optional.ofNullable(this.cut.get(crafter));
    }

    /** @return a crafter's cut-short order, forgotten now that it takes an order again */
    Optional<CutShort> take(final ActorId crafter) {
        return Optional.ofNullable(this.cut.remove(crafter));
    }

    /** Moves every cut-short order's clock on by the time the villages did not work. */
    void idled(final long ticks) {
        this.cut.replaceAll((crafter, order) -> new CutShort(order.receiver(), order.target(), order.progressTick() + ticks, order.materials()));
    }

    /** @return whether a held crafter's wait to take its order again is to be said now, once until it is free */
    boolean sayHeldOnce(final ActorId crafter) {
        return this.heldSaid.add(crafter);
    }

    /** Notes that a crafter is free, so its next wait is said again. */
    void free(final ActorId crafter) {
        this.heldSaid.remove(crafter);
    }

    /** Keeps a crafter draining until Core ends a craft it still runs, or {@code untilTick}. */
    void drainUntil(final ActorId crafter, final UUID requestId, final long untilTick,final boolean craft) {
        this.draining.put(crafter, new Drain(requestId, untilTick,craft));
    }

    /** @return whether Core still runs a cut-short order's craft for a crafter */
    boolean draining(final ActorId crafter) {
        return this.draining.containsKey(crafter);
    }

    /** @return the crafters whose cut-short order's craft Core still runs */
    Set<ActorId> drainingIds() {
        return Set.copyOf(this.draining.keySet());
    }

    /**
     * Lets a draining crafter go once Core's craft for it has ended or its step timeout has passed.
     *
     * @param currentTick server tick
     * @param completed told each crafter whose craft Core completed, for the failure backoff
     */
    void drain(final long currentTick, final Consumer<ActorId> completed) {
        this.draining.entrySet().removeIf(entry -> {
            Optional<VillagerWorkOutcomes.Outcome> outcome = entry.getValue().craft() ? this.crafts.poll(entry.getValue().requestId()) : this.outcomes.outcome(entry.getValue().requestId());
            if(outcome.isEmpty() && entry.getValue().craft() && currentTick>=entry.getValue().untilTick()) {
                outcome=this.crafts.cancelAndPoll(entry.getValue().requestId());if(outcome.isEmpty()) { return false; }
            }
            if (outcome.isEmpty() && currentTick < entry.getValue().untilTick()) {
                return false;
            }
            if(entry.getValue().craft()) { this.crafts.ack(entry.getValue().requestId()); }
            this.outcomes.forget(entry.getValue().requestId());
            if (outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false)) {
                completed.accept(entry.getKey());
            }
            return true;
        });
    }

    /** Forgets everything; a craft still draining is no longer followed. */
    void clear() {
        this.cut.clear();
        this.heldSaid.clear();
        this.draining.values().forEach(drain -> this.outcomes.forget(drain.requestId()));
        this.draining.clear();
    }
}
