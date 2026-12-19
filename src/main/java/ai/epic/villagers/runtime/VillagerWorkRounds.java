package ai.epic.villagers.runtime;

import jdk.jfr.Category;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * Schedules one owner's ordinary forty-tick decision within the ten-tick passes of
 * {@link VillagerRuntimeHost}. The host anchors all four clocks on the same first
 * complete, active pass. Each owner checks its own deadline after its readiness,
 * receipt and interruption checks. The clock holds no resident, job or inventory.
 *
 * <p>A first or overdue decision runs immediately. Its next decision is at least
 * forty ticks later, on its assigned pass. A missed appointment is serviced once,
 * without replaying missed work. A standalone owner keeps the original forty-tick
 * interval from its actual decision. All calls and the owning duty's reset run
 * on the server thread.</p>
 */
final class VillagerWorkRounds {
    static final long PERIOD_TICKS = 40L;

    /** Offsets from the first active host pass, in server ticks. */
    enum Duty {
        CRAFTING(0), STOREHOUSE(10), GIFTS(20), SMELTING(30);

        final int offset;

        Duty(int offset) {
            this.offset = offset;
        }
    }

    private final Duty duty;
    private long origin = Long.MIN_VALUE;
    private long next = Long.MIN_VALUE;

    VillagerWorkRounds(Duty duty) {
        this.duty = duty;
    }

    void anchor(long hostTick) {
        if (origin == Long.MIN_VALUE) {
            origin = hostTick;
        }
    }

    boolean due(long tick) {
        if (tick < next) {
            return false;
        }
        long previous = next;
        next = tick + PERIOD_TICKS;
        if (origin != Long.MIN_VALUE) {
            next += Math.floorMod(duty.offset - (tick - origin), PERIOD_TICKS);
            WorkRoundEvent.record(duty, tick, origin, previous, next);
        }
        return true;
    }

    void reset() {
        origin = Long.MIN_VALUE;
        next = Long.MIN_VALUE;
    }

    /** A clock admission into an owner's ordinary decision. Physical submissions have their own receipts. */
    @Name("ai.epic.villagers.WorkRound")
    @Category({"EpicAI", "Villagers"})
    @Enabled(false)
    @StackTrace(false)
    static final class WorkRoundEvent extends Event {
        private static final EventType TYPE = EventType.getEventType(WorkRoundEvent.class);

        String duty;
        long serverTick;
        long originTick;
        long previousDueTick;
        long nextDueTick;

        static void record(Duty duty, long tick, long origin, long previous, long next) {
            if (TYPE.isEnabled()) {
                var event = new WorkRoundEvent();
                event.duty = duty.name();
                event.serverTick = tick;
                event.originTick = origin;
                event.previousDueTick = previous == Long.MIN_VALUE ? -1L : previous;
                event.nextDueTick = next;
                event.commit();
            }
        }
    }
}
