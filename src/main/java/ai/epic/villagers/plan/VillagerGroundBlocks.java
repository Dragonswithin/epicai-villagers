package ai.epic.villagers.plan;

import java.util.Optional;
import java.util.Set;
import java.util.function.IntSupplier;

/**
 * What a village puts back where an explosion emptied a cell that no plan tracks (
 * villagers were not repairing damage to the ground).
 *
 * <p>{@link #mendAs} gives the block data a mend places for the block that stood there: plain dirt
 * for ground that only grows from dirt or is made from it (grass, podzol, mycelium, a dirt path,
 * farmland, rooted dirt), as a player fills a crater, and otherwise the block itself when it is
 * natural ground ({@link #NATURAL}: dirt, stone, sand, gravel, clay, terracotta and their kin) and
 * {@link VillagerRepairItems#item} knows an item that places it; anything a person builds with is
 * not mended. Stone is put back as stone, which a smelter makes from cobblestone; where a village
 * has nobody who smelts, cobblestone stands in ({@link #standIn}). Which blocks an explosion's record keeps at all (full cubes, no
 * containers) is the listener's choice, {@code VillagerExplosionDamage}.</p>
 *
 * <p>A spent dirt pit is filled through the same record ("Whatever fill they have and
 * dirt on top"): its top layer is kept as dirt and each cell below as {@link #FILL}, which names no
 * block of its own and is placed as whichever of {@link #FILL_BLOCKS} the village then has to spare,
 * or as dirt above its storage cap. Only these materials require a surplus lookup.</p>
 *
 * <p>{@link #fullGround} names the ground that shuts the side of an emptied cell it stands against, so a repair can
 * tell a cell closed in on every side, which nothing can be placed into.</p>
 */
public final class VillagerGroundBlocks {
    /** Ground a mend puts back as dirt. */
    static final Set<String> AS_DIRT = Set.of(
        "minecraft:grass_block", "minecraft:podzol", "minecraft:mycelium", "minecraft:dirt_path", "minecraft:farmland",
        "minecraft:rooted_dirt"
    );
    private static final String DIRT = "minecraft:dirt";
    /**
     * Natural ground a mend puts back as itself. Only these and {@link #AS_DIRT} are kept from an
     * explosion outside the plan: planks, bricks, glass, cut stone and whatever else a person builds
     * with are left out, so a player who blows up part of a build does not find it rebuilt (the maintainer's
     * rule of 2026-10-23, through Minds 2026-11-11).
     */
    static final Set<String> NATURAL = Set.of(
        "minecraft:dirt", "minecraft:coarse_dirt", "minecraft:mud", "minecraft:clay", "minecraft:gravel", "minecraft:sand",
        "minecraft:red_sand", "minecraft:sandstone", "minecraft:red_sandstone", "minecraft:stone", "minecraft:deepslate",
        "minecraft:granite", "minecraft:diorite", "minecraft:andesite", "minecraft:tuff", "minecraft:calcite",
        "minecraft:terracotta", "minecraft:white_terracotta", "minecraft:orange_terracotta", "minecraft:yellow_terracotta",
        "minecraft:brown_terracotta", "minecraft:red_terracotta", "minecraft:light_gray_terracotta", "minecraft:snow_block",
        "minecraft:packed_ice", "minecraft:moss_block"
    );
    /** Stone a smelter makes, and the block that stands in for it where a village has nobody who smelts. */
    static final java.util.Map<String, String> STAND_IN = java.util.Map.of(
        "minecraft:stone", "minecraft:cobblestone", "minecraft:deepslate", "minecraft:cobbled_deepslate"
    );

    /** What a cell is kept as when any spare plain block may fill it; no block has this key. */
    public static final String FILL = "epicai:fill";
    /**
     * Plain solid blocks a village fills a spent pit with below its top layer: stone and its kin,
     * sand and gravel. Dirt is left out, since the pit was dug for it, but for what lies over its cap ({@link #fill}).
     */
    public static final java.util.List<String> FILL_BLOCKS = java.util.List.of(
        "minecraft:cobblestone", "minecraft:cobbled_deepslate", "minecraft:stone", "minecraft:deepslate", "minecraft:granite",
        "minecraft:diorite", "minecraft:andesite", "minecraft:tuff", "minecraft:calcite", "minecraft:gravel", "minecraft:sand",
        "minecraft:red_sand", "minecraft:sandstone", "minecraft:red_sandstone"
    );

    /** Ground that is lower than a full cube, so it leaves a gap over the side of a cell beside it. */
    private static final Set<String> LOW = Set.of("minecraft:dirt_path", "minecraft:farmland", "minecraft:mud");

    /** How many of a fill block a village keeps back from a pit: one stack (Minds for the maintainer, 2026-11-12). */
    public static final int FILL_KEPT = 64;

    private VillagerGroundBlocks() {
    }

    /** Real supply available above the ordinary pit reserve or the configured storage cap. */
    public static int availableFill(final ai.epic.core.api.inventory.ItemKey item, final int count,
                                   final int overCap, final int kept) {
        return availableFill(item, count, () -> overCap, kept);
    }

    /** Reads the current grouped surplus only for dirt or a block that can fill a spent pit. */
    public static int availableFill(final ai.epic.core.api.inventory.ItemKey item, final int count,
                                   final IntSupplier overCap, final int kept) {
        if (DIRT.equals(item.value())) {
            return overCap.getAsInt();
        }
        return FILL_BLOCKS.contains(item.value()) ? Math.max(overCap.getAsInt(), Math.max(0, count - kept)) : 0;
    }

    /**
     * Picks what a village fills a {@link #FILL} cell with: of {@link #FILL_BLOCKS}, the one most
     * over its storage cap (what is over a cap is "used first to fill spent dirt
     * pits"), else the one the chests hold most of beyond what is kept back, else dirt while the chests hold more of
     * it than its cap (Minds, 2026-11-14, as director, from the maintainer's "Whatever fill they have and dirt on top": Hollowmead
     * held 157 dirt over a cap of 128 while its spent pit waited for fill). Dirt under its cap is never fill: the pit
     * was dug for it.
     *
     * @param held what the village's chests hold, by item
     * @param over how many of an item lie over its storage cap
     * @param kept how many of a fill block the village keeps back: {@link #FILL_KEPT}, or none while a pit is dug to
     *     fill its spent ones ({@code VillagerDirtPit#fillingFirst})
     * @return the block's key, or empty when the village has none to spare
     */
    public static Optional<String> fill(
        final java.util.Map<ai.epic.core.api.inventory.ItemKey, Integer> held,
        final java.util.function.ToIntFunction<ai.epic.core.api.inventory.ItemKey> over,
        final int kept
    ) {
        final java.util.Comparator<String> byOver = java.util.Comparator.comparingInt(
            block -> over.applyAsInt(new ai.epic.core.api.inventory.ItemKey(block)));
        final Optional<String> first = FILL_BLOCKS.stream()
            .filter(block -> over.applyAsInt(new ai.epic.core.api.inventory.ItemKey(block)) > 0).max(byOver);
        return first.or(() -> FILL_BLOCKS.stream()
            .filter(block -> held.getOrDefault(new ai.epic.core.api.inventory.ItemKey(block), 0) > kept)
            .max(java.util.Comparator.comparingInt(block -> held.getOrDefault(new ai.epic.core.api.inventory.ItemKey(block), 0))))
            .or(() -> over.applyAsInt(new ai.epic.core.api.inventory.ItemKey(DIRT)) > 0 ? Optional.of(DIRT) : Optional.empty());
    }

    /**
     * The block data a mend places for a block an explosion removed.
     *
     * @param blockData the block data that stood in the cell
     * @return dirt for grown or worked ground, the block itself otherwise, or empty when no item
     *     places it
     */
    public static Optional<String> mendAs(final String blockData) {
        if (AS_DIRT.contains(VillagerPlanBlocks.key(blockData))) {
            return Optional.of(DIRT);
        }
        if (!NATURAL.contains(VillagerPlanBlocks.key(blockData))) {
            return Optional.empty();
        }
        return VillagerRepairItems.item(blockData).map(item -> blockData);
    }

    /**
     * The block that stands in for one a village cannot make: cobblestone for stone and cobbled
     * deepslate for deepslate, where nobody smelts.
     *
     * @param blockData the block data a mend would place
     * @return the stand-in's block data, or empty when the block needs no smelter
     */
    public static Optional<String> standIn(final String blockData) {
        return Optional.ofNullable(STAND_IN.get(VillagerPlanBlocks.key(blockData)));
    }

    /**
     * Reports whether a block is full solid ground: one of the blocks a mend puts back or puts back as dirt
     * ({@link #NATURAL}, {@link #AS_DIRT}) or a stand-in for one, and a full cube. A cell with such a block on each of
     * its six sides is closed in: no body can stand against a side of it, so nothing can be placed there. Anything
     * else, a made block or one lower than a cube, is not counted, since its shape is not known here.
     *
     * @param blockData the block data now standing beside, over or under a cell
     * @return true for full natural ground
     */
    public static boolean fullGround(final String blockData) {
        final String key = VillagerPlanBlocks.key(blockData);
        return !LOW.contains(key) && (NATURAL.contains(key) || AS_DIRT.contains(key) || STAND_IN.containsValue(key));
    }

    /**
     * Reports whether a block is the stand-in for one a smelter makes.
     *
     * @param itemKey an item or block key
     * @return true for cobblestone and cobbled deepslate
     */
    public static boolean isStandIn(final String itemKey) {
        return STAND_IN.containsValue(itemKey);
    }

    /**
     * Reports whether a block is ground a mend puts back as dirt, which an explosion's record keeps
     * though it is no full cube (a path, farmland).
     *
     * @param blockData the block data that stood in the cell
     * @return true for grass, podzol, mycelium, a dirt path, farmland and rooted dirt
     */
    public static boolean asDirt(final String blockData) {
        return AS_DIRT.contains(VillagerPlanBlocks.key(blockData));
    }
}
