package ai.epic.villagers.runtime;

import java.util.Comparator;
import java.util.HashSet;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Schedules the loaded-world observations of {@link VillagerFeatureSurveys} between the host's
 * ordinary work passes. All scheduling and callbacks run on the server thread. A callback surveys
 * one village from the current capture. The deadline is measured from its actual observation.
 * Suspending cancels the outstanding callback; clearing also forgets the in-memory deadlines.
 */
final class VillagerSurveySchedule {
    /** Schedules one callback after the given number of server ticks and returns its cancellation. */
    interface Later {
        Runnable schedule(long delay, Runnable action);
    }

    /** Returns false when the captured world has unloaded and a fresh capture is needed. */
    interface Observation {
        boolean observe(VillagerResidentCapture.Village village, long tick);
    }

    /** Village keys remain unique, with longer-waiting villages first when deadlines coincide. */
    private record Due(String village, long tick, long order) { }

    private final LongSupplier clock;
    private final BooleanSupplier allowed;
    private final Later later;
    private final Observation observe;
    private final PriorityQueue<Due> due = new PriorityQueue<>(Comparator.comparingLong(Due::tick)
        .thenComparingLong(Due::order));
    private final Set<String> known = new HashSet<>();
    private Map<String,VillagerResidentCapture.Village> active = Map.of();
    private long nextHostTick;
    private long sequence;
    private Runnable cancel;

    VillagerSurveySchedule(LongSupplier clock, BooleanSupplier allowed, Later later,
            Observation observe) {
        this.clock = clock;
        this.allowed = allowed;
        this.later = later;
        this.observe = observe;
    }

    /** Admits the latest complete capture after rest, park and reconciliation have been checked. */
    void admit(long tick, Map<String,VillagerResidentCapture.Village> villages) {
        suspend();
        active = villages;
        if (known.retainAll(villages.keySet())) {
            due.removeIf(entry -> !known.contains(entry.village()));
        }
        for (var key : villages.keySet()) {
            if (known.add(key)) due.add(new Due(key, tick, sequence++));
        }
        nextHostTick = tick + VillagerRuntimeHost.PERIOD_TICKS;
        scheduleNext(tick);
    }

    private void scheduleNext(long tick) {
        if (active.isEmpty() || due.isEmpty()) return;
        long target = Math.max(tick + 1, due.element().tick());
        if (target < nextHostTick) cancel = later.schedule(target - tick, this::runOne);
    }

    private void runOne() {
        cancel = null;
        long now = clock.getAsLong();
        if (now >= nextHostTick || active.isEmpty() || !allowed.getAsBoolean()) return;
        var next = due.remove();
        var village = active.get(next.village());
        long nextDue = now + VillagerFeatureSurveys.SURVEY_PERIOD_TICKS;
        try {
            if (!observe.observe(village, now)) nextDue = nextHostTick;
        } finally {
            if (known.contains(next.village())) due.add(new Due(next.village(), nextDue, sequence++));
            scheduleNext(now);
        }
    }

    /** Cancels the current interval without advancing any waiting village's deadline. */
    void suspend() {
        if (cancel != null) {
            cancel.run();
            cancel = null;
        }
        active = Map.of();
    }

    void clear() {
        suspend();
        known.clear();
        due.clear();
        sequence = 0;
    }
}
