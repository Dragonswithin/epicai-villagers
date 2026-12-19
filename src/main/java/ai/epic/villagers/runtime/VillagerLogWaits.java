package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerWish;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Tracks how long a village need has waited for wood. {@link VillagerCrafting#waitingLogDemand} supplies its actual
 * outstanding bill to {@link VillagerForestWorkCoordinator}, which may admit one matching tree under the village floor.
 *
 * <p>A wait starts when a need order of the village first waits on a log, and keeps the order and its latest outstanding material wishes.
 * It ends when a need order of the village is worked that waits on no log ("supplied"), or when no order has waited on
 * a log for {@link #GAP_TICKS}; an order dropped for making no progress and set aside still counts within that gap,
 * since the log is what it lacked. {@link #observe} reports that bill once the wait has lasted {@link #WAIT_TICKS}.
 * Memory only. Server-thread only.</p>
 */
final class VillagerLogWaits {
    /** How long a need order waits on a log nobody brings before it is reported. */
    static final long WAIT_TICKS = 1_200L;
    /** How long a village must have had no order waiting on a log before a new wait starts from nothing. */
    static final long GAP_TICKS = 12_000L;

    /** Each village's initial and latest server ticks with a waiting order. */
    private final Map<String, long[]> waits = new HashMap<>();
    private final Map<String, Demand> targets = new HashMap<>();
    private static final Set<ItemKey> TREE_LOGS = Arrays.stream(VillagerTreeKind.values())
        .map(VillagerTreeKind::log).collect(Collectors.toUnmodifiableSet());

    /** The product and its outstanding log wishes preserve the recipe quantities and accepted items. */
    record Demand(String target, List<VillagerWish> materials) {
        Demand {
            materials = List.copyOf(materials);
        }

        static Optional<Demand> from(ItemKey target, List<VillagerWish> outstanding) {
            var logs = outstanding.stream().filter(wish -> wish.accepted().stream().anyMatch(TREE_LOGS::contains)).toList();
            return logs.isEmpty() ? Optional.empty() : Optional.of(new Demand(target.value(), logs));
        }

        /** Fewer eligible species means a less substitutable wish. A product-only registration historically accepted any tree. */
        Map<String, Integer> speciesRanks() {
            var ranks = new HashMap<String, Integer>();
            if (materials.isEmpty()) {
                TREE_LOGS.forEach(item -> ranks.put(item.value(), 1));
            }
            for (var wish : materials) {
                var roots = wish.accepted().stream().filter(TREE_LOGS::contains).distinct().toList();
                for (var root : roots) {
                    ranks.merge(root.value(), roots.size(), Math::min);
                }
            }
            return ranks;
        }
    }

    /**
     * Notes what a village's orders show now and reports a wait that has lasted.
     *
     * @param villageKey village cluster key
     * @param waiting product and unsatisfied wood bill of the current need order, empty when none waits on wood
     * @param supplied whether a need order of the village is being worked that waits on no log
     * @param currentTick server tick
     * @return the latest unsatisfied wood bill, once some order has waited {@link #WAIT_TICKS}
     */
    Optional<Demand> observe(final String villageKey, final Optional<Demand> waiting, final boolean supplied, final long currentTick) {
        long[] wait = this.waits.get(villageKey);
        if (wait != null && (supplied || currentTick - wait[1] > GAP_TICKS)) {
            this.waits.remove(villageKey);
            this.targets.remove(villageKey);
            wait = null;
        }
        if (waiting.isPresent()) {
            if (wait == null) {
                wait = new long[] {currentTick, currentTick};
                this.waits.put(villageKey, wait);
            }
            wait[1] = currentTick;
            this.targets.put(villageKey, waiting.orElseThrow());
        }
        return mature(villageKey, currentTick);
    }

    /** Reports the mature bill on the original crafting clock without changing any wait. */
    Optional<Demand> mature(String village, long tick) {
        var wait = this.waits.get(village);
        return wait != null && tick - wait[0] >= WAIT_TICKS && tick - wait[1] <= GAP_TICKS
            ? Optional.ofNullable(this.targets.get(village)) : Optional.empty();
    }

    /** Ends the exact product wait after its last outstanding order was explicitly satisfied or withdrawn. */
    void resolved(String village, ItemKey target) {
        var demand = targets.get(village);
        if (demand != null && demand.target().equals(target.value())) {
            waits.remove(village);
            targets.remove(village);
        }
    }

    /** Removes time spent at rest from both the wait age and the continuity gap. */
    void idled(long ticks) {
        for (long[] wait : this.waits.values()) {
            wait[0] += ticks;
            wait[1] += ticks;
        }
    }

    /** Reports the original forestry-observed wait without advancing its clock. */
    String evidence(String village, long tick) {
        var wait = this.waits.get(village);
        var demand = this.targets.get(village);
        if (wait == null || demand == null) return "wood_wait=none";
        return "wood_wait=" + demand.target() + " wood_wait_age=" + (tick - wait[0])
            + " wood_wait_last_seen=" + (tick - wait[1]) + " wood_species="
            + String.join(",", new java.util.TreeSet<>(demand.speciesRanks().keySet()));
    }

    /** Forgets every wait. */
    void clear() {
        this.waits.clear();
        this.targets.clear();
    }
}
