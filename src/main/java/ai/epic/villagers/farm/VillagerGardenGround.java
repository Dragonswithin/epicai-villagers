package ai.epic.villagers.farm;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Judges the garden ground of a village that has nowhere near its own height to lay out a farm plot (the maintainer,
 * 2026-11-13, for a village on a peak: "Small garden plots can be next to a house just don't break the house or
 * paths. Plots can be 1 block with one water if needed try to limit the placed water by maximize the plots per
 * water").
 *
 * <p>Given the cells a village could till where they lie ({@link Cell}, found by {@code VillagerGardens}), the
 * standing water already there and whether a cell could hold water, {@link #judge} says how the ground falls into
 * patches (cells at one height joined side by side), which cells standing water already keeps moist, and where
 * water would be placed: one cell at a time, always the cell that brings the most still-dry soil within
 * {@link #WATER_REACH} blocks of itself at its own height or one below (how far water keeps farmland moist), never
 * a second source where one already reaches, and down to a source for a single cell; of cells serving as many,
 * the one in the middle of what it serves. A cell chosen for water is no
 * longer soil. What no source reaches is farmed dry. Nothing is levelled and no shape is required. Pure and
 * Bukkit-free.</p>
 */
public final class VillagerGardenGround {
    /** Blocks across within which water keeps farmland moist. */
    public static final int WATER_REACH = 4;

    private VillagerGardenGround() {
    }

    /**
     * A block position: a soil block a garden could till, or a block of standing water.
     *
     * @param x block x
     * @param y the block's height
     * @param z block z
     */
    public record Cell(int x, int y, int z) {
    }

    /**
     * A water cell to place and what it would serve.
     *
     * @param cell the soil cell that would be dug out and poured
     * @param serves how many dry soil cells it would bring within reach
     */
    public record Water(Cell cell, int serves) {
    }

    /**
     * What a village's garden ground comes to.
     *
     * @param soil the cells to till, the water cells left out
     * @param patches how many patches the garden ground falls into, the water cells counted with them
     * @param lowest the lowest height of a garden cell
     * @param highest the highest height of a garden cell
     * @param byWater soil cells standing water already keeps moist
     * @param waters the water cells to place, the one serving most first
     * @param dry soil cells no source reaches, farmed dry
     */
    public record Judged(List<Cell> soil, int patches, int lowest, int highest, int byWater, List<Water> waters, int dry) {
        /** @return soil cells the placed water would serve */
        public int served() {
            return this.waters.stream().mapToInt(Water::serves).sum();
        }
    }

    /**
     * Judges a village's garden ground.
     *
     * @param ground the cells that could be tilled where they lie
     * @param standing blocks of standing water in or near the village
     * @param holdsWater whether a ground cell, dug out, would hold water: solid on its four sides and below
     * @return the judgement; with no ground, zero cells
     */
    public static Judged judge(final Set<Cell> ground, final Set<Cell> standing, final java.util.function.Predicate<Cell> holdsWater) {
        if (ground.isEmpty()) {
            return new Judged(List.of(), 0, 0, 0, 0, List.of(), 0);
        }
        // Every step below looks only at the cells within reach of one cell, so the work grows with the ground and not
        // with its square (live 2026-11-13: recounting every candidate against every dry cell on every round held a
        // server's tick for tens of seconds on a village's few thousand cells).
        final Set<Cell> dry = new HashSet<>();
        int byWater = 0;
        for (Cell cell : ground) {
            if (anyWithin(cell, standing, 0, 1)) {
                byWater++;
            } else {
                dry.add(cell);
            }
        }
        final Set<Cell> soil = new HashSet<>(ground);
        final List<Water> waters = new ArrayList<>();
        for (Placed placed : place(ground, dry, holdsWater, Integer.MAX_VALUE, cell -> 0.0D)) {
            soil.remove(placed.cell());
            waters.add(new Water(placed.cell(), placed.serves().size()));
        }
        final List<Cell> tilled = soil.stream()
            .sorted(Comparator.comparingInt(Cell::y).thenComparingInt(Cell::x).thenComparingInt(Cell::z)).toList();
        return new Judged(tilled, patches(ground), ground.stream().mapToInt(Cell::y).min().orElse(0),
            ground.stream().mapToInt(Cell::y).max().orElse(0), byWater, List.copyOf(waters), dry.size());
    }

    /**
     * A water cell to place and the soil cells it brings within reach.
     *
     * @param cell the soil cell that would be dug out and poured
     * @param serves the dry soil cells it serves, the nearest to it first
     */
    public record Placed(Cell cell, List<Cell> serves) {
    }

    /**
     * What a village tills of its garden ground to meet a need.
     *
     * @param need how many more field cells the village needs
     * @param byWater the cells tilled that standing water already keeps moist, nearest the houses first
     * @param waters the water cells to place for the rest, the one serving most first, each with the cells tilled by it
     * @param waiting how many cells of the need lie on ground open to a landing, which wait and are not tilled
     * @param unmet how much of the need the ground within reach of the village's height does not cover at all
     */
    public record Plan(int need, List<Cell> byWater, List<Placed> waters, int waiting, int unmet) {
        /** @return every cell to till: those by standing water, then each placed water's */
        public List<Cell> tilled() {
            final List<Cell> all = new ArrayList<>(this.byWater);
            this.waters.forEach(water -> all.addAll(water.serves()));
            return List.copyOf(all);
        }
    }

    /**
     * Plans what a village tills, by Minds' bounds of 2026-11-13 on the maintainer's words: the need decides how much, not the
     * ground; cells standing water already reaches come first and need no water placed; only ground within
     * {@code climb} blocks of the village's own height, nearest the houses first; water is placed only for what is
     * still short, best first. Only cells level all round are tilled ({@code level}): Core's walks may land on
     * farmland by a jump or a drop, which can turn it back to dirt, and a cell whose ground all round stands at its
     * own height can only be walked onto; what of the need lies on other ground waits and is counted.
     *
     * @param ground the cells that could be tilled where they lie
     * @param standing blocks of standing water in or near the village
     * @param holdsWater whether a ground cell, dug out, would hold water
     * @param need how many more field cells the village needs
     * @param villageY the height of the village's middle
     * @param climb how far above or below it a garden may lie
     * @param fromHouses how far a cell lies from the nearest house, in blocks
     * @param level whether a cell is level all round, so that no walk can land on it
     * @return the plan; with no need, nothing
     */
    public static Plan plan(
        final Set<Cell> ground,
        final Set<Cell> standing,
        final java.util.function.Predicate<Cell> holdsWater,
        final int need,
        final int villageY,
        final int climb,
        final java.util.function.ToDoubleFunction<Cell> fromHouses,
        final java.util.function.Predicate<Cell> level
    ) {
        if (need <= 0) {
            return new Plan(Math.max(0, need), List.of(), List.of(), 0, 0);
        }
        final Set<Cell> band = new HashSet<>();
        ground.stream().filter(cell -> Math.abs(cell.y() - villageY) <= climb).forEach(band::add);
        final Set<Cell> near = new HashSet<>();
        band.stream().filter(level).forEach(near::add);
        final Comparator<Cell> order = Comparator.comparingDouble(fromHouses::applyAsDouble)
            .thenComparingInt(Cell::y).thenComparingInt(Cell::x).thenComparingInt(Cell::z);
        final List<Cell> byWater = near.stream().filter(cell -> anyWithin(cell, standing, 0, 1)).sorted(order).limit(need).toList();
        int left = need - byWater.size();
        final List<Placed> waters = new ArrayList<>();
        if (left > 0) {
            final Set<Cell> dry = new HashSet<>();
            near.stream().filter(cell -> !anyWithin(cell, standing, 0, 1)).forEach(dry::add);
            // A water cell is taken from the dry ground only: a cell standing water reaches is tilled, not dug out. It
            // need not be level itself, since water is not trampled.
            final Set<Cell> candidates = new HashSet<>();
            band.stream().filter(cell -> !anyWithin(cell, standing, 0, 1)).forEach(candidates::add);
            for (Placed placed : place(candidates, dry, holdsWater, left, fromHouses)) {
                final List<Cell> taken = placed.serves().stream().limit(left).toList();
                waters.add(new Placed(placed.cell(), taken));
                left -= taken.size();
            }
        }
        final int waiting = Math.min(Math.max(0, left), band.size() - near.size());
        return new Plan(need, byWater, List.copyOf(waters), waiting, Math.max(0, left) - waiting);
    }

    /**
     * Places water one cell at a time, always the cell that serves the most still-dry soil, never where a source
     * already reaches, until {@code wanted} soil cells are served or no cell serves any. Of cells serving as many,
     * the one in the middle of what it serves, then the one nearest the houses.
     */
    private static List<Placed> place(
        final Set<Cell> ground,
        final Set<Cell> dry,
        final java.util.function.Predicate<Cell> holdsWater,
        final int wanted,
        final java.util.function.ToDoubleFunction<Cell> fromHouses
    ) {
        final List<Cell> candidates = ground.stream().filter(holdsWater)
            .sorted(Comparator.comparingDouble((Cell cell) -> fromHouses.applyAsDouble(cell))
                .thenComparingInt(Cell::y).thenComparingInt(Cell::x).thenComparingInt(Cell::z)).toList();
        final java.util.Map<Cell, int[]> counts = new java.util.HashMap<>();
        for (Cell candidate : candidates) {
            final int[] count = new int[2];
            forWithin(candidate, -1, 0, cell -> {
                if (!cell.equals(candidate) && dry.contains(cell)) {
                    count[0]++;
                    count[1] += across(candidate, cell);
                }
            });
            counts.put(candidate, count);
        }
        final List<Placed> placed = new ArrayList<>();
        int served = 0;
        while (!dry.isEmpty() && served < wanted) {
            Cell best = null;
            int[] bestCount = {0, Integer.MAX_VALUE};
            for (Cell candidate : candidates) {
                final int[] count = counts.get(candidate);
                // Of cells serving as many, the one in their middle: its water also reaches soil tilled there later.
                if (count != null && (count[0] > bestCount[0] || count[0] == bestCount[0] && count[0] > 0 && count[1] < bestCount[1])) {
                    bestCount = count;
                    best = candidate;
                }
            }
            if (best == null) {
                break;
            }
            final Cell water = best;
            final List<Cell> serves = new ArrayList<>();
            forWithin(water, -1, 0, cell -> {
                if (!cell.equals(water) && dry.contains(cell)) {
                    serves.add(cell);
                }
            });
            serves.sort(Comparator.comparingInt((Cell cell) -> across(water, cell))
                .thenComparingInt(Cell::y).thenComparingInt(Cell::x).thenComparingInt(Cell::z));
            placed.add(new Placed(water, List.copyOf(serves)));
            served += serves.size();
            counts.remove(water);
            final List<Cell> wetted = new ArrayList<>(serves);
            if (dry.contains(water)) {
                wetted.add(water);
            }
            for (Cell wet : wetted) {
                dry.remove(wet);
                // Every candidate that counted this cell counts it no more.
                forWithin(wet, 0, 1, candidate -> {
                    final int[] count = counts.get(candidate);
                    if (count != null && !candidate.equals(wet)) {
                        count[0]--;
                        count[1] -= across(candidate, wet);
                    }
                });
            }
        }
        return placed;
    }

    /** Blocks across between two cells, the longer of the two ways. */
    private static int across(final Cell first, final Cell second) {
        return Math.max(Math.abs(first.x() - second.x()), Math.abs(first.z() - second.z()));
    }

    /** Visits every position within {@link #WATER_REACH} across of a cell, at its height plus each offset from {@code low} to {@code high}. */
    private static void forWithin(final Cell cell, final int low, final int high, final java.util.function.Consumer<Cell> visit) {
        for (int dy = low; dy <= high; dy++) {
            for (int dx = -WATER_REACH; dx <= WATER_REACH; dx++) {
                for (int dz = -WATER_REACH; dz <= WATER_REACH; dz++) {
                    visit.accept(new Cell(cell.x() + dx, cell.y() + dy, cell.z() + dz));
                }
            }
        }
    }

    /** Whether any of a set lies within {@link #WATER_REACH} across of a cell, at its height plus an offset from {@code low} to {@code high}. */
    private static boolean anyWithin(final Cell cell, final Set<Cell> set, final int low, final int high) {
        final boolean[] found = {false};
        forWithin(cell, low, high, other -> found[0] |= set.contains(other));
        return found[0];
    }

    /** Whether water at one block keeps farmland at another moist: within reach across, at its height or one below. */
    static boolean reaches(final Cell water, final Cell soil) {
        return Math.abs(water.x() - soil.x()) <= WATER_REACH && Math.abs(water.z() - soil.z()) <= WATER_REACH
            && (soil.y() == water.y() || soil.y() == water.y() - 1);
    }

    /** Counts the patches: cells at one height joined side by side. */
    static int patches(final Set<Cell> ground) {
        final Set<Cell> left = new HashSet<>(ground);
        int patches = 0;
        while (!left.isEmpty()) {
            patches++;
            final ArrayDeque<Cell> open = new ArrayDeque<>();
            final Cell first = left.iterator().next();
            left.remove(first);
            open.add(first);
            while (!open.isEmpty()) {
                final Cell cell = open.poll();
                for (int[] side : new int[][] {{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
                    final Cell next = new Cell(cell.x() + side[0], cell.y(), cell.z() + side[1]);
                    if (left.remove(next)) {
                        open.add(next);
                    }
                }
            }
        }
        return patches;
    }
}
