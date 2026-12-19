package ai.epic.villagers.population;

import java.util.HashMap;
import java.util.Map;

/**
 * Admits at most one death-replacement provisioning attempt per village per night, at the
 * night's end: from {@link #DAWN_START_TICKS} until {@link #DAWN_END_TICKS} the next morning, so a
 * replacement wakes into daylight (live 2026-10-28: the host holds replacements while it is dark,
 * and with the attempt admitted only from 13000 to 23000, all of it dark, no resident but a guard was
 * replaced for hours and the villages emptied). A night counts once whether its attempt falls
 * before or after midnight's tick 0. Pure; server-thread only.
 */
final class VillagerNightlyReplacementAdmission {
    static final int TICKS_PER_DAY = 24_000;
    /** The time of day the night's attempt may start: dawn, once the host's darkness ends. */
    static final int DAWN_START_TICKS = 23_500;
    /** The time of day the next morning by which the night's attempt must have started. */
    static final int DAWN_END_TICKS = 2_000;

    private final Map<String, Long> lastAttemptedNightByCluster = new HashMap<>();

    /**
     * Claims this night's attempt for a village if it is dawn and no attempt was claimed.
     *
     * @param clusterKey stable village cluster key
     * @param fullTime world full time
     * @return true when the caller may attempt one provisioning now
     */
    boolean tryAcquire(final String clusterKey, final long fullTime) {
        if (!this.open(clusterKey, fullTime)) {
            return false;
        }
        this.lastAttemptedNightByCluster.put(clusterKey, night(fullTime));
        return true;
    }

    /**
     * Whether a village's attempt for this night could be claimed now, without claiming it: it is dawn and no
     * attempt was claimed this night.
     *
     * @param clusterKey stable village cluster key
     * @param fullTime world full time
     * @return true when {@link #tryAcquire} would succeed
     */
    boolean open(final String clusterKey, final long fullTime) {
        if (clusterKey == null || clusterKey.isBlank()) {
            return false;
        }
        if (!dawn(fullTime)) {
            return false;
        }
        return !Long.valueOf(night(fullTime)).equals(this.lastAttemptedNightByCluster.get(clusterKey));
    }

    /** Whether the world's clock is in the replacement window, independent of village identity. */
    static boolean dawn(final long fullTime) {
        final long time = Math.floorMod(fullTime, (long) TICKS_PER_DAY);
        return time >= DAWN_START_TICKS || time < DAWN_END_TICKS;
    }

    /** Dawn of day d and the early morning of day d + 1 are the same night. */
    private static long night(final long fullTime) {
        return Math.floorDiv(fullTime - DAWN_END_TICKS, (long) TICKS_PER_DAY);
    }

    /** Forgets every claimed night. */
    void clear() {
        this.lastAttemptedNightByCluster.clear();
    }
}
