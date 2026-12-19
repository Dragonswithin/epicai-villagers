package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerResidentProfile;
import ai.epic.villagers.api.VillagerVillageDescription;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.role.VillagerRecipeBook;
import ai.epic.villagers.wall.VillagerWallPalette;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Builds the public village description (Villagers API 2.14, {@code VillagerVillageService.description}):
 * the plain facts Villagers holds about one village now, for a model to name it by.
 *
 * <p>Everything is read from what other owners already keep, in one pass and with no scan of its
 * own: the centre and extent from the latest {@link VillagerResidentCapture}; the nearest neighbour
 * from every village on record, loaded or not, an observed one by its observed centre and any other
 * by the middle of its recorded beds ({@link #recordedCentres}); the biome
 * and sea level from the centre's world ({@link Sources#biome}, {@link Sources#seaLevel}), the
 * village type from the wall palette that biome picks ({@link VillagerWallPalette#of}); residents
 * and professions from the roster's profiles the caller passes; bells, chests and workstations from
 * the {@link VillagerVillageFeatureCatalog} (a workstation's kind is its block, read only in a
 * loaded chunk); houses and buildings from the village plan's last check; the gather building,
 * field cells, quarry and planned wall from their owners; and what the village cannot make from the
 * rule {@link VillagerCrafting} orders by: a resident of a crafting role makes everything in the
 * {@link VillagerRecipeBook}, a stand-in only what is {@link VillagerCraftingRules#basic}. A village no
 * observed resident lives in is {@code NOT_FOUND village_not_found}. Server-thread only.</p>
 */
public final class VillagerVillageDescriptions {
    /** The crafting roles that make everything in the recipe book, a baker's bread aside. */
    static final List<String> FULL_CRAFTER_ROLES = VillagerCraftingRules.CRAFTER_ROLES.stream()
        .filter(role -> !VillagerCraftingRules.BAKER_ROLE.equals(role)).sorted().toList();
    /**
     * The things a village is asked about: those of them with a recipe that a stand-in crafter does
     * not make are what a village without a crafting role cannot make. This covers the saddle
     * and both copper and iron guard armour.
     */
    static final List<String> NOTABLE_ITEMS = List.of(
        "minecraft:bucket", "minecraft:iron_pickaxe", "minecraft:iron_axe", "minecraft:iron_hoe", "minecraft:iron_shovel",
        "minecraft:iron_sword", "minecraft:shield", "minecraft:bow", "minecraft:crossbow", "minecraft:iron_helmet",
        "minecraft:iron_chestplate", "minecraft:iron_leggings", "minecraft:iron_boots",
        "minecraft:copper_helmet", "minecraft:copper_chestplate", "minecraft:copper_leggings", "minecraft:copper_boots",
        "minecraft:saddle"
    );
    private static final String[] DIRECTIONS = {
        "north", "north-east", "east", "south-east", "south", "south-west", "west", "north-west"
    };

    /**
     * The middle of each recorded village's beds in one world, by village key: the mean of the bed
     * slots' block centres, a bed slot key being {@code world:x:y:z}.
     */
    static Map<String, double[]> recordedCentres(final List<VillagerResidentProfile> everyone, final String worldId) {
        final Map<String, double[]> sums = new TreeMap<>();
        for (VillagerResidentProfile profile : everyone) {
            final String[] parts = profile.bedSlotKey().split(":");
            if (parts.length != 4 || !parts[0].equals(worldId)) {
                continue;
            }
            try {
                final double[] sum = sums.computeIfAbsent(profile.villageKey(), ignored -> new double[3]);
                sum[0] += Integer.parseInt(parts[1]) + 0.5D;
                sum[1] += Integer.parseInt(parts[3]) + 0.5D;
                sum[2]++;
            } catch (NumberFormatException malformed) {
                // A bed slot key that is not a block position places nothing.
            }
        }
        final Map<String, double[]> centres = new TreeMap<>();
        sums.forEach((village, sum) -> {
            if (sum[2] > 0) {
                centres.put(village, new double[] {sum[0] / sum[2], sum[1] / sum[2]});
            }
        });
        return centres;
    }

    private static double flat(final Location from, final double[] to) {
        final double dx = to[0] - from.getX();
        final double dz = to[1] - from.getZ();
        return dx * dx + dz * dz;
    }

    private final Supplier<VillagerResidentCapture> capture;
    private final VillagerVillageFeatureCatalog catalog;
    private final Sources sources;

    /**
     * Creates the builder.
     *
     * @param capture the latest capture
     * @param catalog surveyed village features
     * @param sources what the other owners know of a village
     */
    public VillagerVillageDescriptions(
        final Supplier<VillagerResidentCapture> capture,
        final VillagerVillageFeatureCatalog catalog,
        final Sources sources
    ) {
        this.capture = Objects.requireNonNull(capture, "capture");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.sources = Objects.requireNonNull(sources, "sources");
    }

    /**
     * Describes one village.
     *
     * @param villageKey the village
     * @param residents every recorded resident of the village
     * @return the description, {@code UNAVAILABLE resident_capture_incomplete} before the first
     *     complete pass, or {@code NOT_FOUND village_not_found}
     */
    public ApiResult<VillagerVillageDescription> describe(final String villageKey, final List<VillagerResidentProfile> residents) {
        return this.describe(villageKey, residents, residents);
    }

    /**
     * Describes one village, with its nearest neighbour taken from every village on record.
     *
     * @param villageKey the village
     * @param residents every recorded resident of the village
     * @param everyone every recorded resident of every village, whose beds place the villages that
     *     are not loaded now
     * @return the description, {@code UNAVAILABLE resident_capture_incomplete} before the first
     *     complete pass, or {@code NOT_FOUND village_not_found}
     */
    public ApiResult<VillagerVillageDescription> describe(
        final String villageKey, final List<VillagerResidentProfile> residents, final List<VillagerResidentProfile> everyone
    ) {
        final VillagerResidentCapture current = this.capture.get();
        if (!current.complete()) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "resident_capture_incomplete",
                "Villagers has not completed a reconciliation pass against Core yet.");
        }
        final VillagerResidentCapture.Village village = current.villages().get(villageKey);
        if (village == null) {
            return ApiResult.failure(ApiOutcome.NOT_FOUND, "village_not_found", "No observed resident lives in that village.");
        }
        final World world = village.world();
        final Location center = village.center();
        final String biome = this.sources.biome().apply(village);
        final Map<String, Integer> workstations = new TreeMap<>();
        for (VillagerVillageFeatureCatalog.Feature feature : this.catalog.features(villageKey, VillagerVillageFeatureKind.WORKSTATION)) {
            if (feature.worldId().equals(world.getUID())) {
                this.sources.blocks().key(world, feature.x(), feature.y(), feature.z())
                    .ifPresent(key -> workstations.merge(key, 1, Integer::sum));
            }
        }
        final List<String> professions = residents.stream().map(VillagerResidentProfile::professionId).toList();
        // Every village on record is a neighbour, loaded or not (Minds, 2026-11-11: a resident knows the next village
        // is there whether or not anyone stands in it): an observed village by its observed centre, any other by the
        // middle of its recorded beds.
        final Map<String, double[]> centres = recordedCentres(everyone, world.getUID().toString());
        current.villages().values().stream().filter(other -> other.world().equals(world))
            .forEach(other -> centres.put(other.key(), new double[] {other.center().getX(), other.center().getZ()}));
        centres.remove(villageKey);
        final Optional<VillagerVillageDescription.Neighbour> nearest = centres.entrySet().stream()
            .min(Comparator.<Map.Entry<String, double[]>>comparingDouble(other -> flat(center, other.getValue()))
                .thenComparing(Map.Entry::getKey))
            .map(other -> new VillagerVillageDescription.Neighbour(
                other.getKey(), this.sources.names().apply(other.getKey()), Math.sqrt(flat(center, other.getValue())),
                direction(other.getValue()[0] - center.getX(), other.getValue()[1] - center.getZ())
            ));
        return ApiResult.success(new VillagerVillageDescription(
            villageKey,
            this.sources.names().apply(villageKey),
            biome,
            villageType(biome),
            center.getBlockY() - this.sources.seaLevel().applyAsInt(world),
            village.defendedArea().radiusBlocks(),
            residents.size(),
            professionCounts(professions),
            this.sources.houses().apply(villageKey),
            this.sources.buildings().apply(villageKey),
            this.count(villageKey, world, VillagerVillageFeatureKind.MEETING_WELL),
            this.sources.gatherBuilding().test(villageKey),
            this.count(villageKey, world, VillagerVillageFeatureKind.STORAGE),
            workstations,
            this.sources.fieldCells().applyAsInt(villageKey),
            this.sources.quarry().test(villageKey),
            this.sources.wallColumns().apply(villageKey),
            crafterRoles(professions),
            cannotMake(professions),
            nearest,
            residents.stream().map(VillagerResidentProfile::createdAtMillis).min(Long::compare).map(Instant::ofEpochMilli)
        ));
    }

    /**
     * Counts residents by profession.
     *
     * @param professions each resident's profession id
     * @return the count per profession, ordered by id
     */
    static Map<String, Integer> professionCounts(final List<String> professions) {
        final Map<String, Integer> counts = new TreeMap<>();
        professions.forEach(profession -> counts.merge(profession, 1, Integer::sum));
        return counts;
    }

    /**
     * Lists the crafting professions among a village's residents.
     *
     * @param professions each resident's profession id
     * @return the {@link VillagerCraftingRules#CRAFTER_ROLES} present, ordered
     */
    static List<String> crafterRoles(final List<String> professions) {
        return VillagerCraftingRules.CRAFTER_ROLES.stream().filter(professions::contains).sorted().toList();
    }

    /**
     * Lists what nobody in a village can make.
     *
     * @param professions each resident's profession id
     * @return nothing when a carpenter, blacksmith or stone mason lives there; otherwise the
     *     {@link #NOTABLE_ITEMS} that have a recipe and are not {@link VillagerCraftingRules#basic}, which
     *     is all a stand-in crafter makes
     */
    static List<String> cannotMake(final List<String> professions) {
        if (FULL_CRAFTER_ROLES.stream().anyMatch(professions::contains)) {
            return List.of();
        }
        return NOTABLE_ITEMS.stream()
            .filter(item -> VillagerRecipeBook.recipe(new ItemKey(item)).isPresent() && !VillagerCraftingRules.basic(new ItemKey(item)))
            .toList();
    }

    /**
     * Names the kind of village Villagers builds in a biome, by the wall palette the biome picks.
     *
     * @param biomeKey the biome at the village centre
     * @return {@code snowy}, {@code desert}, {@code savanna}, {@code taiga}, or {@code plains} for any other
     */
    static String villageType(final String biomeKey) {
        final VillagerWallPalette palette = VillagerWallPalette.of(biomeKey);
        return palette == VillagerWallPalette.SNOWY ? "snowy" : palette == VillagerWallPalette.DESERT ? "desert"
            : palette == VillagerWallPalette.SAVANNA ? "savanna" : palette == VillagerWallPalette.TAIGA ? "taiga" : "plains";
    }

    /**
     * Names one of eight compass directions for an offset.
     *
     * @param dx blocks east (positive X)
     * @param dz blocks south (positive Z)
     * @return the direction, north being toward negative Z
     */
    static String direction(final double dx, final double dz) {
        final double degrees = Math.toDegrees(Math.atan2(dx, -dz));
        return DIRECTIONS[Math.floorMod((int) Math.round(degrees / 45.0D), 8)];
    }

    private int count(final String villageKey, final World world, final VillagerVillageFeatureKind kind) {
        return (int) this.catalog.features(villageKey, kind).stream().filter(feature -> feature.worldId().equals(world.getUID())).count();
    }

    /** Reads a block's key, replaceable in tests. */
    @FunctionalInterface
    public interface BlockKeys {
        /**
         * Reads one block.
         *
         * @param world its world
         * @param x block X
         * @param y block Y
         * @param z block Z
         * @return the block's key such as {@code minecraft:smithing_table}, empty when its chunk is not loaded
         */
        Optional<String> key(World world, int x, int y, int z);
    }

    /**
     * What the other owners know of a village, each read when a description is asked for.
     *
     * @param biome the biome key at a village's centre
     * @param seaLevel a world's sea level
     * @param blocks reads a workstation's block
     * @param houses the tracked houses of a village's plan, empty until it was checked
     * @param buildings the pieces of a village's plan, empty until it was recorded
     * @param gatherBuilding whether a village has chosen a gather building
     * @param fieldCells a village's field cells
     * @param quarry whether a village has a quarry
     * @param wallColumns the columns of a village's planned wall, empty without one
     * @param names the name a consumer stored for a village, if any
     */
    public record Sources(
        Function<VillagerResidentCapture.Village, String> biome,
        ToIntFunction<World> seaLevel,
        BlockKeys blocks,
        Function<String, Optional<Integer>> houses,
        Function<String, Optional<Integer>> buildings,
        Predicate<String> gatherBuilding,
        ToIntFunction<String> fieldCells,
        Predicate<String> quarry,
        Function<String, Optional<Integer>> wallColumns,
        Function<String, Optional<String>> names
    ) {
        /** Validates every source. */
        public Sources {
            Objects.requireNonNull(biome, "biome");
            Objects.requireNonNull(seaLevel, "seaLevel");
            Objects.requireNonNull(blocks, "blocks");
            Objects.requireNonNull(houses, "houses");
            Objects.requireNonNull(buildings, "buildings");
            Objects.requireNonNull(gatherBuilding, "gatherBuilding");
            Objects.requireNonNull(fieldCells, "fieldCells");
            Objects.requireNonNull(quarry, "quarry");
            Objects.requireNonNull(wallColumns, "wallColumns");
            Objects.requireNonNull(names, "names");
        }
    }
}
