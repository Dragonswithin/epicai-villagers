package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Exercises the four production duty clocks on the same ten-tick Paper host timeline. */
final class VillagerWorkRoundsTest {
    @Test
    void fourCoincidentChecksBecomeOnePerPassWithTheSameRecurringService() {
        var clocks = new EnumMap<VillagerWorkRounds.Duty, VillagerWorkRounds>(VillagerWorkRounds.Duty.class);
        var independent = new EnumMap<VillagerWorkRounds.Duty, VillagerWorkRounds>(VillagerWorkRounds.Duty.class);
        var actual = new EnumMap<VillagerWorkRounds.Duty, List<Long>>(VillagerWorkRounds.Duty.class);
        var steps = new ArrayList<Integer>();
        var original = new ArrayList<Integer>();
        for (var duty : VillagerWorkRounds.Duty.values()) {
            clocks.put(duty, new VillagerWorkRounds(duty));
            independent.put(duty, new VillagerWorkRounds(duty));
            actual.put(duty, new ArrayList<>());
        }
        for (long tick = 139; tick <= 289; tick += 10) {
            int passed = 0;
            int passedIndependently = 0;
            for (var duty : VillagerWorkRounds.Duty.values()) {
                if (independent.get(duty).due(tick)) {
                    passedIndependently++;
                }
                var clock = clocks.get(duty);
                clock.anchor(tick);
                if (clock.due(tick)) {
                    actual.get(duty).add(tick);
                    passed++;
                }
                assertFalse(clock.due(tick), "no second admission on the same pass");
            }
            steps.add(passed);
            original.add(passedIndependently);
        }
        assertEquals(List.of(139L, 179L, 219L, 259L), actual.get(VillagerWorkRounds.Duty.CRAFTING));
        assertEquals(List.of(139L, 189L, 229L, 269L), actual.get(VillagerWorkRounds.Duty.STOREHOUSE));
        assertEquals(List.of(139L, 199L, 239L, 279L), actual.get(VillagerWorkRounds.Duty.GIFTS));
        assertEquals(List.of(139L, 209L, 249L, 289L), actual.get(VillagerWorkRounds.Duty.SMELTING));
        assertEquals(List.of(4, 0, 0, 0), original.subList(4, 8));
        assertEquals(List.of(1, 1, 1, 1), steps.subList(4, 8));
        assertEquals(List.of(1, 1, 1, 1), steps.subList(8, 12));
        assertEquals(List.of(1, 1, 1, 1), steps.subList(12, 16));
    }

    @Test
    void lateReadinessAndOverdueWakeServeOnceAndResetDropsTheOldDeadline() {
        var clock = new VillagerWorkRounds(VillagerWorkRounds.Duty.SMELTING);
        clock.anchor(139);
        // The cooking journal became readable one host pass after the others.
        assertTrue(clock.due(149));
        assertFalse(clock.due(189));
        assertTrue(clock.due(209));
        // No duties ran during the park. The owner sees the overdue recovery on the first awake pass.
        clock.anchor(379);
        assertTrue(clock.due(379));
        assertFalse(clock.due(379));
        assertFalse(clock.due(419));
        assertTrue(clock.due(449));
        assertTrue(clock.due(489));
        clock.reset();
        clock.anchor(501);
        assertTrue(clock.due(501));
        assertFalse(clock.due(561));
        assertTrue(clock.due(571));
    }
}
