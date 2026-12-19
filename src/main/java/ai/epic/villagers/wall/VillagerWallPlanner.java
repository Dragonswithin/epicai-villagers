package ai.epic.villagers.wall;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Fits a wall outline to the ground it crosses (the wall follows the ground up and
 * down, bends inward around larger bodies of water so a shoreline village never walls out into the
 * water, and may end against a cliff rather than continue at its foot).
 *
 * <p>Each column's ground is read through a {@link GroundReader}: the top solid block that is not a
 * log, leaves or a plant, so a tree on the line is ground plus what is cleared later. A run of at
 * least {@link #LARGE_WATER_RUN} water columns in a row, or a shorter run deeper than {@link
 * #MAXIMUM_FILL_BLOCKS}, is a larger body of water: each of its columns is moved inward along the
 * line to the village center to the first column of land, and the moved points are joined again
 * by four-connected lines, so the ring stays closed and follows the shore; the joined ring is
 * checked again, as a joining line may cross the water, at most {@link #BEND_PASSES} times. A shorter, shallow run of
 * water, a stream or a pond's corner, is built across: {@link VillagerWallPlan.Column#fillBelow} base blocks fill it from the bottom up. A
 * stretch more than {@link #CLIFF_DROP_BLOCKS} below the ground at the village center that a sudden
 * step of {@link #CLIFF_STEP_BLOCKS} or more leads down to is below a cliff and is skipped
 * ({@link #belowCliff}; a gentle slope is followed), and so is a column whose chunk was never
 * generated. Every side with built columns keeps a gate on one of them ({@link #gates}). The
 * wall's lowest block sits one above the ground, or one above a stream's surface. A light stands on
 * every {@link #LIGHT_SPACING}th built wall column, never on a gate (a torch or lantern every 8
 * blocks). Ground comes from Core's ground read (API 2.94), which answers asynchronously: a column
 * not read yet is {@link Surface#UNKNOWN}, and {@link #plan} then answers the columns it still needs
 * ({@link Result#missing}), all of them for a stage at once, so a plan takes at most three rounds of
 * reads a pass: the ring and the center, the shore rays of a lake, and the bent ring. Pure apart from the
 * reader.</p>
 */
public final class VillagerWallPlanner {
    static final int LARGE_WATER_RUN = 4;
    /** The deepest water the wall is built across, filled from the bed up; deeper water is a larger body. */
    public static final int MAXIMUM_FILL_BLOCKS = 3;
    /** How many times a bent ring is checked and bent again, as its joining lines may cross water. */
    static final int BEND_PASSES = 4;
    static final int CLIFF_DROP_BLOCKS = 8;
    static final int CLIFF_STEP_BLOCKS = 4;
    static final int LIGHT_SPACING = 8;

    /** What the ground of one column is. */
    public enum Surface {
        /** Solid ground the wall stands on. */
        LAND,
        /** Water at the surface, with a bed below it. */
        WATER,
        /** A column in a chunk that was never generated: the wall is not built there. */
        UNREAD,
        /** A column not read yet. */
        UNKNOWN
    }

    /**
     * A block column the planner names.
     *
     * @param x block x
     * @param z block z
     */
    public record Cell(int x, int z) {
        /**
         * Spreads nearby columns over the hash: the record's own {@code 31 * x + z} gives the columns of a wall ring, which
         * lie close together, few distinct values, and live on the test server (Core's server-thread recording, 2026-12-03) the
         * planner's sets and maps of them spent 23% of the server thread in {@code equals} and in probing them.
         */
        @Override
        public int hashCode() {
            long mixed = ((long) this.x << 32) ^ (this.z & 0xffffffffL);
            mixed *= 0x9E3779B97F4A7C15L;
            return (int) (mixed ^ (mixed >>> 32));
        }
    }

    /**
     * What planning came to.
     *
     * @param plan the plan, once every column it needs was read
     * @param missing the columns to read before planning again, empty with a plan
     */
    public record Result(Optional<VillagerWallPlan> plan, Set<Cell> missing) {
        /** Copies the missing columns. */
        public Result {
            missing = Set.copyOf(missing);
        }
    }

    /**
     * One column's ground.
     *
     * @param surface land, water, or unread
     * @param groundY for land the top solid block's y; for water the bed's top solid block's y
     * @param surfaceY the y of the top water block for water, otherwise {@code groundY}
     */
    public record Ground(Surface surface, int groundY, int surfaceY) {
    }

    /** World read boundary, replaceable in tests. */
    @FunctionalInterface
    public interface GroundReader {
        /** @return the column's ground */
        Ground read(int x, int z);
    }

    private VillagerWallPlanner() {
    }

    /**
     * Plans a wall.
     *
     * @param outline the laid-out ring
     * @param palette the village's blocks
     * @param centerX the village center x
     * @param centerZ the village center z
     * @param reader the ground reads so far
     * @return the plan, or the columns still to read
     */
    public static Result plan(
        final VillagerWallLayout.Outline outline,
        final VillagerWallPalette palette,
        final int centerX,
        final int centerZ,
        final GroundReader reader
    ) {
        final Ground center = reader.read(centerX, centerZ);
        final Set<Cell> missing = new HashSet<>();
        if (center.surface() == Surface.UNKNOWN) {
            missing.add(new Cell(centerX, centerZ));
        }
        if (center.surface() == Surface.UNKNOWN) {
            for (VillagerWallLayout.Column column : outline.columns()) {
                if (reader.read(column.x(), column.z()).surface() == Surface.UNKNOWN) {
                    missing.add(new Cell(column.x(), column.z()));
                }
            }
            return new Result(Optional.empty(), missing);
        }
        if (center.surface() != Surface.LAND && center.surface() != Surface.WATER) {
            return new Result(Optional.empty(), Set.of());
        }
        List<VillagerWallLayout.Column> joined = outline.columns();
        for (int pass = 0; pass < BEND_PASSES; pass++) {
            final List<Ground> grounds = new ArrayList<>();
            for (VillagerWallLayout.Column column : joined) {
                final Ground ground = reader.read(column.x(), column.z());
                if (ground.surface() == Surface.UNKNOWN) {
                    missing.add(new Cell(column.x(), column.z()));
                }
                grounds.add(ground);
            }
            if (!missing.isEmpty()) {
                return new Result(Optional.empty(), missing);
            }
            final boolean[] large = largeWater(grounds);
            boolean anyLarge = false;
            final List<VillagerWallLayout.Column> bent = new ArrayList<>();
            for (int index = 0; index < joined.size(); index++) {
                final VillagerWallLayout.Column column = joined.get(index);
                if (!large[index]) {
                    bent.add(column);
                    continue;
                }
                anyLarge = true;
                final Optional<int[]> shore = shore(column.x(), column.z(), centerX, centerZ, reader, missing);
                shore.ifPresent(cell -> bent.add(new VillagerWallLayout.Column(cell[0], cell[1], column.side(), column.gate())));
            }
            if (!missing.isEmpty()) {
                return new Result(Optional.empty(), missing);
            }
            if (!anyLarge) {
                break;
            }
            joined = join(bent, reader);
        }
        for (VillagerWallLayout.Column column : joined) {
            if (reader.read(column.x(), column.z()).surface() == Surface.UNKNOWN) {
                missing.add(new Cell(column.x(), column.z()));
            }
        }
        if (!missing.isEmpty()) {
            return new Result(Optional.empty(), missing);
        }
        final List<Ground> joinedGrounds = joined.stream().map(column -> reader.read(column.x(), column.z())).toList();
        final boolean[] belowCliff = belowCliff(joinedGrounds, center.groundY());
        final boolean[] gate = gates(joined, joinedGrounds, belowCliff);
        final List<VillagerWallPlan.Column> planned = new ArrayList<>();
        int sinceLight = 0;
        for (int index = 0; index < joined.size(); index++) {
            final VillagerWallLayout.Column column = joined.get(index);
            final Ground ground = joinedGrounds.get(index);
            if (ground.surface() == Surface.UNREAD || belowCliff[index]) {
                planned.add(new VillagerWallPlan.Column(column.x(), column.z(), ground.groundY() + 1,
                    VillagerWallPlan.Kind.SKIPPED, false, 0));
                continue;
            }
            final int fill = ground.surface() == Surface.WATER ? ground.surfaceY() - ground.groundY() : 0;
            final int baseY = (ground.surface() == Surface.WATER ? ground.surfaceY() : ground.groundY()) + 1;
            if (gate[index]) {
                planned.add(new VillagerWallPlan.Column(column.x(), column.z(), baseY, VillagerWallPlan.Kind.GATE, false, fill));
                continue;
            }
            sinceLight++;
            final boolean light = sinceLight >= LIGHT_SPACING;
            if (light) {
                sinceLight = 0;
            }
            planned.add(new VillagerWallPlan.Column(column.x(), column.z(), baseY, VillagerWallPlan.Kind.WALL, light, fill));
        }
        return new Result(Optional.of(new VillagerWallPlan(outline.shape(), palette, planned)), Set.of());
    }

    /**
     * Marks the columns below a cliff: a run of columns lying more than {@link #CLIFF_DROP_BLOCKS}
     * under the center's ground that a sudden step of at least {@link #CLIFF_STEP_BLOCKS} between
     * neighbouring columns leads down to, at either end. Ground that falls away gently is a slope, and
     * the wall follows it down; a ring that lies low all the way round is a slope too.
     */
    static boolean[] belowCliff(final List<Ground> grounds, final int centerY) {
        final int size = grounds.size();
        final boolean[] low = new boolean[size];
        for (int index = 0; index < size; index++) {
            low[index] = grounds.get(index).surface() != Surface.UNREAD && grounds.get(index).groundY() < centerY - CLIFF_DROP_BLOCKS;
        }
        final boolean[] below = new boolean[size];
        int start = -1;
        for (int index = 0; index < size; index++) {
            if (!low[index]) {
                start = index;
                break;
            }
        }
        if (start < 0) {
            return below;
        }
        for (int step = 1; step <= size; step++) {
            final int first = (start + step) % size;
            if (!low[first]) {
                continue;
            }
            int last = first;
            int length = 1;
            while (length < size && low[(last + 1) % size]) {
                last = (last + 1) % size;
                length++;
            }
            final Ground before = grounds.get(Math.floorMod(first - 1, size));
            final Ground after = grounds.get((last + 1) % size);
            final boolean cliff = before.groundY() - grounds.get(first).groundY() >= CLIFF_STEP_BLOCKS
                || after.groundY() - grounds.get(last).groundY() >= CLIFF_STEP_BLOCKS;
            for (int marked = 0; marked < length; marked++) {
                below[(first + marked) % size] = cliff;
            }
            step += length;
        }
        return below;
    }

    /**
     * Puts a gate on every side that has built columns: the side's own gate when it is built,
     * otherwise the built column nearest the side's middle (at least one gate on every side).
     */
    static boolean[] gates(final List<VillagerWallLayout.Column> columns, final List<Ground> grounds, final boolean[] belowCliff) {
        final boolean[] gate = new boolean[columns.size()];
        final java.util.Map<Integer, List<Integer>> sides = new java.util.TreeMap<>();
        for (int index = 0; index < columns.size(); index++) {
            final boolean built = grounds.get(index).surface() != Surface.UNREAD && !belowCliff[index];
            if (built) {
                sides.computeIfAbsent(columns.get(index).side(), ignored -> new ArrayList<>()).add(index);
            }
        }
        for (List<Integer> built : sides.values()) {
            final Optional<Integer> own = built.stream().filter(index -> columns.get(index).gate()).findFirst();
            gate[own.orElse(built.get(built.size() / 2))] = true;
        }
        return gate;
    }

    /** A four-connected path from one cell to another, both included, keeping off water where it can. */
    static List<int[]> path(final int x0, final int z0, final int x1, final int z1, final GroundReader reader) {
        final List<int[]> cells = new ArrayList<>();
        int x = x0;
        int z = z0;
        cells.add(new int[] {x, z});
        while (x != x1 || z != z1) {
            final int nextX = x + Integer.signum(x1 - x);
            final int nextZ = z + Integer.signum(z1 - z);
            final boolean preferX = Math.abs(x1 - x) >= Math.abs(z1 - z);
            if (x == x1) {
                z = nextZ;
            } else if (z == z1) {
                x = nextX;
            } else {
                final boolean xWet = reader.read(nextX, z).surface() == Surface.WATER;
                final boolean zWet = reader.read(x, nextZ).surface() == Surface.WATER;
                if (preferX ? !xWet || zWet : zWet && !xWet) {
                    x = nextX;
                } else {
                    z = nextZ;
                }
            }
            cells.add(new int[] {x, z});
        }
        return cells;
    }

    /**
     * Marks the columns of larger water bodies: runs of at least {@link #LARGE_WATER_RUN} water
     * columns, or of any length when the water is deeper than {@link #MAXIMUM_FILL_BLOCKS} anywhere in
     * the run, the ring wrapping round.
     */
    static boolean[] largeWater(final List<Ground> grounds) {
        final int size = grounds.size();
        final boolean[] large = new boolean[size];
        int start = -1;
        for (int index = 0; index < size; index++) {
            if (grounds.get(index).surface() != Surface.WATER) {
                start = index;
                break;
            }
        }
        if (start < 0) {
            return large;
        }
        int run = 0;
        boolean deep = false;
        for (int step = 1; step <= size; step++) {
            final int index = (start + step) % size;
            if (grounds.get(index).surface() == Surface.WATER) {
                run++;
                deep |= grounds.get(index).surfaceY() - grounds.get(index).groundY() > MAXIMUM_FILL_BLOCKS;
                continue;
            }
            if (run >= LARGE_WATER_RUN || run > 0 && deep) {
                for (int back = 1; back <= run; back++) {
                    large[Math.floorMod(index - back, size)] = true;
                }
            }
            run = 0;
            deep = false;
        }
        return large;
    }

    /**
     * The first land column from a water column toward the village center; when the ray holds a
     * column not read yet, every column of the ray is named missing and nothing is answered.
     */
    private static Optional<int[]> shore(
        final int x,
        final int z,
        final int centerX,
        final int centerZ,
        final GroundReader reader,
        final Set<Cell> missing
    ) {
        final double length = Math.max(1.0D, Math.hypot(centerX - x, centerZ - z));
        final double stepX = (centerX - x) / length;
        final double stepZ = (centerZ - z) / length;
        final int steps = (int) length;
        for (int step = 1; step <= steps; step++) {
            final int cellX = (int) Math.round(x + stepX * step);
            final int cellZ = (int) Math.round(z + stepZ * step);
            final Ground ground = reader.read(cellX, cellZ);
            if (ground.surface() == Surface.UNKNOWN) {
                for (int all = 1; all <= steps; all++) {
                    missing.add(new Cell((int) Math.round(x + stepX * all), (int) Math.round(z + stepZ * all)));
                }
                return Optional.empty();
            }
            if (ground.surface() == Surface.LAND) {
                return Optional.of(new int[] {cellX, cellZ});
            }
        }
        return Optional.of(new int[] {x, z});
    }

    /**
     * Joins a ring of points with four-connected paths, dropping repeats, so it stays closed. Each
     * path steps along the axis with more left to go, but where that cell is water and the other
     * step's is not, it takes the other, so a joining path keeps to the shore rather than cutting
     * back across the water it was bent around.
     */
    static List<VillagerWallLayout.Column> join(final List<VillagerWallLayout.Column> points, final GroundReader reader) {
        final List<VillagerWallLayout.Column> joined = new ArrayList<>();
        final Set<String> seen = new HashSet<>();
        for (int index = 0; index < points.size(); index++) {
            final VillagerWallLayout.Column from = points.get(index);
            final VillagerWallLayout.Column to = points.get((index + 1) % points.size());
            final List<int[]> line = path(from.x(), from.z(), to.x(), to.z(), reader);
            for (int cell = 0; cell < line.size() - 1; cell++) {
                final int[] at = line.get(cell);
                if (seen.add(at[0] + "," + at[1])) {
                    joined.add(new VillagerWallLayout.Column(at[0], at[1], from.side(), cell == 0 && from.gate()));
                }
            }
        }
        return joined;
    }
}
