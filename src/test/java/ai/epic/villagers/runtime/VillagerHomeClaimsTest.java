package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerHomeClaims}: every resident claims its own bed once, a resident
 * already holding it is not claimed again, and a bed another holds is retried after the wait.
 */
final class VillagerHomeClaimsTest {
    @Test
    void everyResidentClaimsItsOwnBedOnceAndRetriesARefusal() {
        final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerResidentView baker = VillagerResidentViews.view(
            world, 4, "baker", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        final VillagerResidentView guard = VillagerResidentViews.view(
            world, 10, "guard", VillagerScheduleKind.DAY_GUARD, VillagerDailyPhase.SLEEPING, false
        );
        core.actors.register(baker.snapshot());
        core.actors.register(guard.snapshot());
        core.actors.bedsClaimedElsewhere.add(guard.actorId());
        final VillagerHomeClaims homes = new VillagerHomeClaims(core.actors, Logger.getLogger("test"));
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, baker, guard);

        assertEquals(1, homes.tick(1L, capture));
        assertEquals(4.5D, core.actors.villageHomes.get(baker.actorId()).bed().x());
        assertFalse(core.actors.villageHomes.containsKey(guard.actorId()));

        assertEquals(0, homes.tick(2L, capture));
        core.actors.bedsClaimedElsewhere.clear();
        assertEquals(0, homes.tick(VillagerHomeClaims.RETRY_TICKS, capture));
        assertEquals(1, homes.tick(1L + VillagerHomeClaims.RETRY_TICKS, capture));
        assertTrue(core.actors.villageHomes.containsKey(guard.actorId()));

        final VillagerHomeClaims fresh = new VillagerHomeClaims(core.actors, Logger.getLogger("test"));
        assertEquals(0, fresh.tick(1L, capture));
    }
}
