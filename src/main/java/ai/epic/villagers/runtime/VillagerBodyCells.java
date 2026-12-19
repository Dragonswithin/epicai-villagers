package ai.epic.villagers.runtime;

import java.util.Set;

/**
 * Which block a body's feet and head pass through, and which cell its feet are in, for the readers that judge from
 * block keys alone whether a resident stands in a hole or on a perch ({@link VillagerPitExit}, {@link VillagerPerch}).
 *
 * <p>Live 2026-11-14 (villagers-scout, with the test server' block read): Greenhollow's farmer Maya stood on dry farmland
 * among age-0 wheat at 188,127,157 and was read both as two deep in a hole and as on a one-place perch, every run;
 * each walk out it was sent on failed, and she was kept from her field meanwhile. Two faults made that reading: a
 * crop counted as a wall, and a body on farmland, whose top is a sixteenth below a full block, has its position's
 * block y in the farmland itself, so the cells round it at that height were all floor.</p>
 *
 * <p>{@link #passable} is a block a body walks through: air, low plants, crops, flowers, saplings, a carpet, a torch.
 * {@link #feetY} lifts the feet cell above a partial floor the body stands on ({@link #PARTIAL_FLOORS}, a slab, a stair). Pure; any
 * thread.</p>
 */
final class VillagerBodyCells {
    /** Plants and crops a body walks through, by exact key; saplings and carpets go by their suffix in {@link #passable}. */
    private static final Set<String> PASSABLE = Set.of(
        "minecraft:air", "minecraft:cave_air", "minecraft:void_air", "minecraft:short_grass", "minecraft:fern", "minecraft:tall_grass",
        "minecraft:large_fern", "minecraft:snow", "minecraft:torch", "minecraft:wall_torch", "minecraft:soul_torch",
        "minecraft:soul_wall_torch", "minecraft:wheat", "minecraft:carrots", "minecraft:potatoes", "minecraft:beetroots",
        "minecraft:pumpkin_stem", "minecraft:melon_stem", "minecraft:attached_pumpkin_stem", "minecraft:attached_melon_stem",
        "minecraft:dandelion", "minecraft:poppy", "minecraft:blue_orchid", "minecraft:allium", "minecraft:azure_bluet",
        "minecraft:red_tulip", "minecraft:orange_tulip", "minecraft:white_tulip", "minecraft:pink_tulip", "minecraft:oxeye_daisy",
        "minecraft:cornflower", "minecraft:lily_of_the_valley", "minecraft:torchflower", "minecraft:sunflower", "minecraft:lilac",
        "minecraft:rose_bush", "minecraft:peony", "minecraft:wildflowers", "minecraft:pink_petals", "minecraft:leaf_litter",
        "minecraft:dead_bush", "minecraft:short_dry_grass", "minecraft:tall_dry_grass", "minecraft:bush", "minecraft:firefly_bush",
        "minecraft:brown_mushroom", "minecraft:red_mushroom");
    /**
     * Blocks lower than a full cell that a body stands on, so that its position's block y lies inside them: farmland
     * and a path a sixteenth low, soul sand and mud an eighth. {@link #feetY} also takes any slab or stair by its
     * suffix: a body whose block y is in one stands on a bottom slab or a stair's lower step, half low.
     */
    static final Set<String> PARTIAL_FLOORS = Set.of("minecraft:farmland", "minecraft:dirt_path", "minecraft:soul_sand", "minecraft:mud");

    private VillagerBodyCells() {
    }

    /**
     * @param block a block's namespaced key
     * @return whether a body's feet or head pass through it
     */
    static boolean passable(final String block) {
        return PASSABLE.contains(block) || block.endsWith("_sapling") || block.endsWith("_carpet");
    }

    /**
     * @param blockY the block y of a body's position
     * @param atBlockY the key of the block at that y in the body's column
     * @return the cell its feet are in: one above a partial floor it stands on, else {@code blockY}
     */
    static int feetY(final int blockY, final String atBlockY) {
        return PARTIAL_FLOORS.contains(atBlockY) || atBlockY.endsWith("_slab") || atBlockY.endsWith("_stairs") ? blockY + 1 : blockY;
    }
}
