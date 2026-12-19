package ai.epic.villagers.runtime;

import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import io.papermc.paper.entity.poi.PoiSearchResult;
import io.papermc.paper.entity.poi.PoiType;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.BlockState;

/**
 * Finds village feature blocks around a village center through bounded Paper reads.
 *
 * <p>Village features are village facts rather than actor facts, so Villagers reads them
 * itself: the POI index yields the bell and every profession workstation (barrels count as
 * storage), loaded-chunk tile entities yield chests, and the resident roster yields each
 * homestead bed. A feature counts within {@link #RADIUS_BLOCKS} across and
 * {@link #VERTICAL_BLOCKS} up or down of the center. Only loaded chunks contribute; nothing here loads a chunk, and the POI query
 * is index-backed rather than a block scan. Server-thread only.</p>
 */
public final class VillagerVillageFeatureSurvey {
    static final int RADIUS_BLOCKS = 96;
    /**
     * Blocks above or below the village center a feature may lie and still count: a chest in a
     * dungeon, mineshaft or ancient city under a village is no storehouse its residents can reach.
     */
    static final int VERTICAL_BLOCKS = 24;
    private static final Set<Material> CHESTS = Set.of(Material.CHEST, Material.TRAPPED_CHEST);
    /** POI type keys Villagers reads, by {@code PoiType.getKey()} text so no registry is touched. */
    private static final Map<String, VillagerVillageFeatureKind> POI_KINDS = Map.ofEntries(
        Map.entry("minecraft:meeting", VillagerVillageFeatureKind.MEETING_WELL),
        Map.entry("minecraft:fisherman", VillagerVillageFeatureKind.STORAGE),
        Map.entry("minecraft:armorer", VillagerVillageFeatureKind.WORKSTATION),
        Map.entry("minecraft:butcher", VillagerVillageFeatureKind.WORKSTATION),
        Map.entry("minecraft:cartographer", VillagerVillageFeatureKind.WORKSTATION),
        Map.entry("minecraft:cleric", VillagerVillageFeatureKind.WORKSTATION),
        Map.entry("minecraft:farmer", VillagerVillageFeatureKind.WORKSTATION),
        Map.entry("minecraft:fletcher", VillagerVillageFeatureKind.WORKSTATION),
        Map.entry("minecraft:leatherworker", VillagerVillageFeatureKind.WORKSTATION),
        Map.entry("minecraft:librarian", VillagerVillageFeatureKind.WORKSTATION),
        Map.entry("minecraft:mason", VillagerVillageFeatureKind.WORKSTATION),
        Map.entry("minecraft:shepherd", VillagerVillageFeatureKind.WORKSTATION),
        Map.entry("minecraft:toolsmith", VillagerVillageFeatureKind.WORKSTATION),
        Map.entry("minecraft:weaponsmith", VillagerVillageFeatureKind.WORKSTATION)
    );

    /** POI index query boundary, replaceable in tests. */
    @FunctionalInterface
    public interface PoiFinder {
        List<PoiSearchResult> find(World world, Location origin, int radius);
    }

    /** Loaded-chunk chest discovery boundary, replaceable in tests. */
    @FunctionalInterface
    public interface ChestFinder {
        List<Location> find(World world, int chunkX, int chunkZ);
    }

    private final PoiFinder poiFinder;
    private final ChestFinder chestFinder;

    /** Creates the production survey over Paper's POI index and loaded chunks. */
    public VillagerVillageFeatureSurvey() {
        this(
            (world, origin, radius) -> world.locateAllPoiInRange(
                origin,
                type -> POI_KINDS.containsKey(type.getKey().toString()),
                radius,
                PoiType.Occupancy.ANY
            ),
            VillagerVillageFeatureSurvey::loadedChests
        );
    }

    VillagerVillageFeatureSurvey(final PoiFinder poiFinder, final ChestFinder chestFinder) {
        this.poiFinder = java.util.Objects.requireNonNull(poiFinder, "poiFinder");
        this.chestFinder = java.util.Objects.requireNonNull(chestFinder, "chestFinder");
    }

    /**
     * Observes the features around one village.
     *
     * @param world loaded world
     * @param center village center whose chunk must be loaded
     * @param homesteads resident bed owner keys contributing homestead features
     * @return sightings within the radius; empty when the center is not loaded
     */
    public List<VillagerFeatureSighting> observe(
        final World world,
        final Location center,
        final Collection<VillageBedOwnerKey> homesteads
    ) {
        if (world == null || center == null || center.getWorld() == null
            || !world.getUID().equals(center.getWorld().getUID())
            || !world.isChunkLoaded(center.getBlockX() >> 4, center.getBlockZ() >> 4)) {
            return List.of();
        }
        final List<VillagerFeatureSighting> sightings = new ArrayList<>();
        for (PoiSearchResult point : this.poiFinder.find(world, center, RADIUS_BLOCKS)) {
            final VillagerVillageFeatureKind kind = point == null || point.poiType() == null
                ? null
                : POI_KINDS.get(point.poiType().getKey().toString());
            final Location location = point == null ? null : point.location();
            if (kind == null || location == null || !inRange(location, center)) {
                continue;
            }
            sightings.add(sighting(kind, world, location));
        }
        final int chunkRadius = (RADIUS_BLOCKS >> 4) + 1;
        final int centerChunkX = center.getBlockX() >> 4;
        final int centerChunkZ = center.getBlockZ() >> 4;
        for (int dx = -chunkRadius; dx <= chunkRadius; dx++) {
            for (int dz = -chunkRadius; dz <= chunkRadius; dz++) {
                if (!world.isChunkLoaded(centerChunkX + dx, centerChunkZ + dz)) {
                    continue;
                }
                for (Location chest : this.chestFinder.find(
                    world, centerChunkX + dx, centerChunkZ + dz
                )) {
                    if (inRange(chest, center)) {
                        sightings.add(sighting(VillagerVillageFeatureKind.STORAGE, world, chest));
                    }
                }
            }
        }
        for (VillageBedOwnerKey homestead : homesteads) {
            if (homestead.worldUuid().equals(world.getUID())) {
                sightings.add(new VillagerFeatureSighting(
                    VillagerVillageFeatureKind.HOMESTEAD,
                    world.getUID(),
                    homestead.bedX(),
                    homestead.bedY(),
                    homestead.bedZ()
                ));
            }
        }
        return List.copyOf(sightings);
    }

    private static List<Location> loadedChests(
        final World world,
        final int chunkX,
        final int chunkZ
    ) {
        final Chunk chunk = world.getChunkAt(chunkX, chunkZ);
        final List<Location> chests = new ArrayList<>();
        for (BlockState state : chunk.getTileEntities(
            block -> CHESTS.contains(block.getType()),
            false
        )) {
            chests.add(state.getLocation());
        }
        return chests;
    }

    private static VillagerFeatureSighting sighting(
        final VillagerVillageFeatureKind kind,
        final World world,
        final Location block
    ) {
        return new VillagerFeatureSighting(
            kind, world.getUID(), block.getBlockX(), block.getBlockY(), block.getBlockZ()
        );
    }

    private static boolean inRange(final Location block, final Location center) {
        final double dx = block.getX() - center.getX();
        final double dz = block.getZ() - center.getZ();
        return dx * dx + dz * dz <= (double) RADIUS_BLOCKS * RADIUS_BLOCKS
            && Math.abs(block.getBlockY() - center.getBlockY()) <= VERTICAL_BLOCKS;
    }
}
