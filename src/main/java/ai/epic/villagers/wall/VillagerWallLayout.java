package ai.epic.villagers.wall;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * Lays out a village wall's outline: the ordered ring of block columns it stands on, and where its
 * gates are, before any terrain is read (the shape is chosen at random from circle,
 * rectangle, square and triangle, with at least one gate on every side, around the village's
 * defended area).
 *
 * <p>The outline is drawn around the defended circle (center and radius): a {@link
 * VillagerWallShape#CIRCLE} on it, a {@link VillagerWallShape#SQUARE} around it, a {@link
 * VillagerWallShape#RECTANGLE} around it stretched {@link #RECTANGLE_STRETCH_MINIMUM} to
 * {@link #RECTANGLE_STRETCH_MAXIMUM} times along one axis, or a {@link VillagerWallShape#TRIANGLE}
 * whose sides touch it, pointing to one of the four compass directions. Square and rectangle are
 * axis-aligned so their walls run straight along the block grid. Every edge is drawn as a
 * four-connected line, so consecutive columns always share a face and no diagonal gap is left for
 * a mob to slip through; where a sharp corner makes the line step out and back, the spike is cut. A polygon has a gate in the middle of each side; a circle has one at each
 * compass point. The choice of shape, stretch and direction comes from a seed (the village key), so
 * a village keeps its wall across restarts. Pure and Bukkit-free.</p>
 */
public final class VillagerWallLayout {
    static final double RECTANGLE_STRETCH_MINIMUM = 1.2D;
    static final double RECTANGLE_STRETCH_MAXIMUM = 1.4D;

    /**
     * One column of the outline.
     *
     * @param x block x
     * @param z block z
     * @param side which side of the shape the column lies on, from 0
     * @param gate whether the column is a gate
     */
    public record Column(int x, int z, int side, boolean gate) {
    }

    /**
     * A laid-out outline.
     *
     * @param shape the shape chosen
     * @param columns the ring of columns, in order, each sharing a face with the next and the last
     *     with the first
     */
    public record Outline(VillagerWallShape shape, List<Column> columns) {
        /** Copies the columns. */
        public Outline {
            columns = List.copyOf(columns);
        }

        /** @return how many gates the outline has */
        public long gates() {
            return this.columns.stream().filter(Column::gate).count();
        }
    }

    private VillagerWallLayout() {
    }

    /**
     * Lays out a village's wall.
     *
     * @param seed a value fixed for the village, such as its key's hash
     * @param centerX the defended area's center x
     * @param centerZ the defended area's center z
     * @param radius the defended area's radius
     * @return the outline
     */
    public static Outline layOut(final long seed, final double centerX, final double centerZ, final double radius) {
        final Random random = new Random(seed);
        final VillagerWallShape shape = VillagerWallShape.values()[random.nextInt(VillagerWallShape.values().length)];
        return layOut(shape, random, centerX, centerZ, radius);
    }

    /**
     * Lays out a wall of a given shape.
     *
     * @param shape the shape
     * @param random the source of the stretch and direction
     * @param centerX the defended area's center x
     * @param centerZ the defended area's center z
     * @param radius the defended area's radius
     * @return the outline
     */
    static Outline layOut(
        final VillagerWallShape shape,
        final Random random,
        final double centerX,
        final double centerZ,
        final double radius
    ) {
        return switch (shape) {
            case CIRCLE -> circle(centerX, centerZ, radius);
            case SQUARE -> polygon(shape, rectangle(centerX, centerZ, radius, radius));
            case RECTANGLE -> {
                final double stretch = RECTANGLE_STRETCH_MINIMUM
                    + random.nextDouble() * (RECTANGLE_STRETCH_MAXIMUM - RECTANGLE_STRETCH_MINIMUM);
                yield random.nextBoolean()
                    ? polygon(shape, rectangle(centerX, centerZ, radius * stretch, radius))
                    : polygon(shape, rectangle(centerX, centerZ, radius, radius * stretch));
            }
            case TRIANGLE -> polygon(shape, triangle(centerX, centerZ, radius, random.nextInt(4)));
        };
    }

    private static List<int[]> rectangle(final double cx, final double cz, final double halfX, final double halfZ) {
        final int west = (int) Math.floor(cx - halfX);
        final int east = (int) Math.ceil(cx + halfX);
        final int north = (int) Math.floor(cz - halfZ);
        final int south = (int) Math.ceil(cz + halfZ);
        return List.of(new int[] {west, north}, new int[] {east, north}, new int[] {east, south}, new int[] {west, south});
    }

    /** An equilateral triangle whose sides touch the circle, one corner toward a compass direction. */
    private static List<int[]> triangle(final double cx, final double cz, final double radius, final int direction) {
        final List<int[]> corners = new ArrayList<>();
        final double start = Math.toRadians(-90.0D + 90.0D * direction);
        for (int corner = 0; corner < 3; corner++) {
            final double angle = start + Math.toRadians(120.0D * corner);
            corners.add(new int[] {
                (int) Math.round(cx + 2.0D * radius * Math.cos(angle)),
                (int) Math.round(cz + 2.0D * radius * Math.sin(angle))
            });
        }
        return corners;
    }

    private static Outline polygon(final VillagerWallShape shape, final List<int[]> corners) {
        final List<Column> columns = new ArrayList<>();
        for (int side = 0; side < corners.size(); side++) {
            final int[] from = corners.get(side);
            final int[] to = corners.get((side + 1) % corners.size());
            final List<int[]> line = line(from[0], from[1], to[0], to[1]);
            final int gate = line.size() / 2;
            for (int index = 0; index < line.size() - 1; index++) {
                columns.add(new Column(line.get(index)[0], line.get(index)[1], side, index == gate));
            }
        }
        return new Outline(shape, withoutSpikes(columns));
    }

    /**
     * Removes the spikes a sharp corner leaves, where the ring steps out and straight back (a cell's
     * neighbours on both sides are the same cell), so no column appears twice.
     */
    static List<Column> withoutSpikes(final List<Column> ring) {
        final List<Column> trimmed = new ArrayList<>(ring);
        boolean changed = true;
        while (changed && trimmed.size() > 3) {
            changed = false;
            for (int index = 0; index < trimmed.size(); index++) {
                final Column before = trimmed.get(Math.floorMod(index - 1, trimmed.size()));
                final Column after = trimmed.get((index + 1) % trimmed.size());
                if (before.x() == after.x() && before.z() == after.z()) {
                    final Column spike = trimmed.get(index);
                    final int afterIndex = (index + 1) % trimmed.size();
                    if (spike.gate() || after.gate()) {
                        final int beforeIndex = Math.floorMod(index - 1, trimmed.size());
                        trimmed.set(beforeIndex, new Column(before.x(), before.z(), before.side(), true));
                    }
                    if (afterIndex > index) {
                        trimmed.remove(afterIndex);
                        trimmed.remove(index);
                    } else {
                        trimmed.remove(index);
                        trimmed.remove(afterIndex);
                    }
                    changed = true;
                    break;
                }
            }
        }
        return trimmed;
    }

    private static Outline circle(final double cx, final double cz, final double radius) {
        final Set<String> seen = new LinkedHashSet<>();
        final List<int[]> ring = new ArrayList<>();
        final int steps = Math.max(64, (int) Math.ceil(2.0D * Math.PI * radius * 4.0D));
        int[] previous = null;
        for (int step = 0; step <= steps; step++) {
            final double angle = 2.0D * Math.PI * step / steps;
            final int[] point = {(int) Math.round(cx + radius * Math.cos(angle)), (int) Math.round(cz + radius * Math.sin(angle))};
            if (previous != null) {
                for (int[] cell : line(previous[0], previous[1], point[0], point[1])) {
                    if (seen.add(cell[0] + "," + cell[1])) {
                        ring.add(cell);
                    }
                }
            }
            previous = point;
        }
        final int[] gates = new int[4];
        final double[][] compass = {{cx + radius, cz}, {cx, cz + radius}, {cx - radius, cz}, {cx, cz - radius}};
        for (int point = 0; point < 4; point++) {
            int nearest = 0;
            double best = Double.MAX_VALUE;
            for (int index = 0; index < ring.size(); index++) {
                final double dx = ring.get(index)[0] - compass[point][0];
                final double dz = ring.get(index)[1] - compass[point][1];
                if (dx * dx + dz * dz < best) {
                    best = dx * dx + dz * dz;
                    nearest = index;
                }
            }
            gates[point] = nearest;
        }
        final List<Column> columns = new ArrayList<>();
        for (int index = 0; index < ring.size(); index++) {
            final int quarter = (int) Math.floor(4.0D * index / ring.size());
            boolean gate = false;
            for (int point : gates) {
                gate |= point == index;
            }
            columns.add(new Column(ring.get(index)[0], ring.get(index)[1], quarter, gate));
        }
        return new Outline(VillagerWallShape.CIRCLE, columns);
    }

    /**
     * A four-connected line of cells from one cell to another, both included: where a step would
     * move diagonally, the cell beside it along x is taken first.
     */
    static List<int[]> line(final int x0, final int z0, final int x1, final int z1) {
        final List<int[]> cells = new ArrayList<>();
        int x = x0;
        int z = z0;
        final int dx = Math.abs(x1 - x0);
        final int dz = Math.abs(z1 - z0);
        final int sx = Integer.signum(x1 - x0);
        final int sz = Integer.signum(z1 - z0);
        int error = dx - dz;
        cells.add(new int[] {x, z});
        while (x != x1 || z != z1) {
            final int doubled = 2 * error;
            if (doubled > -dz && x != x1) {
                error -= dz;
                x += sx;
            } else {
                error += dx;
                z += sz;
            }
            cells.add(new int[] {x, z});
        }
        return cells;
    }
}
