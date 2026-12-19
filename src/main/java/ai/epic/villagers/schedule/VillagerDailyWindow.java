package ai.epic.villagers.schedule;

import ai.epic.villagers.api.VillagerDailyPhase;

/**
 * One resident's day as Minecraft time-of-day ticks; the former Core daily schedule, now owned
 * here because Core no longer carries schedules.
 *
 * <p>All boundaries are in {@code 0..23999} and intervals may cross midnight. Returning home
 * begins at {@code returnHomeTick}, sleep begins at {@code sleepTick}, and the resident is
 * active again from {@code wakeTick}. The three boundaries must be distinct.</p>
 *
 * @param returnHomeTick time of day the resident starts walking home
 * @param sleepTick time of day the resident goes to bed
 * @param wakeTick time of day the resident rises
 */
public record VillagerDailyWindow(int returnHomeTick, int sleepTick, int wakeTick) {
    /** Minecraft ticks in one day. */
    public static final int TICKS_PER_DAY = 24_000;

    /** Validates distinct boundaries within one day. */
    public VillagerDailyWindow {
        requireTime(returnHomeTick, "return-home");
        requireTime(sleepTick, "sleep");
        requireTime(wakeTick, "wake");
        if (returnHomeTick == sleepTick || sleepTick == wakeTick || returnHomeTick == wakeTick) {
            throw new IllegalArgumentException("daily window boundaries must be distinct");
        }
    }

    /**
     * Resolves the phase for a world time.
     *
     * @param worldTime world full time or time of day; only the time of day is used
     * @return the phase
     */
    public VillagerDailyPhase phase(final long worldTime) {
        if (contains(this.returnHomeTick, this.sleepTick, worldTime)) {
            return VillagerDailyPhase.RETURNING_HOME;
        }
        if (contains(this.sleepTick, this.wakeTick, worldTime)) {
            return VillagerDailyPhase.SLEEPING;
        }
        return VillagerDailyPhase.ACTIVE;
    }

    /**
     * Reports whether the resident is neither returning home nor sleeping.
     *
     * @param worldTime world time
     * @return true during the active window
     */
    public boolean isActive(final long worldTime) {
        return this.phase(worldTime) == VillagerDailyPhase.ACTIVE;
    }

    private static boolean contains(
        final int startInclusive,
        final int endExclusive,
        final long worldTime
    ) {
        final int normalized = (int) Math.floorMod(worldTime, (long) TICKS_PER_DAY);
        if (startInclusive < endExclusive) {
            return normalized >= startInclusive && normalized < endExclusive;
        }
        return normalized >= startInclusive || normalized < endExclusive;
    }

    private static void requireTime(final int value, final String label) {
        if (value < 0 || value >= TICKS_PER_DAY) {
            throw new IllegalArgumentException(label + " time must be between 0 and 23999");
        }
    }
}
