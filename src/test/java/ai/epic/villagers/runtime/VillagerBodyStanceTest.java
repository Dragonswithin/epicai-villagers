package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.VillagerWorldFixture;
import org.bukkit.Location;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerBodyStance}: a body in mid-jump or over a dip stands on the floor under it, a body over
 * a fence or no floor in its own column stands in the nearest cell beside it, a body over nothing within reach has
 * no stance, a body on a block lower than a whole one stands in the cell over that block, and a body in one block of
 * water level with the ground stands on the ground beside it.
 */
final class VillagerBodyStanceTest {
    private final VillagerWorldFixture world = new VillagerWorldFixture();

    private void ground(final int y) {
        for (int x = -4; x <= 4; x++) {
            for (int z = -4; z <= 4; z++) {
                this.world.set(x, y, z, Material.GRASS_BLOCK);
            }
        }
    }

    @Test
    void aBodyInMidJumpOverADipStandsOnTheFloorUnderIt() {
        // Live 2026-11-15, 20:26:53: Paige's live point was two blocks above the only stance in her column, grass in a dip.
        this.ground(67);
        this.world.set(0, 67, 0, Material.AIR);
        this.world.set(0, 66, 0, Material.GRASS_BLOCK);
        final Location stance = VillagerBodyStance.of(new Location(this.world.world(), 0.27D, 69.01D, 0.49D)).orElseThrow();
        assertEquals(67, stance.getBlockY(), "on the grass at the dip's floor");
        assertEquals(0, stance.getBlockX());
        assertEquals(0, stance.getBlockZ());
    }

    @Test
    void aBodyOverAFenceStandsBesideIt() {
        this.ground(63);
        this.world.set(0, 64, 0, Material.OAK_FENCE);
        final Location stance = VillagerBodyStance.of(new Location(this.world.world(), 0.5D, 65.5D, 0.5D)).orElseThrow();
        assertEquals(1, Math.max(Math.abs(stance.getBlockX()), Math.abs(stance.getBlockZ())), "the nearest cell beside");
        assertEquals(64, stance.getBlockY());
    }

    @Test
    void aBodyOnALowBlockLevelWithFlatGroundStandsInTheCellOverThatBlock() {
        // Live 2026-11-29 on the test server: "the seller stands over no floor" seven times, one seller three times in ninety seconds
        // between strolls on flat ground. A body on such a block has its feet inside the block's own cell, and the cell
        // above, where it stands by the block grid, was never read; the ground round it is as high, so no cell beside
        // served either.
        final Object[][] floors = {
            {Material.DIRT_PATH, 0.9375D}, {Material.FARMLAND, 0.9375D}, {Material.OAK_SLAB, 0.5D}};
        for (Object[] floor : floors) {
            final VillagerWorldFixture flat = new VillagerWorldFixture();
            for (int x = -4; x <= 4; x++) {
                for (int z = -4; z <= 4; z++) {
                    flat.set(x, 63, z, x == 0 && z == 0 ? (Material) floor[0] : Material.GRASS_BLOCK);
                }
            }
            final Location stance = VillagerBodyStance.of(flat.location(0.5D, 63.0D + (double) floor[1], 0.5D)).orElseThrow();
            assertEquals(0, stance.getBlockX(), floor[0].toString());
            assertEquals(0, stance.getBlockZ(), floor[0].toString());
            assertEquals(64, stance.getBlockY(), floor[0] + ": the cell over the block it stands on");
        }
        // A floor carpeted throughout: every cell at the body's own height holds a carpet.
        final VillagerWorldFixture room = new VillagerWorldFixture();
        room.floor(63, -4, 4);
        for (int x = -4; x <= 4; x++) {
            for (int z = -4; z <= 4; z++) {
                room.set(x, 64, z, Material.RED_CARPET);
            }
        }
        final Location onCarpet = VillagerBodyStance.of(room.location(0.5D, 64.0625D, 0.5D)).orElseThrow();
        assertEquals(0, onCarpet.getBlockX());
        assertEquals(65, onCarpet.getBlockY(), "the cell over the carpet");
    }

    @Test
    void aBodyInOneBlockOfWaterLevelWithTheGroundStandsOnTheGroundBesideIt() {
        // No walk of a village route ends in water; the dry standing cells beside the pool are one above the body's own.
        this.ground(63);
        this.world.set(0, 63, 0, Material.WATER);
        this.world.set(0, 62, 0, Material.GRASS_BLOCK);
        final Location stance = VillagerBodyStance.of(new Location(this.world.world(), 0.3D, 63.4D, 0.5D)).orElseThrow();
        assertEquals(-1, stance.getBlockX(), "the bank nearest the body");
        assertEquals(0, stance.getBlockZ());
        assertEquals(64, stance.getBlockY());
    }

    @Test
    void aBodyOverNothingWithinReachHasNoStance() {
        assertTrue(VillagerBodyStance.of(new Location(this.world.world(), 0.5D, 100.0D, 0.5D)).isEmpty());
    }

    @Test
    void socialAndRequestDestinationsChooseGroundBesidePotsAndHollowFixtures() {
        for (Material fixture : new Material[]{Material.FLOWER_POT, Material.POTTED_DEAD_BUSH,
            Material.DECORATED_POT, Material.CAULDRON, Material.BREWING_STAND, Material.LANTERN}) {
            var world = new VillagerWorldFixture();world.floor(63);world.set(0, 64, 0, fixture);
            var stance = VillagerBodyStance.of(world.location(0.5D, 65.0D, 0.5D)).orElseThrow();
            assertEquals(1, Math.max(Math.abs(stance.getBlockX()), Math.abs(stance.getBlockZ())), fixture.toString());
            assertEquals(64, stance.getBlockY());
        }
    }

    @Test
    void normalSlabAndStairFloorsRemainEligible() {
        for (Material floor : new Material[]{Material.OAK_SLAB, Material.STONE_STAIRS, Material.GRASS_BLOCK}) {
            var world = new VillagerWorldFixture();world.set(0, 64, 0, floor);
            var stance = VillagerBodyStance.of(world.location(0.5D, 65.0D, 0.5D)).orElseThrow();
            assertEquals(0, stance.getBlockX());assertEquals(0, stance.getBlockZ());
        }
    }
}
