package ai.epic.villagers.runtime;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Finds the points along a village's streets that its guards patrol (patrols stay
 * loosely around the path blocks of each village type, outside, never in the buildings).
 *
 * <p>Every {@link #STEP}th column within {@link #RADIUS_BLOCKS} of the village center, in loaded
 * chunks only, is read at its top ({@code MOTION_BLOCKING_NO_LEAVES}); a street cell is a
 * {@link #STREET_BLOCKS} block there with solid blocks under it, so a desert roof over an open room
 * is not a street. Street cells are taken nearest the center first, each at least {@link #SPACING}
 * blocks from those already taken, at most {@link #MAX_POINTS}; the stand point is the cell above.
 * A village's points are read again after {@link #REFRESH_TICKS}. {@link Reader} is the world
 * boundary. Server-thread only.</p>
 */
public final class VillagerPathWaypoints {
    static final int RADIUS_BLOCKS = 48;
    static final int STEP = 2;
    static final int SPACING = 12;
    static final int MAX_POINTS = 16;
    static final long REFRESH_TICKS = 6_000L;
    /** The blocks village streets are made of: dirt paths, and smooth sandstone in the desert. */
    static final Set<String> STREET_BLOCKS = Set.of("minecraft:dirt_path", "minecraft:smooth_sandstone");

    /** Reads columns in loaded chunks, replaceable in tests. */
    public interface Reader {
        /**
         * Reads a column's street cell.
         *
         * @return the street cell's y, or {@code Integer.MIN_VALUE} when the column's top is no street or is unloaded
         */
        int streetY(World world, int x, int z);
    }

    private final Reader reader;
    private final Map<String, List<Location>> points = new HashMap<>();
    private final Map<String, Long> readTick = new HashMap<>();

    /** Creates the production reader over Paper's heightmap. */
    public VillagerPathWaypoints() {
        this(VillagerPathWaypoints::paperStreetY);
    }

    VillagerPathWaypoints(final Reader reader) {
        this.reader = Objects.requireNonNull(reader, "reader");
    }

    /**
     * Reports a village's patrol points along its streets.
     *
     * @param villageKey village cluster key
     * @param world the village's world
     * @param center the village center
     * @param currentTick server tick
     * @return stand points above street cells, nearest the center first; empty for a village without streets
     */
    public List<Location> points(final String villageKey, final World world, final Location center, final long currentTick) {
        final Long last = this.readTick.get(villageKey);
        if (last != null && currentTick >= last && currentTick < last + REFRESH_TICKS) {
            return this.points.get(villageKey);
        }
        this.points.put(villageKey, this.read(world, center));
        this.readTick.put(villageKey, currentTick);
        return this.points.get(villageKey);
    }

    /**
     * Reports a village's patrol points without keeping them: those last read, or, before any read,
     * what a read finds now. For an operator's look, which must change nothing.
     *
     * @param villageKey village cluster key
     * @param world the village's world
     * @param center the village center
     * @return stand points above street cells, nearest the center first
     */
    public List<Location> peek(final String villageKey, final World world, final Location center) {
        final List<Location> kept = this.points.get(villageKey);
        return kept != null ? kept : this.read(world, center);
    }

    private List<Location> read(final World world, final Location center) {
        final List<Location> street = new ArrayList<>();
        for (int dx = -RADIUS_BLOCKS; dx <= RADIUS_BLOCKS; dx += STEP) {
            for (int dz = -RADIUS_BLOCKS; dz <= RADIUS_BLOCKS; dz += STEP) {
                if (dx * dx + dz * dz > RADIUS_BLOCKS * RADIUS_BLOCKS) {
                    continue;
                }
                final int x = center.getBlockX() + dx;
                final int z = center.getBlockZ() + dz;
                final int y = this.reader.streetY(world, x, z);
                if (y != Integer.MIN_VALUE) {
                    street.add(new Location(world, x + 0.5D, y + 1, z + 0.5D));
                }
            }
        }
        street.sort(Comparator.comparingDouble(point -> horizontal(point, center)));
        final List<Location> chosen = new ArrayList<>();
        for (Location point : street) {
            if (chosen.size() < MAX_POINTS && chosen.stream().allMatch(taken -> horizontal(taken, point) >= SPACING * SPACING)) {
                chosen.add(point);
            }
        }
        return List.copyOf(chosen);
    }

    /** Forgets every village's points. */
    public void stop() {
        this.points.clear();
        this.readTick.clear();
    }

    private static double horizontal(final Location first, final Location second) {
        final double dx = first.getX() - second.getX();
        final double dz = first.getZ() - second.getZ();
        return dx * dx + dz * dz;
    }

    private static int paperStreetY(final World world, final int x, final int z) {
        if (!world.isChunkLoaded(x >> 4, z >> 4)) {
            return Integer.MIN_VALUE;
        }
        final int y = world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
        final String top = world.getBlockAt(x, y, z).getType().getKey().toString();
        return STREET_BLOCKS.contains(top) && world.getBlockAt(x, y - 1, z).getType().isSolid()
            && world.getBlockAt(x, y - 2, z).getType().isSolid() ? y : Integer.MIN_VALUE;
    }
}
