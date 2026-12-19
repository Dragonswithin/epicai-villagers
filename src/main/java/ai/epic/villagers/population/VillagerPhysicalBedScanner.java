package ai.epic.villagers.population;

import io.papermc.paper.entity.poi.PoiSearchResult;
import io.papermc.paper.entity.poi.PoiType;
import io.papermc.paper.entity.poi.PoiTypes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.type.Bed;

/**
 * Reads loaded physical HOME POIs around a village center and canonicalizes each bed to its
 * head block. Uses Paper's POI index, so only loaded chunks contribute and nothing is loaded.
 *
 * <p>A village bed lies within {@link #MAXIMUM_DEPTH_BLOCKS} of the top block of its column
 * ({@link #nearSurface}): a village's houses stand on the surface, while a structure far below
 * it, such as the trial chamber under the test server's desert village, holds beds no villager walks to.
 * {@link VillagerReplacementCoordinator} applies the same rule before replacing anyone. A bed with no room over its head
 * ({@link #roomAbove}), as in a house worldgen half buried, is no home either: no body can lie in it.</p>
 */
final class VillagerPhysicalBedScanner {
    static final int SEARCH_RADIUS_BLOCKS = 96;
    /** Deepest a bed may lie below the top block of its column and still be a village home. */
    static final int MAXIMUM_DEPTH_BLOCKS = 24;

    /** POI index query boundary, replaceable in tests. */
    @FunctionalInterface
    interface PoiFinder {
        List<PoiSearchResult> find(World world, Location origin, int radius);
    }

    /** Bed-head canonicalization boundary, replaceable in tests. */
    @FunctionalInterface
    interface BedHeadResolver {
        Location resolve(Location location);
    }

    private final PoiFinder poiFinder;
    private final BedHeadResolver bedHeadResolver;

    VillagerPhysicalBedScanner() {
        this(
            (world, origin, radius) -> world.locateAllPoiInRange(
                origin,
                type -> PoiTypes.HOME.equals(type),
                radius,
                PoiType.Occupancy.ANY
            ),
            VillagerPhysicalBedScanner::canonicalBedHead
        );
    }

    VillagerPhysicalBedScanner(
        final PoiFinder poiFinder,
        final BedHeadResolver bedHeadResolver
    ) {
        this.poiFinder = java.util.Objects.requireNonNull(poiFinder, "poiFinder");
        this.bedHeadResolver = java.util.Objects.requireNonNull(
            bedHeadResolver,
            "bedHeadResolver"
        );
    }

    /**
     * Finds distinct loaded bed heads within the search radius, nearest first.
     *
     * @param world world to scan
     * @param villageCenter center whose chunk must be loaded
     * @return ordered bed head locations
     */
    List<Location> findBedHeads(final World world, final Location villageCenter) {
        if (world == null
            || villageCenter == null
            || villageCenter.getWorld() == null
            || !world.getUID().equals(villageCenter.getWorld().getUID())
            || !world.isChunkLoaded(
                villageCenter.getBlockX() >> 4,
                villageCenter.getBlockZ() >> 4
            )) {
            return List.of();
        }
        final Location origin = new Location(
            world,
            villageCenter.getX(),
            world.getHighestBlockYAt(
                villageCenter.getBlockX(),
                villageCenter.getBlockZ()
            ) + 1,
            villageCenter.getZ()
        );
        final Map<String, Location> unique = new LinkedHashMap<>();
        for (PoiSearchResult point : this.poiFinder.find(world, origin, SEARCH_RADIUS_BLOCKS)) {
            final Location poi = point == null ? null : point.location();
            if (poi == null
                || poi.getWorld() == null
                || !world.getUID().equals(poi.getWorld().getUID())
                || !world.isChunkLoaded(poi.getBlockX() >> 4, poi.getBlockZ() >> 4)) {
                continue;
            }
            final Location bed = this.bedHeadResolver.resolve(poi);
            if (bed == null
                || bed.getWorld() == null
                || horizontalDistanceSquared(bed, villageCenter)
                    > (double) SEARCH_RADIUS_BLOCKS * SEARCH_RADIUS_BLOCKS
                || !nearSurface(world, bed.getBlockX(), bed.getBlockY(), bed.getBlockZ())
                || !roomAbove(world, bed.getBlockX(), bed.getBlockY(), bed.getBlockZ())) {
                continue;
            }
            unique.putIfAbsent(bedSlotKey(bed), bed);
        }
        final List<Location> ordered = new ArrayList<>(unique.values());
        ordered.sort(Comparator
            .comparingDouble((Location bed) -> horizontalDistanceSquared(bed, villageCenter))
            .thenComparingInt(Location::getBlockX)
            .thenComparingInt(Location::getBlockY)
            .thenComparingInt(Location::getBlockZ));
        return List.copyOf(ordered);
    }

    /**
     * Whether a bed is close enough under the top block of its column to be a village home.
     *
     * @param world loaded world holding the bed, whose chunk is loaded
     * @param x bed block x
     * @param y bed block y
     * @param z bed block z
     * @return true when the bed lies at most {@link #MAXIMUM_DEPTH_BLOCKS} below that block
     */
    static boolean nearSurface(final World world, final int x, final int y, final int z) {
        return world.getHighestBlockYAt(x, z) - y <= MAXIMUM_DEPTH_BLOCKS;
    }

    /**
     * Whether a body can lie on a bed: the cell over its head is open (live 2026-11-15 on the new world: the taiga village's
     * miner Wesley was given a bed in a house whose lower room worldgen had filled with dirt; every walk to it failed as a
     * goal with no stance, and the door's earth, read as a barricade, was broken for nothing).
     *
     * @param world loaded world holding the bed, whose chunk is loaded
     * @param x bed head x
     * @param y bed head y
     * @param z bed head z
     * @return true when the block above the bed's head lets a body through
     */
    static boolean roomAbove(final World world, final int x, final int y, final int z) {
        return world.getBlockAt(x, y + 1, z).isPassable();
    }

    static Location canonicalBedHead(final Location location) {
        if (location == null || location.getWorld() == null) {
            return null;
        }
        final Block block = location.getWorld().getBlockAt(
            location.getBlockX(),
            location.getBlockY(),
            location.getBlockZ()
        );
        if (!(block.getBlockData() instanceof Bed bed)) {
            return null;
        }
        if (bed.getPart() == Bed.Part.HEAD) {
            return block.getLocation();
        }
        final BlockFace headDirection = bed.getFacing();
        final Block neighbor = block.getRelative(headDirection);
        if (neighbor.getType() == block.getType()
            && neighbor.getBlockData() instanceof Bed neighborBed
            && neighborBed.getPart() == Bed.Part.HEAD
            && neighborBed.getFacing() == headDirection) {
            return neighbor.getLocation();
        }
        return null;
    }

    static String bedSlotKey(final Location bed) {
        return bed.getWorld().getUID() + ":" + bed.getBlockX() + ":"
            + bed.getBlockY() + ":" + bed.getBlockZ();
    }

    private static double horizontalDistanceSquared(
        final Location left,
        final Location right
    ) {
        final double dx = left.getX() - right.getX();
        final double dz = left.getZ() - right.getZ();
        return dx * dx + dz * dz;
    }
}
