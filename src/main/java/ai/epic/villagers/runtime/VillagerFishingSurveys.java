package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import org.bukkit.Location;

/**
 * Pages fresh fishing-water searches for {@link VillagerFishing} between its ordinary server-thread
 * duties. Each page advances one village. Only the duty owner may adopt a completed result after
 * checking the current fisher, geometry and bank. A suspension discards all observations and callbacks.
 */
final class VillagerFishingSurveys {
    static final int OFFSETS_PER_PAGE = 64;
    private final VillagerSurveySchedule.Later later;
    private final LongSupplier clock;
    private final Predicate<VillagerResidentView> allowed;
    private final Map<String, Round> rounds = new LinkedHashMap<>();
    private Runnable cancel;
    private long generation;
    private long nextDuty;

    record Round(VillagerResidentView fisher, Location center, int radius, VillagerFishingWaters.Search search) {
        boolean matches(VillagerResidentCapture.Village village, int range, VillagerResidentView view) {
            return view != null && village != null && view.actorId().equals(fisher.actorId())
                && view.resident().identityId().equals(fisher.resident().identityId())
                && view.snapshot().providerKey().equals(fisher.snapshot().providerKey())
                && view.villageKey().equals(village.key()) && village.world() == center.getWorld()
                && view.world() == village.world() && range == radius
                && village.center().getBlockX() == center.getBlockX()
                && village.center().getBlockY() == center.getBlockY()
                && village.center().getBlockZ() == center.getBlockZ();
        }
    }

    VillagerFishingSurveys(VillagerSurveySchedule.Later later, LongSupplier clock, Predicate<VillagerResidentView> allowed) {
        this.later = later;
        this.clock = clock;
        this.allowed = allowed;
    }

    void begin(long tick, VillagerResidentCapture capture, Set<String> alarms, Set<ActorId> busy,
               Set<ActorId> edge, ToIntFunction<String> radius) {
        cancelPage();
        nextDuty = tick + VillagerRuntimeHost.PERIOD_TICKS;
        rounds.entrySet().removeIf(entry -> {
            Round round = entry.getValue();
            var actor = round.fisher.actorId();
            String key = entry.getKey();
            return !capture.complete() || alarms.contains(key) || busy.contains(actor) || edge.contains(actor)
                || !round.matches(capture.villages().get(key), radius.applyAsInt(key), capture.byActor(actor).orElse(null));
        });
        schedule(tick);
    }

    void request(VillagerResidentCapture.Village village, int radius, VillagerResidentView fisher, VillagerFishingWaters waters) {
        Round prior = rounds.get(village.key());
        if (prior != null && prior.matches(village, radius, fisher)) return;
        Location center = village.center().clone();
        rounds.put(village.key(), new Round(fisher, center, radius, waters.new Search(center, radius)));
        schedule(clock.getAsLong());
    }

    boolean ready(String key) {
        Round round = rounds.get(key);
        return round != null && round.search.finished();
    }

    Round takeReady(String key) { return ready(key) ? rounds.remove(key) : null; }

    /** Fishers with a pending or ready bank observation in the current duty cycle. */
    Set<ActorId> pendingActorIds() {
        return rounds.values().stream().map(round -> round.fisher.actorId())
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    boolean hasReady() { return rounds.values().stream().anyMatch(round -> round.search.finished()); }

    boolean allowed(VillagerResidentView view) { return allowed.test(view); }

    void preempt(ActorId actor) { rounds.values().removeIf(round -> round.fisher.actorId().equals(actor)); }

    private void schedule(long tick) {
        if (cancel != null || tick + 1 >= nextDuty || rounds.values().stream().noneMatch(round -> !round.search.finished())) return;
        long stamp = generation;
        cancel = later.schedule(1, () -> {
            if (generation != stamp) return;
            cancel = null;
            long now = clock.getAsLong();
            if (now < nextDuty) {
                page();
                schedule(now);
            }
        });
    }

    /** Takes one bounded page globally, rotating unfinished villages behind their peers. */
    private void page() {
        Iterator<Map.Entry<String, Round>> iterator = rounds.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            var round = entry.getValue();
            if (round.search.finished()) continue;
            String key = entry.getKey();
            iterator.remove();
            if (allowed.test(round.fisher)) {
                // A deep-water column can inspect many more blocks than a dry one. Always finish
                // that column, then yield when the page has used its server-thread allowance.
                long start = System.nanoTime();
                for (int n = 0; n < OFFSETS_PER_PAGE; n++) {
                    round.search.advance(1);
                    if (round.search.finished() || System.nanoTime() - start >= 1_000_000L) break;
                }
                rounds.put(key, round);
            }
            return;
        }
    }

    private void cancelPage() {
        generation++;
        if (cancel != null) cancel.run();
        cancel = null;
    }

    void clear() { cancelPage(); rounds.clear(); }
}
