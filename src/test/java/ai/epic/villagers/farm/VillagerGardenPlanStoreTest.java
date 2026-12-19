package ai.epic.villagers.farm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import ai.epic.villagers.farm.VillagerGardenGround.Cell;
import ai.epic.villagers.farm.VillagerGardenGround.Placed;
import ai.epic.villagers.farm.VillagerGardenGround.Plan;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerGardenPlanStore}'s text form: a plan reads back as it was written, negative
 * coordinates, an empty list and a water cell that serves nothing included; text that is no plan is refused.
 */
final class VillagerGardenPlanStoreTest {
    @Test
    void aPlanReadsBackAsItWasWritten() {
        final Plan plan = new Plan(122,
            List.of(new Cell(186, 127, 157), new Cell(-12, 130, -7)),
            List.of(new Placed(new Cell(232, 137, 149), List.of(new Cell(231, 137, 149), new Cell(233, 136, 150))),
                new Placed(new Cell(-3, 128, 4), List.of())),
            5, 9);
        assertEquals(plan, VillagerGardenPlanStore.decode(VillagerGardenPlanStore.encode(plan)));

        final Plan empty = new Plan(0, List.of(), List.of(), 0, 0);
        assertEquals(empty, VillagerGardenPlanStore.decode(VillagerGardenPlanStore.encode(empty)));
    }

    @Test
    void textThatIsNoPlanIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> VillagerGardenPlanStore.decode("not a plan"));
        assertThrows(IllegalArgumentException.class, () -> VillagerGardenPlanStore.decode("1;2;3|4,5"));
    }
}
