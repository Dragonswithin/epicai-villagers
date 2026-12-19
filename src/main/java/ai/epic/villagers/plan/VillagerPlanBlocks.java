package ai.epic.villagers.plan;

import java.util.Set;

/**
 * Which blocks of a village piece its plan records, and which of them a repair can put back today
 * (record the village's buildings and paths, lampposts, the well and bell, farm plots
 * and the like, and repair damage to them).
 *
 * <p>A plan records the blocks people built: {@link #recorded} leaves out air and fluids, fire, snow
 * and ice, plants, crops and farmland, leaves and vines (farmers and the seasons change them, not
 * damage), and natural ground (dirt, grass, stone, sand, gravel and the like, which only fill a
 * piece's box), so a piece's recorded blocks are its walls, floors, roofs, paths, posts and fittings.
 * {@link #gone} says a recorded block is missing now: its cell holds air, a fluid or fire.
 * {@link #placeableNow} says a repair places the cell itself: Core API 2.97 places a block in its
 * recorded state ({@code placedState}) and a door or bed as both its cells from the lower half or
 * foot, so only the upper half or head is left to that placement. Keys are Paper
 * {@code BlockData.getAsString()} strings, such as
 * {@code minecraft:oak_stairs[facing=east,half=bottom,shape=straight,waterlogged=false]}. Pure and
 * Bukkit-free.</p>
 */
public final class VillagerPlanBlocks {
    private static final Set<String> SKIPPED = Set.of(
        "minecraft:air", "minecraft:cave_air", "minecraft:void_air", "minecraft:water", "minecraft:lava",
        "minecraft:bubble_column", "minecraft:fire", "minecraft:soul_fire", "minecraft:snow", "minecraft:powder_snow",
        "minecraft:ice", "minecraft:light", "minecraft:farmland", "minecraft:vine", "minecraft:short_grass",
        "minecraft:tall_grass", "minecraft:fern", "minecraft:large_fern", "minecraft:dead_bush", "minecraft:dandelion",
        "minecraft:poppy", "minecraft:blue_orchid", "minecraft:allium", "minecraft:azure_bluet", "minecraft:oxeye_daisy",
        "minecraft:cornflower", "minecraft:lily_of_the_valley", "minecraft:sunflower", "minecraft:lilac",
        "minecraft:rose_bush", "minecraft:peony", "minecraft:torchflower", "minecraft:pink_petals",
        "minecraft:sweet_berry_bush", "minecraft:wheat", "minecraft:carrots", "minecraft:potatoes", "minecraft:beetroots",
        "minecraft:melon_stem", "minecraft:pumpkin_stem", "minecraft:attached_melon_stem", "minecraft:attached_pumpkin_stem",
        "minecraft:cactus", "minecraft:sugar_cane", "minecraft:bamboo", "minecraft:pumpkin", "minecraft:melon",
        "minecraft:dirt", "minecraft:grass_block", "minecraft:coarse_dirt", "minecraft:podzol", "minecraft:mycelium",
        "minecraft:rooted_dirt", "minecraft:mud", "minecraft:stone", "minecraft:deepslate", "minecraft:granite",
        "minecraft:diorite", "minecraft:andesite", "minecraft:tuff", "minecraft:calcite", "minecraft:sand",
        "minecraft:red_sand", "minecraft:gravel", "minecraft:clay", "minecraft:snow_block", "minecraft:bedrock",
        "minecraft:packed_ice", "minecraft:blue_ice", "minecraft:straw_bed", "minecraft:bush", "minecraft:firefly_bush",
        "minecraft:leaf_litter", "minecraft:wildflowers", "minecraft:short_dry_grass", "minecraft:tall_dry_grass",
        "minecraft:cactus_flower"
    );
    private static final Set<String> GONE = Set.of(
        "minecraft:air", "minecraft:cave_air", "minecraft:void_air", "minecraft:water", "minecraft:lava",
        "minecraft:fire", "minecraft:soul_fire"
    );

    /** A path block, which no item places: dirt made a path with a shovel. */
    public static final String DIRT_PATH = "minecraft:dirt_path";
    /** Ground a shovel turns into a path. */
    public static final Set<String> PATHABLE = Set.of("minecraft:dirt", "minecraft:grass_block", "minecraft:coarse_dirt");

    private VillagerPlanBlocks() {
    }

    /**
     * The block key of a block data string.
     *
     * @param blockData a {@code BlockData.getAsString()} string
     * @return its namespaced key, without states
     */
    public static String key(final String blockData) {
        final int states = blockData.indexOf('[');
        return states < 0 ? blockData : blockData.substring(0, states);
    }

    /**
     * Reports whether a plan records a block.
     *
     * @param blockData a block data string
     * @return false for air, fluids, fire, snow, plants, crops, leaves and natural ground
     */
    public static boolean recorded(final String blockData) {
        final String key = key(blockData);
        return !SKIPPED.contains(key) && !key.endsWith("_leaves") && !key.endsWith("_sapling") && !key.endsWith("_ore")
            && !key.endsWith("_tulip");
    }

    /**
     * Reports whether a recorded block is missing from its cell.
     *
     * @param current the cell's block data now
     * @return true for air, a fluid or fire
     */
    public static boolean gone(final String current) {
        return GONE.contains(key(current));
    }

    /**
     * Reports whether a recorded path is plain ground again, as a block set on it or a player's hoe
     * leaves it, which a shovel makes a path once more.
     *
     * @param recorded the recorded block data
     * @param current the block data now in the cell
     * @return true for a recorded dirt path that is now dirt, grass or coarse dirt
     */
    public static boolean unpathed(final String recorded, final String current) {
        return DIRT_PATH.equals(key(recorded)) && PATHABLE.contains(key(current));
    }

    /**
     * Reports whether a recorded block is missing from its cell.
     *
     * @param recorded the recorded block data
     * @param current the block data now in the cell
     * @return true when the cell is {@link #gone} or a path is {@link #unpathed}
     */
    public static boolean missing(final String recorded, final String current) {
        return gone(current) || unpathed(recorded, current);
    }

    /**
     * Reports whether a bed's head is recorded in a block.
     *
     * @param blockData a block data string
     * @return true for a bed's head half
     */
    public static boolean bedHead(final String blockData) {
        return ai.epic.villagers.population.VillagerBedBlocks.isBedKey(key(blockData)) && blockData.contains("part=head");
    }

    /**
     * Reports whether two block data strings are the same bed, whoever lies in it.
     *
     * @param recorded the recorded bed
     * @param current the block data now in its cell
     * @return true when they differ at most in {@code occupied} (Core marks a bed occupied while a
     *     body lies in it, as vanilla does)
     */
    public static boolean sameBed(final String recorded, final String current) {
        return withoutOccupied(recorded).equals(withoutOccupied(current));
    }

    private static String withoutOccupied(final String blockData) {
        return blockData.replaceAll("occupied=(true|false),?", "").replace(",]", "]");
    }

    /**
     * Reports whether a repair places a recorded cell itself.
     *
     * @param blockData the recorded block data
     * @return false for the upper half of a door or tall plant and the head of a bed, which Core
     *     places with their lower half or foot, and for potted plants, which take two items
     */
    public static boolean placeableNow(final String blockData) {
        final String key = key(blockData);
        return !blockData.contains("half=upper") && !(key.endsWith("_bed") && blockData.contains("part=head"))
            && !key.startsWith("minecraft:potted_");
    }
}
