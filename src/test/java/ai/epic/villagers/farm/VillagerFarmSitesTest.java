package ai.epic.villagers.farm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerFarmSites}: candidates lie wholly outside the wall's margin, the
 * flattest dry natural site wins at its median level, and wet, unnatural, too steep or taken sites
 * are refused; and a plot at water is found with its mouth on the water, at the water's level, on
 * ground at most one block above or below it, the least levelling first.
 */
final class VillagerFarmSitesTest {
    private static final VillagerFarmLayout.Size SMALL = VillagerFarmLayout.Size.SMALL;

    @Test
    void candidatesLieOutsideTheWall() {
        final List<int[]> corners = VillagerFarmSites.candidates(0, 0, 30.0D, SMALL);
        assertTrue(corners.size() >= 8);
        for (int[] corner : corners) {
            for (int dx = 0; dx < SMALL.width(); dx++) {
                for (int dz = 0; dz < SMALL.depth(); dz++) {
                    assertTrue(Math.hypot(corner[0] + dx, corner[1] + dz) > 30.0D + VillagerFarmSites.MARGIN - 1);
                }
            }
        }
    }

    @Test
    void choosesTheFlattestDrySiteAtItsMedianLevel() {
        final Map<Long, VillagerFarmSites.Ground> ground = new HashMap<>();
        fill(ground, 0, 0, 64, "minecraft:grass_block", true);
        ground.put(VillagerFarmSites.cell(3, 3), new VillagerFarmSites.Ground(66, "minecraft:grass_block", true, false));
        fill(ground, 100, 0, 70, "minecraft:grass_block", true);
        for (int dz = 0; dz < SMALL.depth(); dz++) {
            ground.put(VillagerFarmSites.cell(100, dz), new VillagerFarmSites.Ground(72, "minecraft:dirt", true, true));
        }

        final Optional<VillagerFarmSites.Site> site = VillagerFarmSites.choose(
            List.of(new int[] {100, 0}, new int[] {0, 0}), SMALL, ground, List.of());

        assertEquals(Optional.of(new VillagerFarmSites.Site(0, 0, 64, SMALL)), site);
    }

    @Test
    void aPlotNearTheVillagesHeightBeatsAFlatterOneFarBelow() {
        // Live 2026-11-13, Greenhollow: the village at y 129, its plots laid on the flat valley floor at y 67.
        final Map<Long, VillagerFarmSites.Ground> ground = new HashMap<>();
        fill(ground, 0, 0, 67, "minecraft:grass_block", true);
        fill(ground, 100, 0, 126, "minecraft:grass_block", true);
        ground.put(VillagerFarmSites.cell(103, 3), new VillagerFarmSites.Ground(128, "minecraft:grass_block", true, false));
        final List<int[]> corners = List.of(new int[] {0, 0}, new int[] {100, 0});

        assertEquals(Optional.of(new VillagerFarmSites.Site(0, 0, 67, SMALL)), VillagerFarmSites.choose(corners, SMALL, ground, List.of()),
            "without a height the flattest wins");
        assertEquals(Optional.of(new VillagerFarmSites.Site(100, 0, 126, SMALL)), VillagerFarmSites.choose(corners, SMALL, ground, List.of(), 129));
        assertEquals(Optional.of(new VillagerFarmSites.RingRead(2, 67, 126, 126)), VillagerFarmSites.ring(corners, SMALL, ground, List.of(), 129));

        // With nothing near its height the nearest in height is taken, however much digging it needs.
        fill(ground, 200, 0, 90, "minecraft:grass_block", true);
        ground.put(VillagerFarmSites.cell(203, 3), new VillagerFarmSites.Ground(92, "minecraft:grass_block", true, false));
        assertEquals(Optional.of(new VillagerFarmSites.Site(200, 0, 90, SMALL)),
            VillagerFarmSites.choose(List.of(new int[] {0, 0}, new int[] {200, 0}), SMALL, ground, List.of(), 129));
    }

    @Test
    void aPlotAtWaterFarBelowTheVillageIsNoPlace() {
        final Map<Long, VillagerFarmSites.Ground> ground = new HashMap<>();
        for (int x = 41; x <= 49; x++) {
            for (int z = -4; z <= 4; z++) {
                ground.put(VillagerFarmSites.cell(x, z), new VillagerFarmSites.Ground(64, "minecraft:grass_block", true, false));
            }
        }
        ground.put(VillagerFarmSites.cell(50, 0), new VillagerFarmSites.Ground(63, "minecraft:water", false, false));
        assertEquals(1, VillagerFarmSites.readAtWater(0, 0, 30.0D, ground, List.of(), 70).places().size());
        final VillagerFarmSites.WaterRead far = VillagerFarmSites.readAtWater(0, 0, 30.0D, ground, List.of(), 129);
        assertTrue(far.places().isEmpty());
        assertEquals(1, far.climb());
    }

    @Test
    void findsAPlotAtWaterAtTheWatersLevelSunkOneBlockAtMost() {
        // Wall radius 30: a 9 by 9 plot's middle must lie 40.4 to 64.4 blocks out. Ground one above the water for x 41..49.
        final Map<Long, VillagerFarmSites.Ground> ground = new HashMap<>();
        for (int x = 41; x <= 49; x++) {
            for (int z = -4; z <= 4; z++) {
                ground.put(VillagerFarmSites.cell(x, z), new VillagerFarmSites.Ground(64, "minecraft:grass_block", true, false));
            }
        }
        // A pond east of it, its surface one below that ground, right beside the middle of the east edge.
        ground.put(VillagerFarmSites.cell(50, 0), new VillagerFarmSites.Ground(63, "minecraft:water", false, false));

        final List<VillagerFarmSites.Judged> found = VillagerFarmSites.atWater(0, 0, 30.0D, ground, List.of());
        assertEquals(1, found.size());
        assertEquals(new VillagerFarmSites.Site(41, -4, 63, VillagerFarmLayout.Size.INLET_EAST), found.getFirst().site());
        assertEquals("east", found.getFirst().waterSide());
        assertEquals(81, found.getFirst().cost(), "the whole square is sunk one block");

        ground.put(VillagerFarmSites.cell(45, 0), new VillagerFarmSites.Ground(65, "minecraft:grass_block", true, false));
        assertTrue(VillagerFarmSites.atWater(0, 0, 30.0D, ground, List.of()).isEmpty(), "two blocks above the water is a pit");
        ground.put(VillagerFarmSites.cell(45, 0), new VillagerFarmSites.Ground(64, "minecraft:grass_block", true, false));
        assertTrue(VillagerFarmSites.atWater(0, 0, 30.0D, ground, List.of(new VillagerFarmSites.Site(45, 0, 64, SMALL))).isEmpty(),
            "a plot taken is not built over");
        assertTrue(VillagerFarmSites.atWater(0, 0, 60.0D, ground, List.of()).isEmpty(), "inside the wall's margin is no place");
    }

    @Test
    void aPlotAtWaterMayLieAsNearTheWallAsItsMarginAndTheReadSaysWhatRuledTheRestOut() {
        // Wall radius 30, margin 4: a plot whose nearest block lies 35 out fits, though its middle lies nearer than a
        // ring corner's would (live 2026-11-12: the cleanest place of a village was ruled out by half a block).
        final Map<Long, VillagerFarmSites.Ground> ground = new HashMap<>();
        for (int x = 35; x <= 43; x++) {
            for (int z = -4; z <= 4; z++) {
                ground.put(VillagerFarmSites.cell(x, z), new VillagerFarmSites.Ground(64, "minecraft:grass_block", true, false));
            }
        }
        ground.put(VillagerFarmSites.cell(44, 0), new VillagerFarmSites.Ground(64, "minecraft:water", false, false));
        final VillagerFarmSites.WaterRead read = VillagerFarmSites.readAtWater(0, 0, 30.0D, ground, List.of());
        assertEquals(1, read.places().size());
        assertEquals(new VillagerFarmSites.Site(35, -4, 64, VillagerFarmLayout.Size.INLET_EAST), read.places().getFirst().site());
        assertEquals(0, read.places().getFirst().cost());
        assertEquals(4, read.mouths(), "one water column, a plot to each side of it");
        assertEquals(3, read.unread() + read.offRing(), "the three others lie on ground not read or off the ring");

        ground.put(VillagerFarmSites.cell(36, -3), new VillagerFarmSites.Ground(64, "minecraft:cobblestone", true, false));
        assertEquals(1, VillagerFarmSites.readAtWater(0, 0, 30.0D, ground, List.of()).unnatural());
        ground.put(VillagerFarmSites.cell(36, -3), new VillagerFarmSites.Ground(67, "minecraft:grass_block", true, false));
        assertEquals(1, VillagerFarmSites.readAtWater(0, 0, 30.0D, ground, List.of()).steep());
    }

    @Test
    void judgesAUsablePlaceWithTheWaterBesideIt() {
        final Map<Long, VillagerFarmSites.Ground> ground = new HashMap<>();
        fill(ground, 0, 0, 64, "minecraft:grass_block", true);
        fill(ground, 100, 0, 64, "minecraft:grass_block", true);
        // A pond two blocks east of the first plot's edge, its surface one below the plot.
        ground.put(VillagerFarmSites.cell(10, 4), new VillagerFarmSites.Ground(63, "minecraft:water", false, false));
        final List<VillagerFarmSites.Judged> judged = VillagerFarmSites.judge(
            List.of(new int[] {0, 0}, new int[] {100, 0}, new int[] {200, 0}), SMALL, ground, List.of());
        assertEquals(2, judged.size(), "the unread third place is no candidate");
        assertEquals(2, judged.getFirst().waterBlocks());
        assertEquals(-1, judged.getFirst().waterRise());
        assertEquals("east", judged.getFirst().waterSide());
        assertEquals(4, judged.getFirst().waterAlong(), "off the middle of that edge");
        assertEquals(0, judged.getFirst().cost());
        assertEquals(-1, judged.getLast().waterBlocks(), "no water within reach of the second");
    }

    @Test
    void refusesWetUnnaturalSteepOrTakenSites() {
        final Map<Long, VillagerFarmSites.Ground> ground = new HashMap<>();
        fill(ground, 0, 0, 64, "minecraft:grass_block", false);
        fill(ground, 100, 0, 64, "minecraft:cobblestone", true);
        fill(ground, 200, 0, 64, "minecraft:grass_block", true);
        ground.put(VillagerFarmSites.cell(200, 0), new VillagerFarmSites.Ground(60, "minecraft:grass_block", true, false));
        fill(ground, 300, 0, 64, "minecraft:grass_block", true);

        assertEquals(Optional.empty(), VillagerFarmSites.choose(
            List.of(new int[] {0, 0}, new int[] {100, 0}, new int[] {200, 0}, new int[] {300, 0}), SMALL, ground,
            List.of(new VillagerFarmSites.Site(305, 5, 64, SMALL))));
    }

    private static void fill(final Map<Long, VillagerFarmSites.Ground> ground, final int minX, final int minZ, final int y,
                             final String block, final boolean dry) {
        for (int dx = 0; dx < SMALL.width(); dx++) {
            for (int dz = 0; dz < SMALL.depth(); dz++) {
                ground.put(VillagerFarmSites.cell(minX + dx, minZ + dz), new VillagerFarmSites.Ground(y, block, dry, false));
            }
        }
    }
}
