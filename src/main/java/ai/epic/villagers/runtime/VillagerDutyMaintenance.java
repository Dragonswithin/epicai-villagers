package ai.epic.villagers.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * Gives ordinary planning and routine door discovery their own Paper ticks between consecutive
 * {@link VillagerRuntimeHost} duty passes. First, interrupted and incomplete passes retain their
 * normal synchronous path. A callback must match the original pass, captured membership, loaded
 * world and lifecycle before it runs. {@link VillagerLeftoverBarricades} keeps due dates until an
 * actual observation. Alert response, opening a known door and construction actions remain on duty.
 * This server-thread owner keeps no inventory, player authority, actor hold or transfer receipt.
 */
final class VillagerDutyMaintenance {
    private static final int PLAN_OFFSET = 2;
    private static final int FIRST_DOOR_OFFSET = 4;
    private final VillagerSurveySchedule.Later later;
    private final LongSupplier clock;
    private final Predicate<VillagerResidentCapture> current;
    private final List<Runnable> timers = new ArrayList<>();
    private VillagerResidentCapture capture;
    private long epoch;
    private long started;
    private boolean continuous;
    private boolean planServed;
    private int nextDoor;

    VillagerDutyMaintenance(VillagerSurveySchedule.Later later, LongSupplier clock,
                            Predicate<VillagerResidentCapture> current) {
        this.later = later;
        this.clock = clock;
        this.current = current;
    }

    void begin(long tick, VillagerResidentCapture next) {
        final boolean ready = capture != null && planServed && tick - started == VillagerRuntimeHost.PERIOD_TICKS;
        suspend();
        if (next.complete()) {
            capture = next;
            started = tick;
            continuous = ready;
            nextDoor = FIRST_DOOR_OFFSET;
        }
    }

    /** A missed or cold pass invokes the ordinary owner immediately. Otherwise it uses the actual callback clock. */
    void plan(long tick, LongConsumer work) {
        if (!continuous || started != tick) {
            work.accept(tick);
            planServed = capture != null;
            return;
        }
        at(PLAN_OFFSET, () -> true, now -> {
            work.accept(now);
            planServed = true;
        });
    }

    /** Each due regular village gets its own slot. A full interval leaves excess work on the ordinary pass. */
    boolean door(long tick, BooleanSupplier allowed, LongConsumer inspect) {
        if (!continuous || started != tick || nextDoor >= VillagerRuntimeHost.PERIOD_TICKS) return false;
        at(nextDoor++, allowed, inspect);
        return true;
    }

    private void at(int offset, BooleanSupplier allowed, LongConsumer run) {
        final long admitted = epoch;
        final long target = started + offset;
        timers.add(later.schedule(offset, () -> {
            if (admitted == epoch && clock.getAsLong() == target && current.test(capture) && allowed.getAsBoolean()) {
                run.accept(target);
            }
        }));
    }

    /** Revokes already delivered callbacks as well as cancelling pending Bukkit tasks. */
    void suspend() {
        epoch++;
        for (Runnable timer : timers) timer.run();
        timers.clear();
        capture = null;
        continuous = false;
        planServed = false;
    }
}
