package ai.epic.villagers.runtime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Completes the ordinary standpoint checks deferred by scoped work-kind reads in
 * {@link VillagerVillageFeatureCatalog}. Each remembered village has a stable slot between
 * host passes. Extra villages share the least populated slot, retaining one opportunity per ten
 * server ticks. The callback reads current catalog entries on the server thread. Explicit counts
 * and each physical selection can still validate immediately. {@link VillagerFeatureSurveys}
 * cancels pending callbacks on rest, parking, failure or stop.
 */
final class VillagerCatalogUpkeep {
    private final VillagerVillageFeatureCatalog catalog;
    private final LongSupplier clock;
    private final BooleanSupplier allowed;
    private final VillagerSurveySchedule.Later later;
    private final List<Set<String>> slots = new ArrayList<>();
    private final Map<Integer, Runnable> pending = new LinkedHashMap<>();
    private long lastHost = Long.MIN_VALUE;
    private long generation;

    VillagerCatalogUpkeep(VillagerVillageFeatureCatalog catalog, LongSupplier clock,
                          BooleanSupplier allowed, VillagerSurveySchedule.Later later) {
        this.catalog = catalog;
        this.clock = clock;
        this.allowed = allowed;
        this.later = later;
        for (int offset = 1; offset < VillagerRuntimeHost.PERIOD_TICKS; offset++) {
            slots.add(new LinkedHashSet<>());
        }
    }

    /** Only an admitted complete awake pass can queue its following interstitial ticks. */
    void admit(long hostTick) {
        suspend();
        var keys = catalog.retainedVillages();
        var unassigned = new LinkedHashSet<>(keys);
        var current = Set.copyOf(keys);
        for (var slot : slots) {
            slot.retainAll(current);
            unassigned.removeAll(slot);
        }
        // A newly remembered village, or one returning after a missed/parked pass, may already
        // have a deferred read. Service that original boundary before moving it to its normal slot.
        if (lastHost != Long.MIN_VALUE && hostTick - lastHost != VillagerRuntimeHost.PERIOD_TICKS) {
            keys.forEach(catalog::featureCount);
        } else {
            unassigned.forEach(catalog::featureCount);
        }
        lastHost = hostTick;
        for (var key : unassigned) {
            var smallest = slots.getFirst();
            for (var slot : slots) if (slot.size() < smallest.size()) smallest = slot;
            smallest.add(key);
        }
        long interval = generation;
        for (int i = 0; i < slots.size(); i++) {
            var slot = slots.get(i);
            int offset = i + 1;
            if (!slot.isEmpty()) pending.put(offset, later.schedule(offset, () -> {
                if (generation != interval) return;
                pending.remove(offset);
                if (clock.getAsLong() != hostTick + offset || !allowed.getAsBoolean()) return;
                for (var key : slot) catalog.featureCount(key);
            }));
        }
    }

    /** Retains slot assignment while invalidating even a callback already removed from the scheduler. */
    void suspend() {
        generation++;
        pending.values().forEach(Runnable::run);
        pending.clear();
    }

    void clear() {
        suspend();
        slots.forEach(Set::clear);
        lastHost = Long.MIN_VALUE;
    }
}
