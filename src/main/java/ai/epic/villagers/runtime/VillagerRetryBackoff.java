package ai.epic.villagers.runtime;

import java.util.HashMap;
import java.util.Map;

/**
 * Doubling wait after consecutive failures of one key's Core steps, so a resident whose step keeps
 * failing the same way stops asking Core to plan it again every half minute.
 *
 * <p>Live 2026-11-06 on the test server with no player online: one crafter's walk to an unreachable table
 * ({@code approach_failed_frontier_unresolved ... incomplete_world_data}) was tried 93 times a day,
 * each try holding a Core planner worker for up to 70 seconds. {@link #failed} returns the wait after
 * the key's latest consecutive failure: {@code baseTicks} the first time, twice as long each further
 * time, at most {@code limitTicks}. {@link #succeeded} forgets the count, so one transient failure
 * costs only the base wait. Counts live in memory and start afresh after a restart or {@link #clear}.
 * Bukkit-free; server-thread only, like its owners {@link VillagerCrafting} and {@link VillagerSmelting}.</p>
 *
 * @param <K> what fails, such as the resident's actor id
 */
final class VillagerRetryBackoff<K> {
    private final long baseTicks;
    private final long limitTicks;
    private final Map<K, Integer> failures = new HashMap<>();

    /**
     * @param baseTicks wait after the first failure, positive
     * @param limitTicks longest wait however often the key failed, at least {@code baseTicks}
     */
    VillagerRetryBackoff(final long baseTicks, final long limitTicks) {
        if (baseTicks <= 0L || limitTicks < baseTicks) {
            throw new IllegalArgumentException("Backoff needs 0 < base <= limit: " + baseTicks + ", " + limitTicks);
        }
        this.baseTicks = baseTicks;
        this.limitTicks = limitTicks;
    }

    /**
     * Records one more consecutive failure of the key.
     *
     * @param key what failed
     * @return ticks to wait before the key's next try
     */
    long failed(final K key) {
        final int count = this.failures.merge(key, 1, Integer::sum);
        final int doublings = Math.min(count - 1, Long.numberOfLeadingZeros(this.baseTicks) - 1);
        return Math.min(this.limitTicks, this.baseTicks << doublings);
    }

    /** Forgets the key's failures after a step of it completed. */
    void succeeded(final K key) {
        this.failures.remove(key);
    }

    /** @return the key's consecutive failures since its last success */
    int failures(final K key) {
        return this.failures.getOrDefault(key, 0);
    }

    /** Forgets every key's failures. */
    void clear() {
        this.failures.clear();
    }
}
