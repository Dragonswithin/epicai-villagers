package ai.epic.villagers.runtime;

import com.destroystokyo.paper.event.server.ServerTickEndEvent;
import java.util.Comparator;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

/**
 * Runs the {@link VillagerRuntimeHost} duty pass and its interstitial callbacks at the end of a
 * server tick, after that tick's entity movement has been tracked and its packets flushed.
 *
 * <p>Paper runs scheduler tasks before the world tick, so work placed there delays every
 * resident's movement update for that tick by its own duration. Work run from
 * {@link ServerTickEndEvent} can only delay the following tick, and only when the whole tick
 * overruns its slot. Villagers decides intent and reads Core; it does not need to precede the
 * world tick.</p>
 *
 * <p>Entries run on the server thread in due-tick order, then creation order, which is the order
 * Bukkit's scheduler gave the same callbacks. A repeating entry keeps its creation order, so the
 * duty pass still precedes any callback due on the same tick. An entry scheduled while a pass is
 * running is due on a later tick at the earliest. One entry's failure is reported and does not
 * stop the others. The schedule owns no world, actor or inventory state. {@link #clear} cancels
 * everything outstanding, including a repeating entry that is currently running.</p>
 */
final class VillagerTickEndSchedule implements VillagerSurveySchedule.Later {
    private static final class Entry {
        private final long order;
        private final long period;
        private final Runnable action;
        private long due;
        private boolean cancelled;

        private Entry(final long due, final long order, final long period, final Runnable action) {
            this.due = due;
            this.order = order;
            this.period = period;
            this.action = action;
        }
    }

    /** Delivers Paper's end-of-tick signal to one schedule. Registered and removed by the host. */
    static final class TickEnd implements Listener {
        private final VillagerTickEndSchedule schedule;

        TickEnd(final VillagerTickEndSchedule schedule) {
            this.schedule = Objects.requireNonNull(schedule);
        }

        /** Runs after Core's own end-of-tick work at the default priority. */
        @EventHandler(priority = EventPriority.HIGH)
        public void onTickEnd(final ServerTickEndEvent event) {
            this.schedule.runDue();
        }
    }

    private final LongSupplier clock;
    private final Consumer<RuntimeException> failures;
    private final PriorityQueue<Entry> pending = new PriorityQueue<>(
        Comparator.comparingLong((Entry entry) -> entry.due).thenComparingLong(entry -> entry.order));
    private long sequence;
    /** The entry whose action is executing, which is outside {@link #pending} until it returns. */
    private Entry running;

    /**
     * @param clock current server tick, the same clock the scheduled owners read
     * @param failures receives an entry's uncaught failure; the entry is not retried
     */
    VillagerTickEndSchedule(final LongSupplier clock, final Consumer<RuntimeException> failures) {
        this.clock = Objects.requireNonNull(clock);
        this.failures = Objects.requireNonNull(failures);
    }

    /**
     * Runs {@code action} once at the end of the tick {@code delay} ticks from now. A delay below
     * one means the next tick, as it does for a Bukkit task scheduled from inside a tick.
     *
     * @return cancellation, harmless after the action has run
     */
    @Override
    public Runnable schedule(final long delay, final Runnable action) {
        return this.add(delay, 0L, action);
    }

    /**
     * Runs {@code action} at the end of the tick {@code delay} ticks from now and then every
     * {@code period} ticks, measured from the tick it actually ran on.
     *
     * @return cancellation, which also stops a run in progress from repeating
     */
    Runnable every(final long delay, final long period, final Runnable action) {
        if (period < 1L) throw new IllegalArgumentException("period must be at least one tick");
        return this.add(delay, period, action);
    }

    private Runnable add(final long delay, final long period, final Runnable action) {
        final Entry entry = new Entry(this.clock.getAsLong() + Math.max(1L, delay), this.sequence++,
            period, Objects.requireNonNull(action));
        this.pending.add(entry);
        return () -> {
            entry.cancelled = true;
            this.pending.remove(entry);
        };
    }

    /** Runs every entry due on or before the current tick. Called once per tick end. */
    void runDue() {
        final long now = this.clock.getAsLong();
        while (!this.pending.isEmpty() && this.pending.peek().due <= now) {
            final Entry entry = this.pending.poll();
            if (entry.cancelled) continue;
            final Entry outer = this.running;
            this.running = entry;
            try {
                entry.action.run();
            } catch (RuntimeException failure) {
                this.failures.accept(failure);
            } finally {
                this.running = outer;
            }
            if (entry.period > 0L && !entry.cancelled) {
                entry.due = now + entry.period;
                this.pending.add(entry);
            }
        }
    }

    /** Cancels every outstanding entry. */
    void clear() {
        for (final Entry entry : this.pending) entry.cancelled = true;
        if (this.running != null) this.running.cancelled = true;
        this.pending.clear();
    }

    int outstanding() {
        return this.pending.size();
    }
}
