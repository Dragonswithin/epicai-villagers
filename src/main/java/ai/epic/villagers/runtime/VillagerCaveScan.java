package ai.epic.villagers.runtime;

import ai.epic.villagers.mining.VillagerMineBlocks;
import ai.epic.villagers.mining.VillagerQuarryLayout;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.bukkit.World;

/**
 * Reads a cave a miner's tunnel opened into, for the ore it shows (in the question dialog: "Caves can be
 * a very fast way to find the ore they need so should not be ignored"; live on the test server Greywell's mountain tunnels met a
 * cave at cut 15 and at cut 4 and ended with no iron dug).
 *
 * <p>{@link #ores} walks the cave's open cells from the cell where the tunnel met it, through faces, no farther than
 * {@link #RADIUS} blocks on any axis and no more than {@link #MAXIMUM_OPEN} cells, and returns each ore block that faces
 * one of them, that the miner's pickaxe harvests and that lies beside no water or lava, nearest the opening first. A cell
 * whose block is not read is closed. Reads only through {@link VillagerQuarrySites.Ground}; server-thread only, as that
 * ground is. Pure of Core: what is dug, and how the miner reaches it, is {@link VillagerMountainTunnel}'s.</p>
 */
final class VillagerCaveScan {
    /** How far from the opening, on any axis, the cave is read. */
    static final int RADIUS = 10;
    /** The most open cells read. */
    static final int MAXIMUM_OPEN = 800;
    private static final int[][] FACES = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};

    private VillagerCaveScan() {
    }

    /**
     * @param ground the block reads
     * @param world the cave's world
     * @param opening the open cell where the tunnel met the cave
     * @param tier the miner's pickaxe tier ({@link VillagerMineBlocks#pickaxeTier})
     * @return the ore cells the cave shows, nearest the opening first
     */
    static List<VillagerQuarryLayout.Cell> ores(final VillagerQuarrySites.Ground ground, final World world,
        final VillagerQuarryLayout.Cell opening, final int tier) {
        final Set<Long> seen = new HashSet<>();
        final Set<Long> found = new HashSet<>();
        final Deque<int[]> open = new ArrayDeque<>();
        final List<VillagerQuarryLayout.Cell> ores = new ArrayList<>();
        open.add(new int[] {opening.x(), opening.y(), opening.z()});
        seen.add(pack(opening.x(), opening.y(), opening.z()));
        int read = 0;
        while (!open.isEmpty() && read < MAXIMUM_OPEN) {
            final int[] at = open.poll();
            read++;
            for (int[] face : FACES) {
                final int x = at[0] + face[0];
                final int y = at[1] + face[1];
                final int z = at[2] + face[2];
                if (Math.abs(x - opening.x()) > RADIUS || Math.abs(y - opening.y()) > RADIUS || Math.abs(z - opening.z()) > RADIUS) {
                    continue;
                }
                final long key = pack(x, y, z);
                if (VillagerTunnelRule.open(ground, world, x, y, z)) {
                    if (seen.add(key)) {
                        open.add(new int[] {x, y, z});
                    }
                    continue;
                }
                final String block = ground.key(world, x, y, z).orElse("");
                final VillagerQuarryLayout.Cell cell = new VillagerQuarryLayout.Cell(x, y, z, VillagerQuarryLayout.Part.BRANCH);
                if (VillagerMineBlocks.kind(block) == VillagerMineBlocks.Kind.ORE && VillagerMineBlocks.tier(block) <= tier
                    && found.add(key) && !VillagerTunnelRule.besideFluid(ground, world, cell)) {
                    ores.add(cell);
                }
            }
        }
        ores.sort(Comparator.comparingInt(cell -> (cell.x() - opening.x()) * (cell.x() - opening.x())
            + (cell.y() - opening.y()) * (cell.y() - opening.y()) + (cell.z() - opening.z()) * (cell.z() - opening.z())));
        return List.copyOf(ores);
    }

    private static long pack(final int x, final int y, final int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
    }
}
