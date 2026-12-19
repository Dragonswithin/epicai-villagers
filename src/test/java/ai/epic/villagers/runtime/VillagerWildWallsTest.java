package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerWildWalls}: a hole far from every village, its plans and any fixture is wild; one
 * inside a village's radius, beside a plan's piece, near a door or chest, or beside a block that cannot be read is not.
 */
final class VillagerWildWallsTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final Map<String, String> blocks = new HashMap<>();
    private boolean planNear;
    private boolean unread;

    private final VillagerQuarrySites.Ground ground = new VillagerQuarrySites.Ground() {
        @Override
        public Optional<Integer> surface(final org.bukkit.World world, final int x, final int z) {
            return Optional.of(66);
        }

        @Override
        public Optional<String> key(final org.bukkit.World world, final int x, final int y, final int z) {
            if (VillagerWildWallsTest.this.unread && x == 302) {
                return Optional.empty();
            }
            return Optional.of(VillagerWildWallsTest.this.blocks.getOrDefault(x + "," + y + "," + z, "minecraft:sandstone"));
        }
    };

    private boolean wild(final int x) {
        final VillagerWildWalls walls = new VillagerWildWalls((id, x0, y0, z0, x1, y1, z1) -> this.planNear, this.ground);
        final VillagerResidentCapture.Village village = new VillagerResidentCapture.Village("village-a", this.world.world(),
            this.world.location(0.0D, 64.0D, 0.0D), List.of());
        return walls.wild(this.world.world(), x, 64, 0, List.of(village));
    }

    @Test
    void aHoleFarFromEveryBuildingIsWild() {
        assertTrue(this.wild(300));
    }

    @Test
    void aHoleInsideAVillagesRadiusIsNotWild() {
        assertFalse(this.wild(0), "at the centre");
        assertFalse(this.wild(VillagerWildWalls.REACH_BLOCKS + (int) VillagerDefendedArea.around(this.world.location(0.0D, 64.0D, 0.0D),
            List.of()).radiusBlocks()), "within the margin beyond the radius");
    }

    @Test
    void aHoleBesideAPlansPieceIsNotWild() {
        this.planNear = true;
        assertFalse(this.wild(300));
    }

    @Test
    void aHoleNearAFixtureIsNotWild() {
        this.blocks.put("303,65,2", "minecraft:oak_door");
        assertFalse(this.wild(300), "a door four across");
        this.blocks.clear();
        this.blocks.put("296,62,-4", "minecraft:chest");
        assertFalse(this.wild(300), "a chest below and to the side");
        this.blocks.clear();
        this.blocks.put("305,65,0", "minecraft:oak_door");
        assertTrue(this.wild(300), "a door five across is beyond the look");
    }

    @Test
    void aHoleBesideABlockNotReadIsNotWild() {
        this.unread = true;
        assertFalse(this.wild(300));
    }
}
