package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerRaidWatch}: a village is raided while an ongoing raid's center lies
 * in its defended area, not for a raid elsewhere, and no longer once the raid is over; an
 * incomplete capture keeps the last answer.
 */
final class VillagerRaidWatchTest {
    @Test
    void aVillageIsRaidedWhileAnOngoingRaidsCenterLiesInItsDefendedArea() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, baker);
        final List<Location> raids = new ArrayList<>();
        final VillagerRaidWatch watch = new VillagerRaidWatch(ignored -> List.copyOf(raids), Logger.getLogger("test"));

        assertTrue(watch.tick(capture).isEmpty());
        raids.add(world.location(500.0D, 64.0D, 0.0D));
        assertTrue(watch.tick(capture).isEmpty());
        raids.add(world.location(10.0D, 64.0D, 5.0D));
        assertEquals(Set.of("village-a"), watch.tick(capture));
        assertEquals(Set.of("village-a"), watch.tick(new VillagerResidentCapture(List.of(), false, 2L)));
        raids.clear();
        assertTrue(watch.tick(capture).isEmpty());
    }
}
