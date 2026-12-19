package ai.epic.villagers.runtime;

import java.util.Collection;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.bukkit.World;

/**
 * Tells a hole whose walls cannot be anyone's building, where {@link VillagerPitExit}'s way out may break
 * sandstone, terracotta, cobblestone and snow blocks as well as natural ground (team-lead, 2026-11-15, on fbb58eb: with those kinds
 * kept out of every way out so that no resident is dug through a village's walls, a resident in a desert or badlands
 * hole walled in natural sandstone or terracotta was held there for good).
 *
 * <p>The bound ({@link #wild}): a hole is wild only when its body stands more than {@link #REACH_BLOCKS} beyond every
 * village's defended radius ({@link VillagerDefendedArea}), no piece of any village's plan
 * ({@code VillagerVillagePlans.piecesNear}) comes within {@link #REACH_BLOCKS} of it, and no fixture a building has
 * ({@link #fixture}: a door, a bed, a container, a work block, planks, glass, a slab or stair, a torch) is within
 * {@link #FIXTURE_BLOCKS} across of it, from two below its feet to the head room over the highest rim. A block that
 * cannot be read makes it no wild hole: nothing is broken on a guess. Inside a village's radius the narrow set stays,
 * whatever is near. Core's own provenance still refuses a block a player placed, wild or not.</p>
 *
 * <p>{@link #REACH_BLOCKS} is the farthest across a hole's way out goes: a rim beside the body and a stair up at most
 * {@link VillagerPitExit#RIM_BLOCKS} cut into it. Reads blocks through {@code VillagerQuarrySites.Ground} and the plan
 * boxes; changes nothing. Server-thread only, since it reads blocks.</p>
 */
final class VillagerWildWalls {
    /** Blocks across from the body a hole's way out may change, and the margin kept from a village and its plans. */
    static final int REACH_BLOCKS = 8;
    /** Blocks across from the body within which a building's fixture makes a hole no wild one. */
    static final int FIXTURE_BLOCKS = 4;
    /** What villages build walls of, which a wild hole's way out may break too, each by its exact key; snowy slopes have snow blocks. */
    static final Set<String> BUILT_KINDS = Stream.concat(Stream.of("minecraft:sandstone", "minecraft:red_sandstone",
            "minecraft:terracotta", "minecraft:cobblestone", "minecraft:snow_block"),
        Stream.of("white", "orange", "magenta", "light_blue", "yellow", "lime", "pink", "gray", "light_gray", "cyan", "purple",
            "blue", "brown", "green", "red", "black").map(colour -> "minecraft:" + colour + "_terracotta"))
        .collect(Collectors.toUnmodifiableSet());
    /** What a wild hole's way out may break: natural ground and the kinds villages build walls of. */
    static final Set<String> BROKEN_IN_A_WILD_HOLE = Stream.concat(VillagerPitExit.BROKEN_IN_A_HOLE.stream(), BUILT_KINDS.stream())
        .collect(Collectors.toUnmodifiableSet());

    /** Whether any piece of any village's plan in a world comes within a box. */
    @FunctionalInterface
    interface PlanBoxes {
        boolean near(UUID worldId, int minX, int minY, int minZ, int maxX, int maxY, int maxZ);
    }

    private final PlanBoxes plans;
    private final VillagerQuarrySites.Ground ground;

    /**
     * @param plans every village's plan pieces
     * @param ground the blocks, in loaded chunks only
     */
    VillagerWildWalls(final PlanBoxes plans, final VillagerQuarrySites.Ground ground) {
        this.plans = Objects.requireNonNull(plans, "plans");
        this.ground = Objects.requireNonNull(ground, "ground");
    }

    /**
     * @param world the body's world
     * @param x the body's block x
     * @param feet the body's feet y
     * @param z the body's block z
     * @param villages every village known now
     * @return true when the hole's walls cannot be anyone's building
     */
    boolean wild(final World world, final int x, final int feet, final int z, final Collection<VillagerResidentCapture.Village> villages) {
        for (VillagerResidentCapture.Village village : villages) {
            if (village.world().getUID().equals(world.getUID()) && Math.hypot(village.center().getX() - x, village.center().getZ() - z)
                <= village.defendedArea().radiusBlocks() + REACH_BLOCKS) {
                return false;
            }
        }
        final int top = feet + VillagerPitExit.RIM_BLOCKS + 1;
        if (this.plans.near(world.getUID(), x - REACH_BLOCKS, feet - 2, z - REACH_BLOCKS, x + REACH_BLOCKS, top, z + REACH_BLOCKS)) {
            return false;
        }
        for (int dx = -FIXTURE_BLOCKS; dx <= FIXTURE_BLOCKS; dx++) {
            for (int dz = -FIXTURE_BLOCKS; dz <= FIXTURE_BLOCKS; dz++) {
                for (int y = feet - 2; y <= top; y++) {
                    final Optional<String> block = this.ground.key(world, x + dx, y, z + dz);
                    if (block.isEmpty() || fixture(block.orElseThrow())) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /** Whether a block is something a building has and the wild has not. */
    static boolean fixture(final String block) {
        final String name = block.startsWith("minecraft:") ? block.substring("minecraft:".length()) : block;
        return name.endsWith("_door") || name.endsWith("_trapdoor") || name.endsWith("_bed") || name.endsWith("_sign")
            || name.endsWith("_planks") || name.endsWith("_slab") || name.endsWith("_stairs") || name.endsWith("_fence")
            || name.endsWith("_fence_gate") || name.endsWith("_wall") || name.endsWith("_bricks") || name.endsWith("_carpet")
            || name.endsWith("_wool") || name.endsWith("glass") || name.endsWith("glass_pane") || name.endsWith("torch")
            || name.endsWith("lantern") || name.endsWith("chest") || name.endsWith("shulker_box") || name.startsWith("potted_")
            || name.startsWith("smooth_") || name.startsWith("cut_") || name.startsWith("chiseled_") || name.startsWith("polished_")
            || Set.of("barrel", "furnace", "smoker", "blast_furnace", "crafting_table", "hopper", "ladder", "campfire", "bell",
                "composter", "lectern", "loom", "cartography_table", "fletching_table", "smithing_table", "grindstone",
                "stonecutter", "brewing_stand", "cauldron", "anvil", "flower_pot", "bookshelf", "jukebox", "note_block", "rail",
                "scaffolding", "dirt_path", "farmland", "hay_block", "iron_bars").contains(name);
    }
}
