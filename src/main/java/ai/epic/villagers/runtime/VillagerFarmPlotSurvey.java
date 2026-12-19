package ai.epic.villagers.runtime;

import io.papermc.paper.entity.poi.PoiSearchResult;
import io.papermc.paper.entity.poi.PoiType;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.Ageable;

/**
 * Finds a village's farmland and reads each field cell's crop through bounded Paper reads.
 *
 * <p>Fields are village facts, so Villagers reads them itself, as it reads its other village
 * features: Paper's POI index yields every farmer workstation (composter) within
 * {@link VillagerVillageFeatureSurvey#RADIUS_BLOCKS} of the village center, and the box
 * {@link #SCAN_HORIZONTAL} blocks around each composter horizontally and {@link #SCAN_VERTICAL}
 * vertically is scanned for farmland, and so is the top of every column within that radius (a field
 * without a composter beside it), at most {@link #MAX_CELLS} cells per village. A plain dirt
 * block with air above and farmland on at least {@link #MIN_FARMLAND_NEIGHBOURS} of its four
 * sides at the same height is a field cell too: farmland a mob or a player trampled, which a
 * farmer tills again. Only loaded chunks are read; nothing here loads a chunk. {@link #read}
 * then reports one cell's live state: whether it is still farmland or trampled soil to till,
 * which crop grows on it, and whether that crop is ripe. Server-thread only.</p>
 */
public final class VillagerFarmPlotSurvey {
    static final int SCAN_HORIZONTAL = 8;
    static final int SCAN_VERTICAL = 2;
    static final int MAX_CELLS = 256;
    static final int MIN_FARMLAND_NEIGHBOURS = 2;
    private static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    /** Farmer workstation discovery boundary, replaceable in tests. */
    @FunctionalInterface
    public interface ComposterFinder {
        List<Location> find(World world, Location center, int radius);
    }

    /** Field cell read boundary, replaceable in tests. */
    @FunctionalInterface
    public interface FieldReader {
        FieldState read(World world, VillagerFarmCell cell);
    }

    /**
     * One farmland cell's live state.
     *
     * @param farmland whether the cell is still farmland
     * @param open whether the block above is air, so a seed can be planted
     * @param crop the crop growing on the cell, if any
     * @param ripe whether that crop has reached its mature age
     * @param tillable whether the cell is trampled soil ({@link VillagerCropKind#TRAMPLED_SOIL})
     *     with air above, which a hoe turns back into farmland
     */
    public record FieldState(
        boolean farmland,
        boolean open,
        Optional<VillagerCropKind> crop,
        boolean ripe,
        boolean tillable
    ) {
        /** Normalizes the crop. */
        public FieldState {
            crop = crop == null ? Optional.empty() : crop;
        }

        /** A state that is not trampled soil. */
        public FieldState(
            final boolean farmland,
            final boolean open,
            final Optional<VillagerCropKind> crop,
            final boolean ripe
        ) {
            this(farmland, open, crop, ripe, false);
        }

        /** @return whether a farmer should harvest the cell */
        public boolean harvestable() {
            return this.farmland && this.crop.isPresent() && this.ripe;
        }

        /** @return whether a farmer could plant a seed on the cell */
        public boolean plantable() {
            return this.farmland && this.open;
        }
    }

    private final ComposterFinder composters;
    private final FieldReader reader;
    private final ComposterFinder surface;

    /** Creates the production survey over Paper's POI index, heightmap and live blocks. */
    public VillagerFarmPlotSurvey() {
        this(VillagerFarmPlotSurvey::composters, VillagerFarmPlotSurvey::readCell, VillagerFarmPlotSurvey::surfaceFarmland);
    }

    VillagerFarmPlotSurvey(final ComposterFinder composters, final FieldReader reader) {
        this(composters, reader, (world, center, radius) -> List.of());
    }

    VillagerFarmPlotSurvey(final ComposterFinder composters, final FieldReader reader, final ComposterFinder surface) {
        this.composters = java.util.Objects.requireNonNull(composters, "composters");
        this.reader = java.util.Objects.requireNonNull(reader, "reader");
        this.surface = java.util.Objects.requireNonNull(surface, "surface");
    }

    /**
     * Finds the field cells around a village's composters: farmland and trampled soil.
     *
     * @param world loaded world
     * @param center village center whose chunk must be loaded
     * @return field cells nearest the center first, at most {@link #MAX_CELLS}
     */
    public List<VillagerFarmCell> observe(final World world, final Location center) {
        if (world == null || center == null
            || !world.isChunkLoaded(center.getBlockX() >> 4, center.getBlockZ() >> 4)) {
            return List.of();
        }
        final Set<VillagerFarmCell> cells = new LinkedHashSet<>();
        for (Location composter : this.composters.find(world, center, VillagerVillageFeatureSurvey.RADIUS_BLOCKS)) {
            for (int dx = -SCAN_HORIZONTAL; dx <= SCAN_HORIZONTAL; dx++) {
                for (int dz = -SCAN_HORIZONTAL; dz <= SCAN_HORIZONTAL; dz++) {
                    final int x = composter.getBlockX() + dx;
                    final int z = composter.getBlockZ() + dz;
                    if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                        continue;
                    }
                    for (int dy = -SCAN_VERTICAL; dy <= SCAN_VERTICAL; dy++) {
                        final int y = composter.getBlockY() + dy;
                        final Material type = world.getBlockAt(x, y, z).getType();
                        if (type == Material.FARMLAND || type == Material.DIRT && trampled(world, x, y, z)) {
                            cells.add(new VillagerFarmCell(world.getUID(), x, y, z));
                        }
                    }
                }
            }
        }
        // A field with no composter beside it (live 2026-10-27: ripe wheat 20 blocks from the nearest one).
        for (Location farmland : this.surface.find(world, center, VillagerVillageFeatureSurvey.RADIUS_BLOCKS)) {
            cells.add(new VillagerFarmCell(world.getUID(), farmland.getBlockX(), farmland.getBlockY(), farmland.getBlockZ()));
        }
        return cells.stream()
            .sorted(Comparator.comparingDouble(cell -> cell.horizontalDistanceSquared(center.getX(), center.getZ())))
            .limit(MAX_CELLS)
            .toList();
    }

    /**
     * Reads one cell's live state.
     *
     * @param world loaded world holding the cell
     * @param cell farmland cell
     * @return the cell's state; an unloaded cell reads as no longer farmland
     */
    public FieldState read(final World world, final VillagerFarmCell cell) {
        if (world == null || !world.isChunkLoaded(cell.x() >> 4, cell.z() >> 4)) {
            return new FieldState(false, false, Optional.empty(), false);
        }
        return this.reader.read(world, cell);
    }

    /** Whether a dirt block is a trampled field cell: air above, farmland on enough sides. */
    private static boolean trampled(final World world, final int x, final int y, final int z) {
        if (world.getBlockAt(x, y + 1, z).getType() != Material.AIR) {
            return false;
        }
        int farmland = 0;
        for (int[] side : SIDES) {
            if (world.isChunkLoaded((x + side[0]) >> 4, (z + side[1]) >> 4)
                && world.getBlockAt(x + side[0], y, z + side[1]).getType() == Material.FARMLAND) {
                farmland++;
            }
        }
        return farmland >= MIN_FARMLAND_NEIGHBOURS;
    }

    /** Farmland at the top of a column (crops do not block motion), in loaded chunks within the radius. */
    private static List<Location> surfaceFarmland(final World world, final Location center, final int radius) {
        final List<Location> found = new ArrayList<>();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                final int x = center.getBlockX() + dx;
                final int z = center.getBlockZ() + dz;
                if (dx * dx + dz * dz > radius * radius || !world.isChunkLoaded(x >> 4, z >> 4)) {
                    continue;
                }
                final int y = world.getHighestBlockYAt(x, z, org.bukkit.HeightMap.MOTION_BLOCKING);
                if (world.getBlockAt(x, y, z).getType() == Material.FARMLAND) {
                    found.add(new Location(world, x, y, z));
                }
            }
        }
        return found;
    }

    private static List<Location> composters(final World world, final Location center, final int radius) {
        final List<Location> found = new ArrayList<>();
        for (PoiSearchResult point : world.locateAllPoiInRange(
            center,
            type -> "minecraft:farmer".equals(type.getKey().toString()),
            radius,
            PoiType.Occupancy.ANY
        )) {
            if (point != null && point.location() != null) {
                found.add(point.location());
            }
        }
        return found;
    }

    static FieldState readCell(final World world, final VillagerFarmCell cell) {
        final Material type = world.getBlockAt(cell.x(), cell.y(), cell.z()).getType();
        final boolean farmland = type == Material.FARMLAND;
        final Block above = world.getBlockAt(cell.x(), cell.y() + 1, cell.z());
        final Optional<VillagerCropKind> crop = switch (above.getType()) {
            case WHEAT -> Optional.of(VillagerCropKind.WHEAT);
            case CARROTS -> Optional.of(VillagerCropKind.CARROTS);
            case POTATOES -> Optional.of(VillagerCropKind.POTATOES);
            case BEETROOTS -> Optional.of(VillagerCropKind.BEETROOTS);
            default -> Optional.empty();
        };
        final boolean ripe = crop.isPresent() && above.getBlockData() instanceof Ageable ageable
            && ageable.getAge() >= ageable.getMaximumAge();
        final boolean open = above.getType() == Material.AIR;
        return new FieldState(farmland, open, crop, ripe, type == Material.DIRT && open);
    }
}
