package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerLogWaits}: a wait is reported once it has lasted its time, outlives a gap shorter than
 * {@link VillagerLogWaits#GAP_TICKS}, starts anew after a longer one, and ends at once when the village is supplied.
 */
final class VillagerLogWaitsTest {
    @Test
    void anExplicitlyResolvedProductNoLongerDrivesForestryDuringTheContinuityGap() {
        var waits = new VillagerLogWaits();
        var ladder = new VillagerLogWaits.Demand("minecraft:ladder", List.of());
        waits.observe("village-a", Optional.of(ladder), false, 1L);
        long mature = 1L + VillagerLogWaits.WAIT_TICKS;
        assertEquals(Optional.of(ladder), waits.mature("village-a", mature));
        waits.resolved("village-a", new ai.epic.core.api.inventory.ItemKey("minecraft:oak_fence_gate"));
        assertEquals(Optional.of(ladder), waits.mature("village-a", mature));
        waits.resolved("village-a", new ai.epic.core.api.inventory.ItemKey("minecraft:ladder"));
        assertTrue(waits.mature("village-a", mature).isEmpty());
        assertTrue(waits.observe("village-a", Optional.of(ladder), false, mature + 1L).isEmpty());
    }

    @Test
    void anUnpolledCraftingWaitMaturesAndRestTimeDoesNotCount() {
        final var waits = new VillagerLogWaits();
        final var gate = Optional.of(new VillagerLogWaits.Demand("minecraft:oak_fence_gate", List.of()));
        waits.observe("village-a", gate, false, 100);
        waits.idled(600);
        assertTrue(waits.mature("village-a", 1_899).isEmpty());
        assertEquals(gate, waits.mature("village-a", 1_900));
        assertTrue(waits.mature("village-a", 12_701).isEmpty(), "queries cannot prolong the original wait");
    }

    @Test
    void aWaitIsReportedOnceItHasLastedAndEndsWhenSuppliedOrAfterTheGap() {
        final VillagerLogWaits waits = new VillagerLogWaits();
        final var hoe = Optional.of(new VillagerLogWaits.Demand("minecraft:wooden_hoe", List.of()));
        assertTrue(waits.observe("village-a", hoe, false, 0L).isEmpty());
        assertTrue(waits.observe("village-a", hoe, false, VillagerLogWaits.WAIT_TICKS - 1L).isEmpty());
        assertEquals(hoe, waits.observe("village-a", hoe, false, VillagerLogWaits.WAIT_TICKS));

        final long dropped = VillagerLogWaits.WAIT_TICKS + 100L;
        assertEquals(hoe, waits.observe("village-a", Optional.empty(), false, dropped), "a dropped order still counts within the gap");
        assertTrue(waits.observe("village-a", Optional.empty(), false, VillagerLogWaits.WAIT_TICKS + VillagerLogWaits.GAP_TICKS + 1L).isEmpty(),
            "after the gap the wait is over");

        waits.observe("village-b", hoe, false, 0L);
        assertTrue(waits.observe("village-b", Optional.empty(), true, VillagerLogWaits.WAIT_TICKS).isEmpty(), "supplied ends it at once");
        assertTrue(waits.observe("village-b", hoe, false, VillagerLogWaits.WAIT_TICKS + 1L).isEmpty(), "and a new wait starts from nothing");
    }
}
