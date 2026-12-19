package ai.epic.villagers.runtime;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/**
 * Tells a perch from ground with a way on, and finds the way down from one, for {@link VillagerPerchExit} (Minds,
 * 2026-11-13: two residents stood on roofs with no way down inside their safe drop, and every walk of theirs ended
 * with no route). It reads blocks through {@link Blocks} and changes nothing.
 *
 * <p>The spread ({@link #read}): from the cell a body stands in, every standing place it can reach by the moves a
 * walk already has, a step across to one of the eight cells about it, up one, or down at most {@link #SAFE_DROP}.
 * A standing place is a cell open at feet and head over a block that is not open; open is what a body passes
 * through, a crop or a flower included ({@link VillagerBodyCells#passable}). If the spread reaches
 * {@link #REACH_BLOCKS} from the body or {@link #MAX_PLACES} places, or meets a door, a fence gate or a ladder, it is
 * ground with a way on (a walk opens a pen's gate as it opens a door; live 2026-11-29: a farmer inside Stonefield's
 * closed sheep pen was read as on a perch and held 34 minutes), and so is one that meets a block that could not be
 * read: nothing is done on a guess. So is one that meets
 * ground under leaves at head height: those leaves are broken to go on ({@code VillagerPitExit}'s way through leaves). If it closes
 * first, every edge of it dropping more than the safe drop, the body is on a perch: a roof, a pillar's top, a
 * ledge.</p>
 *
 * <p>The way down: of the cells beside the perch's edges, the landing reached by the shallowest drop, at most
 * {@link #MAX_DROP}, and among equal ones the one nearest a given point. A landing is a standing place over ground
 * that is none of {@link #HAZARDS} and no farmland, whose own spread is not a closed perch again. Water at least
 * two deep is a landing that costs nothing when a standing place lies within {@link #SHORE_BLOCKS} of it at its
 * level. The lowest edge's depth is told even when it is too deep, for the line that says what would help.</p>
 *
 * <p>Pure and bounded: at most {@link #MAX_PLACES} places a spread and a column of {@link #LOOK_DOWN} blocks an
 * edge. Any thread.</p>
 */
final class VillagerPerch {
    /** Blocks a walk drops without harm. */
    static final int SAFE_DROP = 3;
    /** The deepest drop a way down takes. */
    static final int MAX_DROP = 6;
    /** Blocks from the body at which a spread counts as ground with a way on. */
    static final int REACH_BLOCKS = 16;
    /** Standing places at which a spread counts as ground with a way on. */
    static final int MAX_PLACES = 256;
    /** Blocks of its own a body may stand at a landing's foot to shorten a drop. */
    static final int PLACED_BLOCKS = 3;
    /** How far below an edge a landing is looked for, to tell how deep the lowest edge is. */
    static final int LOOK_DOWN = 24;
    /** How near a water landing a standing place must lie. */
    static final int SHORE_BLOCKS = 4;
    /** Ground no body is dropped onto. */
    static final Set<String> HAZARDS = Set.of("minecraft:lava", "minecraft:fire", "minecraft:soul_fire", "minecraft:magma_block",
        "minecraft:cactus", "minecraft:sweet_berry_bush", "minecraft:powder_snow", "minecraft:campfire", "minecraft:soul_campfire",
        "minecraft:farmland", "minecraft:pointed_dripstone");
    private static final int[][] AROUND = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};

    private VillagerPerch() {
    }

    /** Reads a block; empty where its chunk is not loaded. */
    @FunctionalInterface
    interface Blocks {
        /** @return the block's namespaced key */
        Optional<String> key(int x, int y, int z);
    }

    /**
     * Where a body lands.
     *
     * @param x the landing cell
     * @param y the landing cell, the body's feet
     * @param z the landing cell
     * @param drop blocks from the perch's edge down to it
     * @param water whether it is water, which costs no health
     */
    record Landing(int x, int y, int z, int drop, boolean water) {
        /** @return the health the fall costs: one for each block beyond {@link #SAFE_DROP}, none into water */
        int cost() {
            return this.water ? 0 : Math.max(0, this.drop - SAFE_DROP);
        }
    }

    /**
     * What a read found.
     *
     * @param perch whether the body stands on a closed perch; false for ground with a way on or ground not read
     * @param places the standing places of the spread
     * @param lowestEdge the shallowest drop off the perch to any landing found within {@link #LOOK_DOWN}, 0 when none was found
     * @param landing the way down within {@link #MAX_DROP}, when there is one
     * @param beyond with no such way down, the shallowest landing up to {@link #PLACED_BLOCKS} deeper, which that many
     *     blocks stood at its foot would bring within reach
     */
    record Read(boolean perch, int places, int lowestEdge, Optional<Landing> landing, Optional<Landing> beyond) {
        static final Read WAY_ON = new Read(false, 0, 0, Optional.empty(), Optional.empty());
    }

    /**
     * Reads where a body stands.
     *
     * @param blocks the world's blocks
     * @param x the body's cell
     * @param y the body's cell, its feet
     * @param z the body's cell
     * @param nearX a point landings are preferred near, among equal drops
     * @param nearZ that point
     * @return the read
     */
    static Read read(final Blocks blocks, final int x, final int y, final int z, final int nearX, final int nearZ) {
        final Set<Long> perch = spread(blocks, x, y, z);
        if (perch == null) {
            return Read.WAY_ON;
        }
        Landing best = null;
        Landing beyond = null;
        int lowest = 0;
        for (long place : perch) {
            final int px = cx(place);
            final int py = cy(place);
            final int pz = cz(place);
            for (int[] side : AROUND) {
                if (side[0] != 0 && side[1] != 0) {
                    continue;
                }
                final int ex = px + side[0];
                final int ez = pz + side[1];
                // An edge: open at the body's height beside the perch, with nothing to stand on within the safe drop.
                if (!open(blocks, ex, py, ez) || !open(blocks, ex, py + 1, ez)) {
                    continue;
                }
                final Landing found = landing(blocks, ex, py, ez);
                if (found == null) {
                    continue;
                }
                lowest = lowest == 0 ? found.drop() : Math.min(lowest, found.drop());
                if (!found.water() && spread(blocks, found.x(), found.y(), found.z()) != null) {
                    // Only another perch to stand on.
                    continue;
                }
                if (found.drop() > MAX_DROP) {
                    if (found.drop() <= MAX_DROP + PLACED_BLOCKS && !found.water() && (beyond == null || found.drop() < beyond.drop())) {
                        beyond = found;
                    }
                    continue;
                }
                if (best == null || found.cost() < best.cost() || found.cost() == best.cost()
                    && distance(found, nearX, nearZ) < distance(best, nearX, nearZ)) {
                    best = found;
                }
            }
        }
        return new Read(true, perch.size(), lowest, Optional.ofNullable(best), best == null ? Optional.ofNullable(beyond) : Optional.empty());
    }

    /** The standing places reachable from a cell, or null when the spread is ground with a way on or could not be read. */
    private static Set<Long> spread(final Blocks blocks, final int x, final int y, final int z) {
        final Set<Long> seen = new HashSet<>();
        final Deque<long[]> queue = new ArrayDeque<>();
        seen.add(cell(x, y, z));
        queue.add(new long[] {x, y, z});
        while (!queue.isEmpty()) {
            final long[] at = queue.poll();
            for (int[] side : AROUND) {
                final int nx = (int) at[0] + side[0];
                final int nz = (int) at[2] + side[1];
                for (int ny = (int) at[1] + 1; ny >= (int) at[1] - SAFE_DROP; ny--) {
                    final Optional<String> below = blocks.key(nx, ny - 1, nz);
                    final Optional<String> feet = blocks.key(nx, ny, nz);
                    final Optional<String> head = blocks.key(nx, ny + 1, nz);
                    if (below.isEmpty() || feet.isEmpty() || head.isEmpty()) {
                        return null;
                    }
                    if (wayOn(feet.orElseThrow()) || wayOn(head.orElseThrow()) || wayOn(below.orElseThrow())) {
                        return null;
                    }
                    if (feet.orElseThrow().endsWith("_leaves") && isOpen(below.orElseThrow())) {
                        // Leaves where its head would go at the body's own height, the cell under them open: ground beside it
                        // under leaves, a way on once they are broken, no perch (live 2026-11-15: Leon, in a pocket under the
                        // jungle tree he felled, was read as on a perch and waited an hour for a block to stand on, while
                        // the way out through the leaves was never asked).
                        final Optional<String> ground = blocks.key(nx, ny - 2, nz);
                        // On ground, not on a tree's own leaves or logs, whose canopy is a perch like any.
                        if (ground.isPresent() && !isOpen(ground.orElseThrow()) && !ground.orElseThrow().equals("minecraft:water")
                            && !ground.orElseThrow().endsWith("_leaves") && !ground.orElseThrow().endsWith("_log")) {
                            return null;
                        }
                    }
                    if (!isOpen(feet.orElseThrow())) {
                        // A wall at this height: nothing below it in this column is reached from here.
                        break;
                    }
                    if (isOpen(head.orElseThrow()) && !isOpen(below.orElseThrow()) && !below.orElseThrow().equals("minecraft:water")
                        && !VillagerDestinationFloors.forbidden(below.orElseThrow())) {
                        if (seen.add(cell(nx, ny, nz))) {
                            if (seen.size() > MAX_PLACES || Math.abs(nx - x) > REACH_BLOCKS || Math.abs(nz - z) > REACH_BLOCKS) {
                                return null;
                            }
                            queue.add(new long[] {nx, ny, nz});
                        }
                        break;
                    }
                }
            }
        }
        return seen;
    }

    /** The first place a body dropped off an edge cell comes to rest, or null when none is found or the ground is not read. */
    private static Landing landing(final Blocks blocks, final int x, final int fromY, final int z) {
        for (int y = fromY - 1; y >= fromY - LOOK_DOWN; y--) {
            final Optional<String> below = blocks.key(x, y - 1, z);
            final Optional<String> feet = blocks.key(x, y, z);
            if (below.isEmpty() || feet.isEmpty()) {
                return null;
            }
            if (feet.orElseThrow().equals("minecraft:water")) {
                return below.orElseThrow().equals("minecraft:water") && shore(blocks, x, y, z)
                    ? new Landing(x, y, z, fromY - y, true) : null;
            }
            if (!isOpen(feet.orElseThrow())) {
                return null;
            }
            if (!isOpen(below.orElseThrow()) && !below.orElseThrow().equals("minecraft:water")) {
                if (fromY - y <= SAFE_DROP) {
                    // Within the safe drop: this is no edge of the perch, the spread would have taken it.
                    return null;
                }
                return HAZARDS.contains(below.orElseThrow())||VillagerDestinationFloors.forbidden(below.orElseThrow())
                    ? null : new Landing(x, y, z, fromY - y, false);
            }
        }
        return null;
    }

    /** Whether a standing place lies within {@link #SHORE_BLOCKS} of a water cell, at its level or one above. */
    private static boolean shore(final Blocks blocks, final int x, final int y, final int z) {
        for (int dx = -SHORE_BLOCKS; dx <= SHORE_BLOCKS; dx++) {
            for (int dz = -SHORE_BLOCKS; dz <= SHORE_BLOCKS; dz++) {
                for (int dy = 0; dy <= 1; dy++) {
                    final Optional<String> below = blocks.key(x + dx, y + dy - 1, z + dz);
                    if (below.isPresent() && !isOpen(below.orElseThrow()) && !below.orElseThrow().equals("minecraft:water")
                        && !VillagerDestinationFloors.forbidden(below.orElseThrow())
                        && open(blocks, x + dx, y + dy, z + dz) && open(blocks, x + dx, y + dy + 1, z + dz)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean open(final Blocks blocks, final int x, final int y, final int z) {
        return blocks.key(x, y, z).map(VillagerPerch::isOpen).orElse(false);
    }

    private static boolean isOpen(final String block) {
        return VillagerBodyCells.passable(block);
    }

    private static boolean wayOn(final String block) {
        return block.endsWith("_door") || block.endsWith("_fence_gate") || block.equals("minecraft:ladder") || block.endsWith("_trapdoor")
            || block.equals("minecraft:scaffolding")
            || block.endsWith("vine") || block.equals("minecraft:vine");
    }

    private static double distance(final Landing landing, final int x, final int z) {
        return Math.hypot(landing.x() - x, landing.z() - z);
    }

    private static long cell(final int x, final int y, final int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFFL);
    }

    private static int cx(final long cell) {
        return (int) (cell >> 38);
    }

    private static int cz(final long cell) {
        return (int) (cell << 26 >> 38);
    }

    private static int cy(final long cell) {
        return (int) (cell << 52 >> 52);
    }
}
