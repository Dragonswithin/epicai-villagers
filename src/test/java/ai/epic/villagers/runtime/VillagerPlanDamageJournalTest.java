package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.plan.VillagerPlanDamageStore;
import ai.epic.villagers.plan.VillagerVillagePlan;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerPlanDamageJournal} over a real {@link VillagerPlanDamageStore}: kept claims come back
 * only for a plan held and in that plan's own world, an ended claim is gone, and without a store every call does
 * nothing.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerPlanDamageJournalTest {
    private static final String PLANKS = "minecraft:oak_planks";
    private final UUID world = UUID.randomUUID();

    private VillagerVillagePlan plan(final String key, final UUID planWorld) {
        return new VillagerVillagePlan(key, planWorld, List.of(
            new VillagerVillagePlan.Piece(0, 64, 0, 1, 64, 0, List.of(PLANKS), new int[] {0, 0}, true, "")));
    }

    @Test
    void restoresOnlyTheKeptClaimsOfAPlanHeldInItsOwnWorld(final VillagerDatabase database) throws Exception {
        final Logger logger = Logger.getLogger("test");
        final VillagerPlanDamageJournal journal = new VillagerPlanDamageJournal(new VillagerPlanDamageStore(database), logger);
        final var first = new VillagerVillagePlans.Missing(0, 64, 0, PLANKS);
        final var second = new VillagerVillagePlans.Missing(1, 64, 0, PLANKS);
        journal.keep("village-a", this.world, List.of(first, second));
        journal.keep("village-a", this.world, List.of());
        journal.keep("village-moved", UUID.randomUUID(), List.of(first));
        journal.keep("village-unread", this.world, List.of(first));
        journal.forget("village-a", 1, 64, 0);
        journal.forget("village-a", 7, 64, 7);

        final VillagerPlanDamageJournal restarted = new VillagerPlanDamageJournal(new VillagerPlanDamageStore(database), logger);
        assertEquals(Map.of("village-a", Set.of(first)), restarted.restore(Map.of(
            "village-a", this.plan("village-a", this.world), "village-moved", this.plan("village-moved", this.world))),
            "a claim of another world than its plan's and one of a village with no plan here are not taken back");
        assertEquals(3, new VillagerPlanDamageStore(database).load().size(), "and their rows are left as they are");
    }

    @Test
    void withoutAStoreNothingIsKeptOrRestored() {
        final VillagerPlanDamageJournal journal = new VillagerPlanDamageJournal(null, Logger.getLogger("test"));
        journal.keep("village-a", this.world, List.of(new VillagerVillagePlans.Missing(0, 64, 0, PLANKS)));
        journal.forget("village-a", 0, 64, 0);
        assertTrue(journal.restore(Map.of("village-a", this.plan("village-a", this.world))).isEmpty());
    }
}
