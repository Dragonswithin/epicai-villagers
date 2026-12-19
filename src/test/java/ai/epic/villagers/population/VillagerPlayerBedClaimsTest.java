package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import java.util.ArrayList;
import java.util.List;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerPlayerBedClaims}: a bed is claimed when a player's respawn point
 * lies at either half of it and not otherwise; the respawn points are read again only after
 * {@link VillagerPlayerBedClaims#REFRESH_MILLIS}; and a village's bed scan leaves claimed beds out.
 */
final class VillagerPlayerBedClaimsTest {
    @Test
    void aPlayersRespawnPointClaimsItsBedAndTheScanLeavesItOut() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final List<Location> points = new ArrayList<>(List.of(world.location(11.0D, 64.0D, 0.0D)));
        final long[] now = {0L};
        final VillagerPlayerBedClaims claims = new VillagerPlayerBedClaims(() -> List.copyOf(points), () -> now[0]);

        assertTrue(claims.claimed(world.world(), 10, 64, 0));
        assertFalse(claims.claimed(world.world(), 20, 64, 0));
        points.clear();
        assertTrue(claims.claimed(world.world(), 10, 64, 0));
        now[0] = VillagerPlayerBedClaims.REFRESH_MILLIS;
        assertFalse(claims.claimed(world.world(), 10, 64, 0));

        points.add(world.location(20.5D, 64.0D, 0.5D));
        now[0] = 2L * VillagerPlayerBedClaims.REFRESH_MILLIS;
        final VillagerPopulationCoordinator.BedFinder scan = claims.unclaimed(
            (scanned, center) -> List.of(world.location(10.0D, 64.0D, 0.0D), world.location(20.0D, 64.0D, 0.0D))
        );
        assertEquals(List.of(world.location(10.0D, 64.0D, 0.0D)), scan.find(world.world(), world.location(0.0D, 64.0D, 0.0D)));
    }
}
