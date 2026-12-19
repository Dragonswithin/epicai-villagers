package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.List;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerDefendedArea}: a village with homes near its center keeps the
 * minimum radius and height; a far home grows the area to keep that bed the margin inside, across
 * and up; and the area spans its radius and height in the center's world only.
 */
final class VillagerDefendedAreaTest {
    @Test
    void nearHomesKeepTheMinimumAndAFarHomeGrowsTheAreaToKeepItInside() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final Location center = world.location(8.0D, 64.0D, 0.0D);
        final VillageBedOwnerKey near = new VillageBedOwnerKey(world.worldId(), 10, 64, 0, "baker", "male");
        final VillageBedOwnerKey far = new VillageBedOwnerKey(world.worldId(), 61, 64, 0, "guard", "female");
        final VillageBedOwnerKey high = new VillageBedOwnerKey(world.worldId(), 12, 94, 0, "miner", "female");

        final VillagerDefendedArea small = VillagerDefendedArea.around(center, List.of(near));
        assertEquals(VillagerDefendedArea.MINIMUM_RADIUS_BLOCKS, small.radiusBlocks());
        assertEquals(VillagerDefendedArea.MINIMUM_HEIGHT_BLOCKS, small.heightBlocks());

        final VillagerDefendedArea grown = VillagerDefendedArea.around(center, List.of(near, far, high));
        assertEquals(Math.hypot(61.5D - 8.0D, 0.5D) + VillagerDefendedArea.HOME_MARGIN_BLOCKS, grown.radiusBlocks(), 1.0E-9D);
        assertEquals(94.5D - 64.0D + VillagerDefendedArea.HOME_MARGIN_BLOCKS, grown.heightBlocks(), 1.0E-9D);
        assertTrue(grown.contains(61.5D, 64.0D, 0.5D));
        assertFalse(small.contains(61.5D, 64.0D, 0.5D));
    }

    @Test
    void spansItsRadiusAcrossAndItsHeightUpAndDownInTheCentersWorldOnly() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final VillagerWorldFixture otherWorld = new VillagerWorldFixture();
        final VillagerDefendedArea area = VillagerDefendedArea.around(world.location(8.0D, 64.0D, 0.0D), List.of());
        final double radius = area.radiusBlocks();
        final double height = area.heightBlocks();

        assertTrue(area.contains(world.location(8.0D + radius, 64.0D, 0.0D)));
        assertTrue(area.contains(world.location(8.0D, 64.0D - height, 0.0D)));
        assertFalse(area.contains(world.location(8.0D + radius + 1.0D, 64.0D, 0.0D)));
        assertFalse(area.contains(world.location(8.0D, 64.0D + height + 1.0D, 0.0D)));
        assertFalse(area.contains(otherWorld.location(8.0D, 64.0D, 0.0D)));
    }
}
