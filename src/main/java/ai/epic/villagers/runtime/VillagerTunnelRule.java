package ai.epic.villagers.runtime;

import ai.epic.core.api.world.BlockSide;
import ai.epic.villagers.mining.VillagerMineBlocks;
import ai.epic.villagers.mining.VillagerQuarryLayout;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.bukkit.World;

/**
 * The rules of a straight iron tunnel, one wide and two high, shared by the quarry's iron branch from its stair's bottom
 * ({@link VillagerIronBranch}; "Miners seek ore") and the tunnel a miner digs into a mountain's slope
 * ({@link VillagerMountainIron}; "Tunnel into the side"): which of the tunnel's cells
 * ({@link VillagerQuarryLayout#ironTunnel}, {@link VillagerQuarryLayout#mountainTunnel}) comes next from a cursor, and
 * when the tunnel ends for good, and on which wall a torch hangs.
 *
 * <p>{@link #look} walks the cells from the cursor: a torch cell that is not open, holds a cover or meets a miner with no
 * torch is passed, an open one is lit; a column whose floor is open, a cell beside water or lava, a block a miner may
 * not take or needs a better pickaxe for, an open cell with open ground beside it other than the tunnel's own cells and
 * the owner's way in ({@link Outside}: a cave), a cell still standing after {@link #TRIES} digs, and the last cell end
 * the tunnel; an open cell beside no cave is passed. A cell whose block is not read yet holds the cursor. The caller
 * keeps the cursor, the digs of its present cell and what an end means for it. A cell in an unloaded chunk counts as
 * closed for the floor and cave checks. Reads only through {@link VillagerQuarrySites.Ground}; server-thread only, as
 * that ground is.</p>
 */
final class VillagerTunnelRule {
    /** Digs of one tunnel cell that may leave it standing before the tunnel ends. */
    static final int TRIES = 3;
    private static final int[][] FACES = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
    private static final int[][] SIDES = {{1, 0}, {0, 1}, {-1, 0}, {0, -1}};

    /** The open cells beside a tunnel that are its way in, not a cave: a stair's bottom step, or the air before a mouth. */
    @FunctionalInterface
    interface Outside {
        boolean wayIn(int x, int y, int z);
    }

    /** What the tunnel asks next. */
    sealed interface Next permits Dig, Light, Unread, End {
    }

    /** Break this cell. */
    record Dig(VillagerQuarryLayout.Cell cell) implements Next {
    }

    /** Hang a torch in this torch cell. */
    record Light(VillagerQuarryLayout.Cell cell) implements Next {
    }

    /** This cell's block is not read yet; the cursor waits on it. */
    record Unread(VillagerQuarryLayout.Cell cell) implements Next {
    }

    /**
     * The tunnel ends for good, and why, as a clause for a log line.
     *
     * @param why the clause
     * @param cave the open cell where the tunnel met a cave (an open cell beside a cave, or an open floor), else empty
     */
    record End(String why, java.util.Optional<VillagerQuarryLayout.Cell> cave) implements Next {
        /** An end at no cave. */
        End(final String why) {
            this(why, java.util.Optional.empty());
        }
    }

    /**
     * What a look found and the cursor it reached, past the cells it passed.
     *
     * @param cursor the index of the cell {@code next} names, or the cells' size at the tunnel's end
     * @param next what to do
     */
    record Look(int cursor, Next next) {
    }

    private VillagerTunnelRule() {
    }

    /**
     * Looks along a tunnel from its cursor.
     *
     * @param ground the blocks
     * @param world the tunnel's world
     * @param cells the tunnel's cells in digging order
     * @param from the cursor
     * @param tries the digs of the cell at the cursor that left it standing
     * @param tier the best pickaxe tier the miner carries
     * @param hasTorch whether the miner carries a light
     * @param outside the open cells beside the tunnel that are its way in
     * @return what to do and the cursor; a cell passed resets the tries the caller keeps
     */
    static Look look(final VillagerQuarrySites.Ground ground, final World world, final List<VillagerQuarryLayout.Cell> cells,
        final int from, final int tries, final int tier, final boolean hasTorch, final Outside outside) {
        int cursor = from;
        int digs = tries;
        for (; cursor < cells.size(); cursor++, digs = 0) {
            final VillagerQuarryLayout.Cell cell = cells.get(cursor);
            final Optional<String> read = ground.keyNow(world, cell.x(), cell.y(), cell.z());
            if (read.isEmpty() || VillagerSavedGround.UNSAVED.equals(read.orElseThrow())) {
                return new Look(cursor, new Unread(cell));
            }
            final String block = read.orElseThrow();
            final VillagerMineBlocks.Kind kind = VillagerMineBlocks.kind(block);
            if (cell.part() == VillagerQuarryLayout.Part.TORCH) {
                if (kind != VillagerMineBlocks.Kind.OPEN || VillagerMineBlocks.cover(block) || !hasTorch) {
                    continue;
                }
                return new Look(cursor, new Light(cell));
            }
            final String at = cell.x() + "," + cell.y() + "," + cell.z();
            final int feet = cells.stream().filter(other -> other.x() == cell.x() && other.z() == cell.z())
                .mapToInt(VillagerQuarryLayout.Cell::y).min().orElse(cell.y());
            if (open(ground, world, cell.x(), feet - 1, cell.z())) {
                return new Look(cursor, new End("its floor at " + cell.x() + "," + (feet - 1) + "," + cell.z() + " is open",
                    java.util.Optional.of(new VillagerQuarryLayout.Cell(cell.x(), feet - 1, cell.z(), cell.part()))));
            }
            if (besideFluid(ground, world, cell)) {
                return new Look(cursor, new End("the cell at " + at + " lies beside water or lava"));
            }
            if (kind == VillagerMineBlocks.Kind.OPEN) {
                if (caveBeside(ground, world, cell, cells, outside)) {
                    return new Look(cursor, new End("it opens into a cave at " + at, java.util.Optional.of(cell)));
                }
                continue;
            }
            if (kind == VillagerMineBlocks.Kind.STOP) {
                return new Look(cursor, new End("the cell at " + at + " holds " + block + ", which a miner may not take"));
            }
            if (digs >= TRIES) {
                return new Look(cursor, new End("the cell at " + at + " still stands after " + TRIES + " digs"));
            }
            return VillagerMineBlocks.tier(block) > tier
                ? new Look(cursor, new End("the cell at " + at + " holds " + block + ", which needs a better pickaxe than the miner carries"))
                : new Look(cursor, new Dig(cell));
        }
        return new Look(cursor, new End("it is dug to its full length of " + VillagerQuarryLayout.TUNNEL_LENGTH + " blocks"));
    }

    /**
     * A torch for a torch cell: on a side wall of the cell across the mine's direction, or stood on the block below
     * where neither side is solid.
     *
     * @param ground the blocks
     * @param world the mine's world
     * @param direction the direction the stair or tunnel runs, 0 east, 1 south, 2 west, 3 north
     * @param cell the torch cell
     * @return where the torch goes and the side it rests against
     */
    static VillagerQuarryProgress.Torch torch(final VillagerQuarrySites.Ground ground, final World world, final int direction,
        final VillagerQuarryLayout.Cell cell) {
        final int[] side = SIDES[Math.floorMod(direction + 1, 4)];
        for (int sign : new int[] {1, -1}) {
            final int dx = side[0] * sign;
            final int dz = side[1] * sign;
            final VillagerMineBlocks.Kind wall = ground.key(world, cell.x() + dx, cell.y(), cell.z() + dz)
                .map(VillagerMineBlocks::kind).orElse(VillagerMineBlocks.Kind.OPEN);
            if (wall == VillagerMineBlocks.Kind.STONE || wall == VillagerMineBlocks.Kind.SOIL || wall == VillagerMineBlocks.Kind.ORE) {
                return new VillagerQuarryProgress.Torch(cell, cell,
                    dx > 0 ? BlockSide.EAST : dx < 0 ? BlockSide.WEST : dz > 0 ? BlockSide.SOUTH : BlockSide.NORTH);
            }
        }
        return new VillagerQuarryProgress.Torch(cell, new VillagerQuarryLayout.Cell(cell.x(), cell.y() - 1, cell.z(), cell.part()),
            BlockSide.DOWN);
    }

    /** @return whether a read block beside a cell is water or lava */
    static boolean besideFluid(final VillagerQuarrySites.Ground ground, final World world, final VillagerQuarryLayout.Cell cell) {
        for (int[] face : FACES) {
            if (ground.key(world, cell.x() + face[0], cell.y() + face[1], cell.z() + face[2])
                .map(VillagerMineBlocks::fluid).orElse(false)) {
                return true;
            }
        }
        return false;
    }

    /** Whether a loaded cell is open: an unloaded one counts as closed. */
    static boolean open(final VillagerQuarrySites.Ground ground, final World world, final int x, final int y, final int z) {
        return ground.key(world, x, y, z).map(VillagerMineBlocks::kind).orElse(VillagerMineBlocks.Kind.STOP)
            == VillagerMineBlocks.Kind.OPEN;
    }

    /** Whether an open tunnel cell has open ground beside it other than the tunnel's own cells and its way in: a cave. */
    private static boolean caveBeside(final VillagerQuarrySites.Ground ground, final World world, final VillagerQuarryLayout.Cell cell,
        final List<VillagerQuarryLayout.Cell> cells, final Outside outside) {
        final Set<String> own = cells.stream().map(other -> other.x() + "," + other.y() + "," + other.z()).collect(Collectors.toSet());
        for (int[] face : FACES) {
            final int x = cell.x() + face[0];
            final int y = cell.y() + face[1];
            final int z = cell.z() + face[2];
            if (!outside.wayIn(x, y, z) && !own.contains(x + "," + y + "," + z) && open(ground, world, x, y, z)) {
                return true;
            }
        }
        return false;
    }
}
