package ai.epic.villagers.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.WorldPosition;
import ai.epic.villagers.VillagerWorldFixture;
import java.util.Optional;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerWorldPositions} conversions. */
final class VillagerWorldPositionsTest {
    @Test
    void convertsLocationsUsingCoresWorldKeyConvention() {
        final VillagerWorldFixture world = new VillagerWorldFixture();

        final WorldPosition position = VillagerWorldPositions.of(
            new Location(world.world(), 1.5D, 64.0D, -2.5D, 90.0F, 10.0F)
        );

        assertEquals(world.worldId(), position.worldId());
        assertEquals("minecraft:overworld", position.worldKey());
        assertEquals(90.0F, position.yaw());
        final Location back = VillagerWorldPositions.toLocation(
            position, id -> id.equals(world.worldId()) ? world.world() : null
        ).orElseThrow();
        assertEquals(1.5D, back.getX());
        assertEquals(-2.5D, back.getZ());
        assertEquals(Optional.empty(), VillagerWorldPositions.toLocation(position, id -> null));
    }

    @Test
    void blockCenterTargetsTheMiddleOfTheBlockAtFeetLevel() {
        final VillagerWorldFixture world = new VillagerWorldFixture();

        final WorldPosition center = VillagerWorldPositions.blockCenter(world.world(), 3, 64, -4);

        assertEquals(3.5D, center.x());
        assertEquals(64.0D, center.y());
        assertEquals(-3.5D, center.z());
        assertTrue(center.yaw() == 0.0F && center.pitch() == 0.0F);
    }
}
