package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link VillagerWakeStagger}: after a wake each resident waits its turn, {@link VillagerWakeStagger#GAP_TICKS}
 * apart, those at food work first, then everyone else; a rest that begins forgets every turn.
 */
final class VillagerWakeStaggerTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();

    @Test
    void residentsTakeTheirFirstWalksInTurnFoodWorkFirst() {
        final List<VillagerResidentView> residents = java.util.stream.IntStream.range(0, 6)
            .mapToObj(bed -> VillagerResidentViews.view(this.world, bed, bed == 4 ? "farmer" : "mason",
                VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false))
            .toList();
        final ActorId farmer = residents.get(4).actorId();
        final VillagerWakeStagger stagger = new VillagerWakeStagger(Logger.getLogger("test"));

        stagger.wake(100L, residents, view -> "farmer".equals(view.professionId()));
        final Set<ActorId> first = stagger.waiting(100L);
        assertEquals(5, first.size(), "one walks at once");
        assertTrue(!first.contains(farmer), "and it is the one at food work");
        assertEquals(4, stagger.waiting(100L + VillagerWakeStagger.GAP_TICKS).size());
        assertEquals(1, stagger.waiting(100L + 4L * VillagerWakeStagger.GAP_TICKS).size());
        assertTrue(stagger.waiting(100L + 5L * VillagerWakeStagger.GAP_TICKS).isEmpty(), "six under way in twenty ticks");
    }

    @Test
    void aRestForgetsEveryTurn() {
        final List<VillagerResidentView> residents = List.of(
            VillagerResidentViews.view(this.world, 1, "mason", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false),
            VillagerResidentViews.view(this.world, 2, "mason", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false));
        final VillagerWakeStagger stagger = new VillagerWakeStagger(Logger.getLogger("test"));
        stagger.wake(0L, residents, view -> false);
        assertEquals(1, stagger.waiting(0L).size());
        stagger.stop();
        assertTrue(stagger.waiting(0L).isEmpty());
    }
}
