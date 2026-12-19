package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.farm.VillagerFarmSites;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;

/**
 * What a resident places for a player and where (Villagers API 3.9, {@code PLACE}; Minds as director, 2026-11-15, "build
 * small things", kept narrow). Pure.
 *
 * <p>What ({@link #most}): up to {@link VillagerRequestAction#MAX_PLACED} plain building blocks (planks, logs,
 * cobblestone, stone, stone bricks, bricks, slabs, fences), or one torch or lantern; nothing that would join the
 * village's features (a chest, barrel, crafting table, furnace or bed), close a way (a door), fall, flow, burn, explode
 * or spread. Where ({@link #cells}, {@link #judge}): the first on top of the block the player looked at, the rest in a
 * straight line from it the way the player faced; each cell air, or only what a placed block replaces in the game, on
 * solid ground ({@link #REPLACED}; never water, lava or fire, never on a path or a field's farmland), within twelve blocks of the village's height ({@link VillagerFarmSites#MAX_CLIMB}) and
 * {@link VillagerHireRule#HOME_RANGE_BLOCKS} of its centre, on no column the village keeps clear
 * ({@link VillagerKeepClear#ofGardens}), and beside no door.</p>
 */
final class VillagerPlaceRule {
    /** Refusal code of a block a resident does not place, or too many. */
    static final String NOT_PLACEABLE = "not_placeable";
    /** Refusal code of a cell beside a door. */
    static final String BESIDE_DOOR = "beside_door";
    /** End code of a placing done. */
    static final String PLACED = "placed";
    private static final Set<String> PLAIN = Set.of("minecraft:cobblestone", "minecraft:stone", "minecraft:stone_bricks", "minecraft:bricks");
    private static final Set<String> LIGHTS = Set.of("minecraft:torch", "minecraft:lantern");
    /**
     * What a placed block or a planted sapling or seed may take the place of: air, and the plants and the snow layer of the
     * game's {@code minecraft:replaceable} tag that grow wild (Minds, as director, 2026-11-15: with air alone almost no open
     * ground qualified; never a crop, a sapling or a flower, which someone may have planted, never a fluid or fire, and not
     * vines, glow lichen or leaf litter, which players set as decoration, villagers-review on 17efb8f).
     */
    static final Set<String> REPLACED = Set.of("minecraft:air", "minecraft:cave_air", "minecraft:short_grass", "minecraft:tall_grass",
        "minecraft:fern", "minecraft:large_fern", "minecraft:dead_bush", "minecraft:snow", "minecraft:short_dry_grass",
        "minecraft:tall_dry_grass", "minecraft:bush");
    /** How a refusal names what may be replaced. */
    static final String REPLACED_WORDS = "air or what a placed block replaces in the game (grass, a fern, a dead bush, a snow layer),"
        + " never a crop, a sapling or a flower";
    /** What a block is never placed on: nothing, a fluid, fire, a path or a field (minds-opus, 2026-11-15: paths and fields). */
    static final Set<String> NO_GROUND = Set.of("minecraft:air", "minecraft:cave_air", "minecraft:void_air", "minecraft:water",
        "minecraft:lava", "minecraft:fire", "minecraft:soul_fire", "minecraft:dirt_path", "minecraft:farmland");

    private VillagerPlaceRule() {
    }

    /**
     * The block a player looked at, and the way it faced.
     *
     * @param x block x
     * @param y block y
     * @param z block z
     * @param dx the facing's step across x, -1, 0 or 1
     * @param dz the facing's step across z, -1, 0 or 1
     */
    record Looked(int x, int y, int z, int dx, int dz) {
    }

    /** Reads a block's key where its chunk is loaded. */
    @FunctionalInterface
    interface KeyAt {
        Optional<String> at(int x, int y, int z);
    }

    /** @return how many of an item a resident places at once: 8 of a plain block, 1 light, 0 of anything else */
    static int most(final ItemKey item) {
        final String key = item.value();
        if (LIGHTS.contains(key)) {
            return 1;
        }
        return PLAIN.contains(key) || key.endsWith("_planks") || key.endsWith("_log") || key.endsWith("_slab") || key.endsWith("_fence")
            ? VillagerRequestAction.MAX_PLACED : 0;
    }

    /**
     * @param looked the block the player looked at and its facing
     * @param count how many are placed
     * @return the cells, the first on top of the block looked at and the rest along the facing
     */
    static List<int[]> cells(final Looked looked, final int count) {
        final List<int[]> cells = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            cells.add(new int[] {looked.x() + looked.dx() * index, looked.y() + 1, looked.z() + looked.dz() * index});
        }
        return List.copyOf(cells);
    }

    /**
     * Judges a placing.
     *
     * @param item the block
     * @param count how many
     * @param looked what the player looked at, or empty
     * @param keys block keys where loaded
     * @param villageX the village centre's x
     * @param villageY its height
     * @param villageZ its z
     * @param keptClear the columns the village keeps clear
     * @return the refusal, or empty when they may be placed
     */
    static Optional<VillagerRequestPolicy.Refusal> judge(
        final ItemKey item, final int count, final Optional<Looked> looked, final KeyAt keys, final double villageX, final double villageY,
        final double villageZ, final BiPredicate<Integer, Integer> keptClear
    ) {
        if (count < 1 || count > most(item)) {
            return refuse(ApiOutcome.INVALID, NOT_PLACEABLE, "A resident places up to " + Math.max(0, most(item)) + " of " + item.value() + ".");
        }
        if (looked.isEmpty()) {
            return refuse(ApiOutcome.NOT_FOUND, VillagerPlantRule.NO_PLACE, "The player looked at no block within reach.");
        }
        for (int[] cell : cells(looked.orElseThrow(), count)) {
            final Optional<String> here = keys.at(cell[0], cell[1], cell[2]);
            final Optional<String> below = keys.at(cell[0], cell[1] - 1, cell[2]);
            if (here.isPresent() && !REPLACED.contains(here.orElseThrow())) {
                return refuse(ApiOutcome.CONFLICT, VillagerPlantRule.PLACE_UNSUITABLE, "A block would take the place of " + here.orElseThrow()
                    + " at " + cell[0] + "," + cell[1] + "," + cell[2] + "; a resident places only into " + REPLACED_WORDS + ".");
            }
            if (here.isEmpty() || below.isEmpty() || NO_GROUND.contains(below.orElseThrow())) {
                return refuse(ApiOutcome.CONFLICT, VillagerPlantRule.PLACE_UNSUITABLE,
                    "A block would not stand on solid ground at " + cell[0] + "," + cell[1] + "," + cell[2] + ".");
            }
            if (Math.abs(cell[1] - villageY) > VillagerFarmSites.MAX_CLIMB
                || Math.hypot(cell[0] + 0.5D - villageX, cell[2] + 0.5D - villageZ) > VillagerHireRule.HOME_RANGE_BLOCKS) {
                return refuse(ApiOutcome.CONFLICT, VillagerPlantRule.PLACE_OUT_OF_REACH, "The place lies beyond the village's height band or range.");
            }
            if (keptClear.test(cell[0], cell[2])) {
                return refuse(ApiOutcome.CONFLICT, VillagerPlantRule.PLACE_KEPT_CLEAR, "The village keeps that place clear.");
            }
            for (int[] side : new int[][] {{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
                for (int rise = -1; rise <= 1; rise++) {
                    if (keys.at(cell[0] + side[0], cell[1] + rise, cell[2] + side[1]).filter(key -> key.endsWith("_door")).isPresent()) {
                        return refuse(ApiOutcome.CONFLICT, BESIDE_DOOR, "A block would stand beside a door.");
                    }
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<VillagerRequestPolicy.Refusal> refuse(final ApiOutcome outcome, final String code, final String message) {
        return Optional.of(new VillagerRequestPolicy.Refusal(outcome, code, message));
    }
}
