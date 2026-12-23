package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for the wording of {@link VillagerPlanReport}: the exact {@code runtime:} and tools lines operators and scripts
 * read, with what is empty left out, and {@link VillagerPassStatus#lastPassEndedWell} told from the ticks alone. That the
 * report's values are its owners' is tested in {@link VillagerOwnerReadsTest}.
 */
final class VillagerPlanReportTest {
    private static VillagerPassStatus passes(
        final OptionalLong began, final OptionalLong completed, final OptionalLong idle, final Map<String, Integer> sleepers,
        final Map<String, Integer> driven, final boolean complete
    ) {
        return new VillagerPassStatus(began, completed, idle, 1L, true, "7 of 9 lines passed", 3, complete,
            new TreeMap<>(Map.of("active", 2, "sleeping", 1)), new TreeMap<>(sleepers), 1, driven, 4, 5, 6, 7);
    }

    @Test
    void theRuntimeLinesReadAsBefore() {
        final Map<String, Integer> driven = new LinkedHashMap<>();
        driven.put("repairs", 1);
        driven.put("field work", 2);

        assertEquals(List.of(
            "runtime: a pass began 3 ticks ago, last ran through 3 ticks ago, last rested or was parked never, 1 failed since the start; "
                + "activity log on; 7 of 9 lines passed (in the server log under the tag ending \".activity\").",
            "runtime: 3 residents in the capture, by phase {active=2, sleeping=1}, asleep by role and schedule {mason standard=1}, 1 on duty; "
                + "driven at the last pass: repairs 1, field work 2; working 4, guards patrolling 5, strolling 6, going home or to bed 7."
        ), VillagerPlanReport.lines(passes(OptionalLong.of(3L), OptionalLong.of(3L), OptionalLong.empty(), Map.of("mason standard", 1), driven, true)));

        final List<String> quiet = VillagerPlanReport.lines(
            passes(OptionalLong.empty(), OptionalLong.empty(), OptionalLong.of(40L), Map.of(), Map.of(), false));
        assertTrue(quiet.getFirst().startsWith("runtime: a pass began never, last ran through never, last rested or was parked 40 ticks ago, "));
        assertTrue(quiet.getLast().startsWith("runtime: 3 residents in the capture (not complete), by phase {active=2, sleeping=1}, 1 on duty; "
            + "driven at the last pass: nobody; "), quiet.getLast());
    }

    @Test
    void theToolsLineReadsAsBefore() {
        assertEquals("  tools lacked among 3 residents: none.",
            VillagerPlanReport.line(new VillagerPlanReport.ToolsLacked(3, 0, new TreeMap<>())));
        assertEquals("  tools lacked among 3 residents: 2 axe, 1 hoe (1 wishlists not read).",
            VillagerPlanReport.line(new VillagerPlanReport.ToolsLacked(3, 1, new TreeMap<>(Map.of("hoe", 1, "axe", 2)))));
    }

    @Test
    void aPassEndedWellWhenItRanThroughOrRestedInTheTickItBegan() {
        assertTrue(passes(OptionalLong.of(3L), OptionalLong.of(3L), OptionalLong.empty(), Map.of(), Map.of(), true).lastPassEndedWell());
        assertTrue(passes(OptionalLong.of(3L), OptionalLong.of(90L), OptionalLong.of(3L), Map.of(), Map.of(), true).lastPassEndedWell(), "it rested");
        assertFalse(passes(OptionalLong.of(3L), OptionalLong.of(13L), OptionalLong.empty(), Map.of(), Map.of(), true).lastPassEndedWell(),
            "the one before was the last to run through");
        assertFalse(passes(OptionalLong.empty(), OptionalLong.empty(), OptionalLong.empty(), Map.of(), Map.of(), false).lastPassEndedWell(),
            "none has begun yet");
    }
}
