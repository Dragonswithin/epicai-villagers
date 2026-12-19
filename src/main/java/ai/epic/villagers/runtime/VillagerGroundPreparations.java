package ai.epic.villagers.runtime;

import ai.epic.villagers.runtime.VillagerResidentCapture.Village;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import jdk.jfr.Category;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * Retains the immutable ground rows and placement order last requested by each village's builders.
 * In the nine server ticks before the next ordinary repair check, a changed journal or center may
 * be ranked using the previous decision's fill. Only villages that actually requested an order
 * in the last check or a subsequent continuation participate. Each callback handles at most one village; a requested sparse-dispatch coordinate
 * index can advance by one bounded page. Partial indexes yield their turn to other villages.
 * {@link VillagerRepairs} supplies the current raw journal, stock choice, smelter and center after
 * settlement on every dispatch. A mismatch is resolved immediately on that same server tick.
 * Bounds, holdings, reservations, connected loads and world actions are never prepared here.
 * Each rank asks {@link #carrying} which cells carry something the village builds or keeps. A plan made while
 * the journal stands unchanged is seen at the next rank, which the next mended or damaged cell brings.
 * The host clears this in-memory state on rest, park or shutdown. An opt-in flight recording measures
 * only an on-duty cache miss, including successful settlements made by this duty before that selection.
 */
final class VillagerGroundPreparations {
    private final VillagerGroundDamage ground;
    private final Map<String, VillagerGroundOrder> orders = new HashMap<>();
    private final Map<String, Long> lastSelection = new HashMap<>();
    private VillagerSurveySchedule.Later later;
    private LongSupplier clock;
    private Predicate<Village> allowed;
    private ArrayDeque<Village> pending;
    private Runnable cancel;
    private long observedDuty = Long.MIN_VALUE;
    private Map<String, Integer> settlements;
    private java.util.function.Function<String, Predicate<VillagerGroundRepairLoads.Point>> carrying = village -> cell -> false;

    /**
     * @param carrying for a village key, whether one of its cells carries something it builds or keeps
     *     ({@link VillagerGroundSupports#of}), which a rank puts ahead of open ground; no cell until told
     */
    void carrying(final java.util.function.Function<String, Predicate<VillagerGroundRepairLoads.Point>> carrying) {
        this.carrying = java.util.Objects.requireNonNull(carrying, "carrying");
    }

    void beginDuty(long tick) {
        observedDuty = GroundRankMiss.TYPE.isEnabled() ? tick : Long.MIN_VALUE;
        if (settlements != null) settlements.clear();
    }

    /** The journal still owns settlement. Count only its successful removals for this repair duty. */
    void settled(String village, int x, int y, int z, boolean mended) {
        if (ground.settleIfKept(village, x, y, z, mended) && observedDuty != Long.MIN_VALUE) {
            if (settlements == null) settlements = new HashMap<>();
            settlements.merge(village, 1, Integer::sum);
        }
    }

    VillagerGroundPreparations(VillagerGroundDamage ground) {
        this.ground = ground;
    }

    void scheduleWith(VillagerSurveySchedule.Later later, LongSupplier clock, Predicate<Village> allowed) {
        clear();
        this.later = later;
        this.clock = clock;
        this.allowed = allowed;
    }

    VillagerGroundOrder select(long tick, Village village, Optional<String> fill, boolean smelts) {
        final String key = village.key();
        final var journal = ground.journal(key);
        final var order = orders.get(key);
        lastSelection.put(key, tick);
        if (order != null && journal == order.journal && order.smelts == smelts && order.fill.equals(fill)
                && order.sameCenter(village.world(), village.center())) return order;
        if (!GroundRankMiss.TYPE.isEnabled()) return rank(village, journal, fill, smelts);

        final var event = new GroundRankMiss();
        event.serverTick = tick;
        event.villageKey = key;
        event.causeMask = order == null ? GroundRankMiss.COLD
            : (journal != order.journal ? GroundRankMiss.JOURNAL : 0)
                | (smelts != order.smelts ? GroundRankMiss.SMELTER : 0)
                | (!order.fill.equals(fill) ? GroundRankMiss.FILL : 0)
                | (!order.sameCenter(village.world(), village.center()) ? GroundRankMiss.CENTER : 0);
        event.previousRows = order == null ? -1 : order.journal.rows().size();
        event.currentRows = journal.rows().size();
        event.settledThisDuty = observedDuty != tick ? -1 : settlements == null ? 0 : settlements.getOrDefault(key, 0);
        event.begin();
        final VillagerGroundOrder result = rank(village, journal, fill, smelts);
        event.end();
        event.rankedRows = result.rankedCount();
        event.unfilledRows = result.unfilled();
        event.commit();
        return result;
    }

    private VillagerGroundOrder rank(Village village, VillagerGroundDamage.Journal journal,
            Optional<String> fill, boolean smelts) {
        final var order = new VillagerGroundOrder(journal, fill, smelts, village.world(), village.center(),
            this.carrying.apply(village.key()));
        orders.put(village.key(), order);
        return order;
    }

    /** Duration of one actual on-duty rank. A cold lookup has no previous inputs to compare. */
    @Name("ai.epic.villagers.GroundRankMiss")
    @Category({"EpicAI", "Villagers"})
    @Enabled(false)
    @StackTrace(false)
    static final class GroundRankMiss extends Event {
        private static final EventType TYPE = EventType.getEventType(GroundRankMiss.class);
        static final int COLD = 1, JOURNAL = 2, SMELTER = 4, FILL = 8, CENTER = 16;
        long serverTick;
        String villageKey;
        int causeMask;
        int previousRows;
        int currentRows;
        int settledThisDuty;
        int rankedRows;
        int unfilledRows;
    }

    private boolean changed(Village village, VillagerGroundOrder order) {
        return !ground.current(village.key(), order.journal) || !order.sameCenter(village.world(), village.center());
    }

    /** Compatibility entry for an explicitly scheduled common check. */
    void beforeCheck(long tick, long due, VillagerResidentCapture capture, Set<String> alarmed) {
        beforeCheck(tick, due, capture, alarmed, key -> lastSelection.getOrDefault(key, Long.MIN_VALUE)
            >= due - VillagerRepairs.CHECK_PERIOD_TICKS);
    }

    void beforeCheck(long tick, long due, VillagerResidentCapture capture, Set<String> alarmed, Predicate<String> eligible) {
        if (later == null || lastSelection.isEmpty() || due - tick != VillagerRuntimeHost.PERIOD_TICKS) return;
        final ArrayDeque<Village> candidates = new ArrayDeque<>();
        for (Village village : capture.villages().values()) {
            final String key = village.key();
            final var order = orders.get(key);
            if (order != null && eligible.test(key)
                    && !alarmed.contains(key) && ground.count(key) > 0
                    && (changed(village, order) || order.needsAvailabilityPage())) candidates.add(village);
        }
        if (!candidates.isEmpty()) {
            pending = candidates;
            schedule(candidates, tick + 1, due);
        }
    }

    private void schedule(ArrayDeque<Village> candidates, long target, long due) {
        cancel = later.schedule(1, () -> prepareOne(candidates, target, due));
    }

    private void prepareOne(ArrayDeque<Village> candidates, long target, long due) {
        if (pending != candidates) return;
        cancel = null;
        final long tick = clock.getAsLong();
        if (tick != target || tick >= due) {
            pending = null;
            return;
        }
        final var village = candidates.removeFirst();
        final var old = orders.get(village.key());
        if (old != null && allowed.test(village) && village.center().getWorld() == village.world()
                && ground.count(village.key()) > 0) {
            VillagerGroundOrder current = old;
            if (changed(village, old)) {
                final var journal = ground.journal(village.key());
                current = rank(village, journal, journal.needsFill() ? old.fill : Optional.empty(), old.smelts);
                current.inheritAvailabilityDemand(old);
            }
            if (current.needsAvailabilityPage() && current.prepareAvailabilityPage(village.key())) candidates.addLast(village);
        }
        if (!candidates.isEmpty() && tick + 1 < due) schedule(candidates, tick + 1, due);
        else pending = null;
    }

    void cancelInterval() {
        pending = null;
        if (cancel != null) {
            cancel.run();
            cancel = null;
        }
    }

    void retain(Set<String> villages) {
        orders.keySet().retainAll(villages);
        lastSelection.keySet().retainAll(villages);
    }

    void forget(String village) {
        orders.remove(village);
        lastSelection.remove(village);
    }

    void clear() {
        cancelInterval();
        orders.clear();
        lastSelection.clear();
        settlements = null;
        observedDuty = Long.MIN_VALUE;
    }
}
