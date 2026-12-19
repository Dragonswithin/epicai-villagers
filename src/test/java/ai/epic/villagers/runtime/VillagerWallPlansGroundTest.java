package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.world.GroundColumnFact;
import ai.epic.core.api.world.GroundFluid;
import ai.epic.core.api.world.GroundReadSource;
import ai.epic.villagers.wall.VillagerWallPlanner;
import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerWallPlans#ground}: land reads as land, water with its surface, and
 * ice as water too deep to fill, so the wall bends round a frozen pond rather than standing on ice
 * that later melts.
 */
final class VillagerWallPlansGroundTest {
    @Test
    void readsIceAsWaterTooDeepToFill() {
        final VillagerWallPlanner.Ground ice = VillagerWallPlans.ground(fact("minecraft:ice", GroundFluid.NONE, OptionalInt.empty()));
        assertEquals(VillagerWallPlanner.Surface.WATER, ice.surface());
        assertEquals(62, ice.surfaceY());
        assertTrue(ice.surfaceY() - ice.groundY() > VillagerWallPlanner.MAXIMUM_FILL_BLOCKS);

        assertEquals(VillagerWallPlanner.Surface.LAND,
            VillagerWallPlans.ground(fact("minecraft:grass_block", GroundFluid.NONE, OptionalInt.empty())).surface());
        assertEquals(64, VillagerWallPlans.ground(fact("minecraft:sand", GroundFluid.WATER, OptionalInt.of(64))).surfaceY());
    }

    private static GroundColumnFact fact(final String block, final GroundFluid fluid, final OptionalInt fluidTop) {
        return new GroundColumnFact(0, 0, GroundReadSource.LIVE, OptionalInt.of(62), Optional.of(block), fluid, fluidTop,
            Optional.empty());
    }
}
