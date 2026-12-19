package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** Tests {@link VillagerRetryBackoff}'s doubling, cap, reset on success, and argument checks. */
final class VillagerRetryBackoffTest {
    @Test
    void doublesEachConsecutiveFailureUpToTheLimit() {
        final VillagerRetryBackoff<String> backoff = new VillagerRetryBackoff<>(600L, 3_000L);
        assertEquals(600L, backoff.failed("a"));
        assertEquals(1_200L, backoff.failed("a"));
        assertEquals(2_400L, backoff.failed("a"));
        assertEquals(3_000L, backoff.failed("a"));
        assertEquals(3_000L, backoff.failed("a"));
        assertEquals(5, backoff.failures("a"));
    }

    @Test
    void aSuccessStartsTheKeyOverAndLeavesOthersAlone() {
        final VillagerRetryBackoff<String> backoff = new VillagerRetryBackoff<>(600L, 72_000L);
        backoff.failed("a");
        backoff.failed("a");
        backoff.failed("b");
        backoff.succeeded("a");
        assertEquals(0, backoff.failures("a"));
        assertEquals(600L, backoff.failed("a"));
        assertEquals(1_200L, backoff.failed("b"));
    }

    @Test
    void manyFailuresNeverOverflowPastTheLimit() {
        final VillagerRetryBackoff<String> backoff = new VillagerRetryBackoff<>(600L, Long.MAX_VALUE);
        long wait = 0L;
        for (int i = 0; i < 200; i++) {
            wait = backoff.failed("a");
        }
        assertEquals(true, wait > 0L);
    }

    @Test
    void refusesAnEmptyOrInvertedRange() {
        assertThrows(IllegalArgumentException.class, () -> new VillagerRetryBackoff<String>(0L, 10L));
        assertThrows(IllegalArgumentException.class, () -> new VillagerRetryBackoff<String>(10L, 5L));
    }
}
