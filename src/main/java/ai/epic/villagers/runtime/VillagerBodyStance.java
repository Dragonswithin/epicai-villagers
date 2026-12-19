package ai.epic.villagers.runtime;

import java.util.Optional;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;

/**
 * The grounded stance of a body for a walk that goes to it: the floor under its feet, or the nearest standing cell beside
 * it, never its live point (Minds, as director, 2026-11-15, choosing core-opus's option (a): Neil's lead to Paige at
 * 20:26:53 failed {@code goal_column_holds_no_stance} at once, its goal Paige's live point, two blocks above the only
 * stance in that column while she moved).
 *
 * <p>{@link #of} reads the body's own column from {@link #RISE_BLOCKS} above its block y down to {@link #DROP_BLOCKS}
 * below it, a body in mid-jump or mid-fall standing over its floor, for a cell whose feet and head a body passes and
 * whose support it stands on: not passable, not liquid, not a fence, wall or gate. The cell above is read because a body
 * on a block lower than a whole one (a dirt path, farmland, a bottom slab, a carpet) has its feet inside that block's own
 * cell, and stands in the cell over it; and a body in a sunk cell, such as one block of water level with the ground, has
 * its nearest dry standing cells one higher than its own. Read from its block y down, either found no floor on flat
 * ground (live 2026-11-29 on the test server: seven trade walks not asked because "the seller stands over no floor", one seller
 * three times in ninety seconds between strolls on flat ground; that window's samples show residents standing 0.9 above
 * a block's base on field cells, though not where those sellers stood, which the line did not say). With
 * none in its own column it reads the cells round the column within {@link #REACH_BLOCKS} across, nearest first, at the
 * same heights. The stance is the cell's centre at its floor. Reads loaded blocks only and never loads a chunk;
 * server-thread only.</p>
 */
final class VillagerBodyStance {
    /** How far below a body's block y its floor is looked for, as under a body in mid-jump or in a dip. */
    static final int DROP_BLOCKS = 4;
    /** How far above a body's block y its standing cell is looked for: the cell over a low block that holds its feet. */
    static final int RISE_BLOCKS = 1;
    /** How far across round the body a standing cell is looked for when its own column holds none. */
    static final int REACH_BLOCKS = 2;

    private VillagerBodyStance() {
    }

    /**
     * @param live where a body is now
     * @return its grounded stance, or empty when none is within reach or the ground is not loaded
     */
    static Optional<Location> of(final Location live) {
        final World world = live.getWorld();
        if (world == null) {
            return Optional.empty();
        }
        final int x = live.getBlockX();
        final int y = live.getBlockY();
        final int z = live.getBlockZ();
        for (int radius = 0; radius <= REACH_BLOCKS; radius++) {
            Location best = null;
            double bestDistance = Double.MAX_VALUE;
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) {
                        continue;
                    }
                    for (int down = -RISE_BLOCKS; down <= DROP_BLOCKS; down++) {
                        final Location stance = standing(world, x + dx, y - down, z + dz);
                        if (stance != null) {
                            final double distance = stance.distanceSquared(live);
                            if (distance < bestDistance) {
                                best = stance;
                                bestDistance = distance;
                            }
                            break;
                        }
                    }
                }
            }
            if (best != null) {
                return Optional.of(best);
            }
        }
        return Optional.empty();
    }

    private static Location standing(final World world, final int x, final int y, final int z) {
        if (y - 1 <= world.getMinHeight() || y + 1 >= world.getMaxHeight() || !world.isChunkLoaded(x >> 4, z >> 4)) {
            return null;
        }
        final Block feet = world.getBlockAt(x, y, z);
        final Block head = world.getBlockAt(x, y + 1, z);
        final Block support = world.getBlockAt(x, y - 1, z);
        if (!feet.isPassable() || !head.isPassable() || feet.isLiquid() || head.isLiquid()
            || support.isPassable() || support.isLiquid()) {
            return null;
        }
        if (VillagerDestinationFloors.forbidden(support.getType().getKey().toString())) {
            return null;
        }
        return new Location(world, x + 0.5D, y, z + 0.5D);
    }
}
