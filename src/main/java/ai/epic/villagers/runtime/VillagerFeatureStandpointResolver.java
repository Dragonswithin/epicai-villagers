package ai.epic.villagers.runtime;

import ai.epic.villagers.api.VillagerVillageFeatureKind;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;

/**
 * Resolves a loaded feature block to one approximate dry stand point beside it, a cell a body reaches on foot from the
 * ground beside the feature, or to none, when the feature is not roamed to.
 *
 * <p>The focus block must still be the feature kind it was observed as; the stand point is the nearest cell within three
 * blocks, searched ring by ring at the focus's own height and one above or below it (a step), whose feet and head cells
 * are passable and dry and whose support is solid and stands on the ground ({@link #grounded}): the support is natural
 * ground, or a built block whose column reaches natural ground, or stays solid, with no air and no fence, wall or gate
 * under it. So a stand point is never on a fence, wall or gate, whose top no body stands on; on a roof, awning, beam or
 * floating log, which has air under it; on a block resting on fences anywhere below, as a market stall's roof or a beam
 * laid across fences does; nor in a snow layer on a built block (core-opus, 2026-11-15: of the 02:06 watch's stalled walks,
 * roams went to a fence column's top, a stall's roof and floating logs; of the 04:57 watch's, eleven of nineteen went to the
 * snow on a stall roof held up by fences and to a log laid across fences, which the earlier rules passed; Minds, as
 * director, the same day: no cell, no stand point). Reads loaded blocks only and never loads a chunk. Server-thread only.
 * The stand point's height is where a body's feet rest: the support's collision top, so half a block down on a bottom
 * slab. Fishing uses the same grounded dry stance check to validate a bank, and a lost guest uses it to return above
 * a buried village slot.
 * A homestead focus is recognised by the vanilla {@code *_BED} material name rather than the bed tag so the resolver
 * stays usable without a running server.</p>
 */
public final class VillagerFeatureStandpointResolver implements
    VillagerVillageFeatureCatalog.StandpointResolver {
    private static final Set<Material> STORAGE = EnumSet.of(
        Material.CHEST,
        Material.TRAPPED_CHEST,
        Material.BARREL
    );
    private static final Set<Material> WORKSTATIONS = EnumSet.of(
        Material.BLAST_FURNACE,
        Material.SMOKER,
        Material.CARTOGRAPHY_TABLE,
        Material.BREWING_STAND,
        Material.CAULDRON,
        Material.COMPOSTER,
        Material.BARREL,
        Material.FLETCHING_TABLE,
        Material.LECTERN,
        Material.LOOM,
        Material.SMITHING_TABLE,
        Material.GRINDSTONE,
        Material.STONECUTTER,
        Material.CRAFTING_TABLE
    );
    /** Heights tried at every radius: the focus's own level, then a step up or down. */
    private static final List<List<Integer>> Y_OFFSET_GROUPS = List.of(List.of(0, 1, -1));
    /** How far below a built support its column is read for ground, a fence or air, in blocks. */
    static final int SUPPORT_SCAN_BLOCKS = 8;
    /** Blocks laid in the ground, which a body stands on as on the ground itself. */
    private static final Set<Material> LAID_IN_GROUND = EnumSet.of(Material.DIRT_PATH, Material.FARMLAND);

    /** {@inheritDoc} */
    @Override
    public Location resolve(
        final VillagerVillageFeatureKind kind,
        final World world,
        final int x,
        final int y,
        final int z
    ) {
        if (kind == null || world == null || !world.isChunkLoaded(x >> 4, z >> 4)) {
            return null;
        }
        final Block focus = world.getBlockAt(x, y, z);
        if (!validFocus(kind, focus.getType())) {
            return null;
        }
        for (List<Integer> group : Y_OFFSET_GROUPS) {
            for (int radius = 1; radius <= 3; radius++) {
                for (int yOffset : group) {
                    final Location stand = ring(world, focus, radius, yOffset);
                    if (stand != null) {
                        return stand;
                    }
                }
            }
        }
        return null;
    }

    /** The first stand point on the ring {@code radius} out from the focus, {@code yOffset} above it. */
    private static Location ring(final World world, final Block focus, final int radius, final int yOffset) {
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) {
                    continue;
                }
                final Location stand = standable(world, focus.getX() + dx, focus.getY() + yOffset, focus.getZ() + dz);
                if (stand != null) {
                    return stand;
                }
            }
        }
        return null;
    }

    /** Whether a loaded focus material still represents the recorded feature, independently of approach. */
    static boolean validFocus(
        final VillagerVillageFeatureKind kind,
        final Material material
    ) {
        return switch (kind) {
            case MEETING_WELL -> material == Material.BELL;
            case STORAGE -> STORAGE.contains(material);
            case WORKSTATION -> WORKSTATIONS.contains(material);
            case HOMESTEAD -> ai.epic.villagers.population.VillagerBedBlocks.isBed(material);
        };
    }

    /**
     * Checks a possible standing cell on the server thread.
     * @param world world to read
     * @param x feet block X
     * @param y feet block Y
     * @param z feet block Z
     * @return a grounded, dry stance, or null if the chunk is unloaded, support is unsuitable or headroom is blocked
     */
    public static Location standable(final World world, final int x, final int y, final int z) {
        if (y - SUPPORT_SCAN_BLOCKS - 2 <= world.getMinHeight() || y + 1 >= world.getMaxHeight()
            || !world.isChunkLoaded(x >> 4, z >> 4)) {
            return null;
        }
        final Block feet = world.getBlockAt(x, y, z);
        final Block head = world.getBlockAt(x, y + 1, z);
        final Block support = world.getBlockAt(x, y - 1, z);
        if (!feet.isPassable() || !head.isPassable()
            || feet.isLiquid() || head.isLiquid()
            || support.isPassable() || support.isLiquid() || VillagerDestinationFloors.forbidden(support.getType().getKey().toString())) {
            return null;
        }
        final boolean ground = ground(support.getType());
        if (feet.getType() == Material.SNOW && !ground) {
            // A snow layer on a built block: a roof, a stall or a deck, never the ground beside the feature.
            return null;
        }
        if (!ground && !grounded(world, x, y - 2, z)) {
            return null;
        }
        // The body stands on the support's collision top, not the feet cell's floor: half a block lower on a bottom slab
        // (live 2026-12-03 on the test server: stroll stops a block or half a block above any stance, over slabs and stairs, held
        // Core's planner searching to its limit for goals no body could meet within the arrival's 0.45 blocks).
        final double top = support.getCollisionShape().getBoundingBoxes().stream()
            .mapToDouble(org.bukkit.util.BoundingBox::getMaxY).max().orElse(1.0D);
        return new Location(world, x + 0.5D, y - 1 + Math.min(1.0D, top), z + 0.5D);
    }

    /**
     * Whether a built support's column, read down from {@code top}, stands on the ground: it reaches natural ground, or
     * stays solid for {@link #SUPPORT_SCAN_BLOCKS}, with no air, liquid or plant (a roof, awning, beam or floating log) and
     * no fence, wall or gate (a stall's roof, a beam across fences) before that.
     */
    private static boolean grounded(final World world, final int x, final int top, final int z) {
        for (int y = top; y > top - SUPPORT_SCAN_BLOCKS; y--) {
            final Block below = world.getBlockAt(x, y, z);
            final Material material = below.getType();
            if (below.isPassable() || below.isLiquid() || VillagerDestinationFloors.forbidden(material.getKey().toString())) {
                return false;
            }
            if (ground(material)) {
                return true;
            }
        }
        return true;
    }

    /** Whether a block not passable is the ground itself: natural soil, stone or sand, or a path or farmland laid in it; no log or leaves. */
    private static boolean ground(final Material material) {
        if (LAID_IN_GROUND.contains(material)) {
            return true;
        }
        final String key = "minecraft:" + material.name().toLowerCase(java.util.Locale.ROOT);
        // Read only for a block already found not passable, so the air and wild plants among natural blocks never reach here.
        return ai.epic.villagers.mining.VillagerDirtPitLayout.natural(key) && !key.endsWith("_log") && !key.endsWith("_leaves");
    }
}
