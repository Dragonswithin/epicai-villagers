package ai.epic.villagers.farm;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Chooses where a village's next farm plot goes, outside its wall (farms stand
 * outside the wall, on space cleared and levelled for them).
 *
 * <p>{@link #candidates} lists plot corners on a ring around the village center, every
 * {@link #STEP} blocks of arc, so that the whole plot lies between {@code inner} (the wall's
 * radius plus a {@link #MARGIN}) and {@code inner} plus {@link #RING_DEPTH}. {@link #choose}
 * judges each from the ground under its columns ({@link Ground}): every column must be read, dry
 * and of {@link #NATURAL} ground, the highest and lowest at most {@link #MAX_SPREAD} apart, and it
 * must not overlap a plot already taken; the plot's level is the columns' median ground, and the
 * candidate needing the least digging and filling (a tree trunk counting {@link #TRUNK_COST}) wins.
 * Given the village's own height, the climb counts too (Minds, 2026-11-13, after three farmers of a hill village
 * starved commuting seventy blocks down to their plots): every block between a plot's level and the village
 * costs {@link #HEIGHT_COST}, and a plot more than {@link #MAX_CLIMB} above or below the village is chosen only
 * when the ring has no buildable ground nearer its height, then the nearest in height ({@link #ring} says what
 * the ring offers); a plot at water that far off is no place at all.
 * {@link #readAtWater} lists instead where a plot at water could lie on the same ring: a 9 by 9 whose
 * mouth has a column of water right beside it, at the level of that water's surface, on ground no
 * more than {@link #MAX_SINK} above or below it ("Yes, sunk one block allowed").
 * Pure and Bukkit-free.</p>
 */
public final class VillagerFarmSites {
    static final int STEP = 6;
    /** How far beyond the wall's radius every block of a plot must lie. */
    public static final int MARGIN = 4;
    static final int RING_DEPTH = 24;
    static final int MAX_SPREAD = 3;
    static final int TRUNK_COST = 4;
    /** What a block of height between a plot's level and its village costs in the choice, in cells of digging. */
    public static final int HEIGHT_COST = 8;
    /** How far above or below its village a plot may lie while the ring has ground nearer the village's height. */
    public static final int MAX_CLIMB = 12;
    /** Ground a plot may be levelled on. */
    static final Set<String> NATURAL = Set.of(
        "minecraft:grass_block", "minecraft:dirt", "minecraft:coarse_dirt", "minecraft:podzol", "minecraft:mycelium",
        "minecraft:rooted_dirt", "minecraft:sand", "minecraft:red_sand", "minecraft:gravel", "minecraft:stone",
        "minecraft:snow_block", "minecraft:mud", "minecraft:clay"
    );

    /**
     * What a column's ground read shows.
     *
     * @param groundY the ground block's y
     * @param block the ground block's key
     * @param dry whether no fluid stands on it
     * @param trunk whether a tree trunk stands on it
     */
    public record Ground(int groundY, String block, boolean dry, boolean trunk) {
    }

    /**
     * A chosen plot.
     *
     * @param minX its lowest x
     * @param minZ its lowest z
     * @param level the y of its frame, farmland and water
     * @param size its size
     */
    public record Site(int minX, int minZ, int level, VillagerFarmLayout.Size size) {
        /** @return whether it overlaps another plot, one block of gap counting as overlap */
        public boolean overlaps(final Site other) {
            return this.minX - 1 <= other.minX + other.size.width() && other.minX - 1 <= this.minX + this.size.width()
                && this.minZ - 1 <= other.minZ + other.size.depth() && other.minZ - 1 <= this.minZ + this.size.depth();
        }
    }

    private VillagerFarmSites() {
    }

    /**
     * Lists plot corners on the ring outside a wall.
     *
     * @param centerX village center x
     * @param centerZ village center z
     * @param wallRadius the wall's outermost radius
     * @param size the plot's size
     * @return corners, the nearest ring first
     */
    public static List<int[]> candidates(final int centerX, final int centerZ, final double wallRadius, final VillagerFarmLayout.Size size) {
        final List<int[]> corners = new ArrayList<>();
        final double inner = wallRadius + MARGIN + Math.hypot(size.width(), size.depth()) / 2.0D;
        for (double radius = inner; radius <= inner + RING_DEPTH; radius += STEP) {
            final int points = Math.max(8, (int) (2 * Math.PI * radius / STEP));
            for (int i = 0; i < points; i++) {
                final double angle = 2 * Math.PI * i / points;
                corners.add(new int[] {
                    (int) Math.round(centerX + radius * Math.cos(angle)) - size.width() / 2,
                    (int) Math.round(centerZ + radius * Math.sin(angle)) - size.depth() / 2
                });
            }
        }
        return List.copyOf(corners);
    }

    /**
     * Chooses the best plot among candidates.
     *
     * @param corners candidate corners from {@link #candidates}
     * @param size the plot's size
     * @param ground each read column's ground, keyed by {@link #cell}
     * @param taken plots already laid out
     * @return the chosen plot, or empty when no candidate is buildable
     */
    public static Optional<Site> choose(
        final List<int[]> corners,
        final VillagerFarmLayout.Size size,
        final Map<Long, Ground> ground,
        final List<Site> taken
    ) {
        return choose(corners, size, ground, taken, null);
    }

    /**
     * Chooses the best plot among candidates for a village at a known height: the climb counts
     * {@link #HEIGHT_COST} a block, and a plot more than {@link #MAX_CLIMB} from the village's height is taken only
     * when no candidate nearer it is buildable, then the nearest in height.
     *
     * @param corners candidate corners from {@link #candidates}
     * @param size the plot's size
     * @param ground each read column's ground, keyed by {@link #cell}
     * @param taken plots already laid out
     * @param villageY the height of the village's middle
     * @return the chosen plot, or empty when no candidate is buildable
     */
    public static Optional<Site> choose(
        final List<int[]> corners,
        final VillagerFarmLayout.Size size,
        final Map<Long, Ground> ground,
        final List<Site> taken,
        final int villageY
    ) {
        return choose(corners, size, ground, taken, Integer.valueOf(villageY));
    }

    /**
     * What a ring offers a village for an ordinary plot.
     *
     * @param buildable how many candidate corners are buildable
     * @param lowest the lowest level among them
     * @param highest the highest level among them
     * @param nearest the level among them nearest the village's height
     */
    public record RingRead(int buildable, int lowest, int highest, int nearest) {
    }

    /**
     * Says what a ring offers for an ordinary plot, for a survey line.
     *
     * @param corners candidate corners from {@link #candidates}
     * @param size the plot's size
     * @param ground each read column's ground, keyed by {@link #cell}
     * @param taken plots already laid out
     * @param villageY the height of the village's middle
     * @return the buildable corners' count and levels, empty when none is buildable
     */
    public static Optional<RingRead> ring(
        final List<int[]> corners, final VillagerFarmLayout.Size size, final Map<Long, Ground> ground, final List<Site> taken,
        final int villageY
    ) {
        final List<Integer> levels = corners.stream().map(corner -> choose(List.<int[]>of(corner), size, ground, taken))
            .flatMap(Optional::stream).map(Site::level).sorted().toList();
        return levels.isEmpty() ? Optional.empty() : Optional.of(new RingRead(levels.size(), levels.getFirst(), levels.getLast(),
            levels.stream().min(java.util.Comparator.comparingInt(level -> Math.abs(level - villageY))).orElseThrow()));
    }

    private static Optional<Site> choose(
        final List<int[]> corners,
        final VillagerFarmLayout.Size size,
        final Map<Long, Ground> ground,
        final List<Site> taken,
        final Integer villageY
    ) {
        Site best = null;
        int bestCost = Integer.MAX_VALUE;
        Site nearestFar = null;
        int nearestFarClimb = Integer.MAX_VALUE;
        int nearestFarCost = Integer.MAX_VALUE;
        for (int[] corner : corners) {
            final int[] heights = new int[size.width() * size.depth()];
            int trunks = 0;
            boolean usable = true;
            for (int dx = 0; dx < size.width() && usable; dx++) {
                for (int dz = 0; dz < size.depth(); dz++) {
                    final Ground column = ground.get(cell(corner[0] + dx, corner[1] + dz));
                    if (column == null || !column.dry() || !NATURAL.contains(column.block())) {
                        usable = false;
                        break;
                    }
                    heights[dx * size.depth() + dz] = column.groundY();
                    trunks += column.trunk() ? 1 : 0;
                }
            }
            if (!usable) {
                continue;
            }
            final int[] sorted = heights.clone();
            Arrays.sort(sorted);
            if (sorted[sorted.length - 1] - sorted[0] > MAX_SPREAD) {
                continue;
            }
            final int level = sorted[sorted.length / 2];
            final Site site = new Site(corner[0], corner[1], level, size);
            if (taken.stream().anyMatch(site::overlaps)) {
                continue;
            }
            final int digging = Arrays.stream(heights).map(y -> Math.abs(y - level)).sum() + trunks * TRUNK_COST;
            final int climb = villageY == null ? 0 : Math.abs(level - villageY);
            if (climb > MAX_CLIMB) {
                if (climb < nearestFarClimb || climb == nearestFarClimb && digging < nearestFarCost) {
                    nearestFarClimb = climb;
                    nearestFarCost = digging;
                    nearestFar = site;
                }
                continue;
            }
            final int cost = digging + climb * HEIGHT_COST;
            if (cost < bestCost) {
                bestCost = cost;
                best = site;
            }
        }
        return Optional.ofNullable(best != null ? best : nearestFar);
    }

    /** How far beyond a wall's radius the columns of a plot at water can lie: the ring and a whole plot across its corner. */
    public static final int RING_REACH = MARGIN + RING_DEPTH + 14;

    /** How far the ground of a plot at water may lie above its level, cut down to it, or below it, filled up. */
    public static final int MAX_SINK = 1;

    /**
     * What a read of a ring gives for a plot at water.
     *
     * @param places the plots that fit, the least levelling first, then the nearest the wall
     * @param mouths how many plots were tried: four for every column with water on it
     * @param offRing those lying too near the wall or beyond the ring
     * @param unread those with a column not read
     * @param unnatural those with a column that is wet or not of {@link #NATURAL} ground
     * @param steep those with a column more than {@link #MAX_SINK} from the water's level
     * @param taken those overlapping a plot already laid out
     * @param climb those lying more than {@link #MAX_CLIMB} above or below the village
     */
    public record WaterRead(List<Judged> places, int mouths, int offRing, int unread, int unnatural, int steep, int taken, int climb) {
    }

    /**
     * Lists where a plot at water could lie: for every read column with water on it, the four 9 by 9 plots whose mouth
     * that column lies right beside, each at the level of the water's surface. A plot is kept when no block of it lies
     * nearer the village center than the wall's radius plus {@link #MARGIN}, its middle no farther than the ring
     * {@link #candidates} uses, every one of its columns is read, dry, of {@link #NATURAL} ground and within
     * {@link #MAX_SINK} of the level, and it overlaps no plot taken.
     *
     * @param centerX village center x
     * @param centerZ village center z
     * @param wallRadius the wall's outermost radius
     * @param ground each read column's ground, keyed by {@link #cell}; a wet column's {@link Ground#groundY} is its
     *     water's surface
     * @param taken plots already laid out
     * @return the plots that fit and how many were ruled out by what
     */
    public static WaterRead readAtWater(
        final int centerX, final int centerZ, final double wallRadius, final Map<Long, Ground> ground, final List<Site> taken
    ) {
        return readAtWater(centerX, centerZ, wallRadius, ground, taken, null);
    }

    /**
     * {@link #readAtWater(int, int, double, Map, List)} for a village at a known height: a plot more than
     * {@link #MAX_CLIMB} above or below it is no place, and among the rest each block of climb counts
     * {@link #HEIGHT_COST} beside the levelling.
     *
     * @param centerX village center x
     * @param centerZ village center z
     * @param wallRadius the wall's outermost radius
     * @param ground each read column's ground, keyed by {@link #cell}
     * @param taken plots already laid out
     * @param villageY the height of the village's middle
     * @return the plots that fit and how many were ruled out by what
     */
    public static WaterRead readAtWater(
        final int centerX, final int centerZ, final double wallRadius, final Map<Long, Ground> ground, final List<Site> taken,
        final int villageY
    ) {
        return readAtWater(centerX, centerZ, wallRadius, ground, taken, Integer.valueOf(villageY));
    }

    private static WaterRead readAtWater(
        final int centerX, final int centerZ, final double wallRadius, final Map<Long, Ground> ground, final List<Site> taken,
        final Integer villageY
    ) {
        final double far = wallRadius + MARGIN + Math.hypot(9, 9) / 2.0D + RING_DEPTH;
        final List<Judged> found = new ArrayList<>();
        final int[] ruled = new int[7];
        for (Map.Entry<Long, Ground> entry : ground.entrySet()) {
            if (entry.getValue().dry()) {
                continue;
            }
            final int wx = (int) (entry.getKey() >> 32);
            final int wz = (int) (long) entry.getKey();
            final int level = entry.getValue().groundY();
            for (VillagerFarmLayout.Size size : VillagerFarmLayout.Size.values()) {
                if (!size.inlet()) {
                    continue;
                }
                ruled[0]++;
                final int[] beside = VillagerFarmLayout.waterBeside(0, 0, size);
                final Site site = new Site(wx - beside[0], wz - beside[1], level, size);
                final double near = Math.hypot(Math.max(0, Math.max(site.minX() - centerX, centerX - site.minX() - 8)),
                    Math.max(0, Math.max(site.minZ() - centerZ, centerZ - site.minZ() - 8)));
                if (near < wallRadius + MARGIN || Math.hypot(site.minX() + 4.5D - centerX, site.minZ() + 4.5D - centerZ) > far) {
                    ruled[1]++;
                    continue;
                }
                final int cost = levelling(site, ground);
                if (cost < 0) {
                    ruled[1 - cost]++;
                } else if (taken.stream().anyMatch(site::overlaps)) {
                    ruled[5]++;
                } else if (villageY != null && Math.abs(level - villageY) > MAX_CLIMB) {
                    ruled[6]++;
                } else {
                    found.add(new Judged(site, cost, 1, 0, side(size), 4));
                }
            }
        }
        found.sort(java.util.Comparator.<Judged>comparingInt(place ->
                place.cost() + (villageY == null ? 0 : Math.abs(place.site().level() - villageY) * HEIGHT_COST))
            .thenComparingDouble(place -> Math.hypot(place.site().minX() + 4.5D - centerX, place.site().minZ() + 4.5D - centerZ))
            .thenComparingInt(place -> place.site().minX()).thenComparingInt(place -> place.site().minZ())
            .thenComparing(place -> place.site().size()));
        return new WaterRead(List.copyOf(found), ruled[0], ruled[1], ruled[2], ruled[3], ruled[4], ruled[5], ruled[6]);
    }

    /** @return the plots {@link #readAtWater} finds to fit */
    public static List<Judged> atWater(
        final int centerX, final int centerZ, final double wallRadius, final Map<Long, Ground> ground, final List<Site> taken
    ) {
        return readAtWater(centerX, centerZ, wallRadius, ground, taken).places();
    }

    /**
     * Judges the ground of one plot at water.
     *
     * @param site a plot at water
     * @param ground each read column's ground, keyed by {@link #cell}
     * @return the digging and filling its levelling takes; or -1 when a column of it is unread, -2 when one is wet or
     *     not of {@link #NATURAL} ground, -3 when one lies more than {@link #MAX_SINK} from its level, the first met
     */
    public static int levelling(final Site site, final Map<Long, Ground> ground) {
        int cost = 0;
        for (int dx = 0; dx < 9; dx++) {
            for (int dz = 0; dz < 9; dz++) {
                final Ground column = ground.get(cell(site.minX() + dx, site.minZ() + dz));
                if (column == null) {
                    return -1;
                }
                if (!column.dry() || !NATURAL.contains(column.block())) {
                    return -2;
                }
                if (Math.abs(column.groundY() - site.level()) > MAX_SINK) {
                    return -3;
                }
                cost += Math.abs(column.groundY() - site.level());
            }
        }
        return cost;
    }

    /** @return the edge a plot at water has its mouth in: {@code north} (lower z), {@code south}, {@code west} (lower x) or {@code east} */
    public static String side(final VillagerFarmLayout.Size size) {
        return size.name().substring("INLET_".length()).toLowerCase(java.util.Locale.ROOT);
    }

    /** How far from a plot's edge water is looked for, in blocks: the reach within which water keeps farmland moist. */
    public static final int WATER_REACH = 4;

    /**
     * A candidate plot as the ground reads, for an operator's listing of where plots could lie at water.
     *
     * @param site the plot it would be
     * @param cost the digging and filling its levelling takes, as {@link #choose} counts it
     * @param waterBlocks blocks from its edge to the nearest column with water on it, or -1 with none within {@link #WATER_REACH}
     * @param waterRise how far that water's surface lies above the plot's level, negative when below
     * @param waterSide the edge of the plot that water lies off, {@code north} (lower z), {@code south}, {@code west}
     *     (lower x) or {@code east}; empty with no water
     * @param waterAlong how far along that edge the water lies, counted from the plot's lowest corner
     */
    public record Judged(Site site, int cost, int waterBlocks, int waterRise, String waterSide, int waterAlong) {
    }

    /**
     * Judges every candidate {@link #choose} would accept, without choosing: usable ground, not overlapping a plot
     * taken, with its levelling cost and the nearest water beside it. A wet column's {@link Ground#groundY} is read
     * here as its water's surface.
     *
     * @param corners candidate corners from {@link #candidates}
     * @param size the plot's size
     * @param ground each read column's ground, keyed by {@link #cell}, out to {@link #WATER_REACH} beyond the plots
     * @param taken plots already laid out
     * @return the usable candidates, in the order given
     */
    public static List<Judged> judge(
        final List<int[]> corners, final VillagerFarmLayout.Size size, final Map<Long, Ground> ground, final List<Site> taken
    ) {
        final List<Judged> judged = new ArrayList<>();
        for (int[] corner : corners) {
            final Optional<Site> site = choose(List.<int[]>of(corner), size, ground, taken);
            if (site.isEmpty()) {
                continue;
            }
            int cost = 0;
            for (int dx = 0; dx < size.width(); dx++) {
                for (int dz = 0; dz < size.depth(); dz++) {
                    cost += Math.abs(ground.get(cell(corner[0] + dx, corner[1] + dz)).groundY() - site.orElseThrow().level());
                }
            }
            int nearest = -1;
            int rise = 0;
            String side = "";
            int along = 0;
            for (int dx = -WATER_REACH; dx < size.width() + WATER_REACH; dx++) {
                for (int dz = -WATER_REACH; dz < size.depth() + WATER_REACH; dz++) {
                    final Ground column = ground.get(cell(corner[0] + dx, corner[1] + dz));
                    if (column == null || column.dry()) {
                        continue;
                    }
                    final int away = Math.max(Math.max(-dx, dx - size.width() + 1), Math.max(-dz, dz - size.depth() + 1));
                    if (away >= 1 && (nearest < 0 || away < nearest)) {
                        nearest = away;
                        rise = column.groundY() - site.orElseThrow().level();
                        side = away == -dz ? "north" : away == dz - size.depth() + 1 ? "south" : away == -dx ? "west" : "east";
                        along = side.equals("north") || side.equals("south") ? dx : dz;
                    }
                }
            }
            judged.add(new Judged(site.orElseThrow(), cost, nearest, rise, side, along));
        }
        return List.copyOf(judged);
    }

    /** @return the map key of a column */
    public static long cell(final int x, final int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }
}
