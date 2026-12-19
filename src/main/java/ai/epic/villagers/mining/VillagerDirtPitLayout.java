package ai.epic.villagers.mining;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The shape of a village's dirt pit, and which blocks it may stand among ("each
 * village digs a small dirt pit outside its wall when its chests run short").
 *
 * <p>A pit is a square of {@link #SIDE} by {@link #SIDE} columns, {@link #DEPTH} layers deep, named
 * by its corner of lowest x and z and by the height of the ground's top block. It is dug a layer at
 * a time, each layer row by row from that corner. One side is stepped so that whatever falls in
 * walks out: layer {@code n} (0 at the top) leaves its first {@code n} rows of z standing, so the
 * second layer keeps one row as a step and the third keeps two, each step one block high. That
 * makes 25, 20 and 15 cells, {@link #size()} in all. A pit is topped by {@link #dirt}, or, where its village has
 * no dirt ground, by {@link #sand} (Minds, 2026-11-14, as director, under the maintainer's "Another plain block ... can gather
 * by hand": Sandwall held no frame block and no ground a dirt pit could stand on); {@link #drop} is what its own
 * ground leaves. {@link #natural} lists what may lie around a site: what open country holds and nothing a person
 * works or builds with. Pure and Bukkit-free.</p>
 */
public final class VillagerDirtPitLayout {
    /** Columns along each side of a pit. */
    public static final int SIDE = 5;
    /** Layers a pit is dug down. */
    public static final int DEPTH = 3;
    /** The item every dug cell leaves. */
    public static final String DROP = "minecraft:dirt";

    private static final Set<String> DIRT = Set.of(
        "minecraft:dirt", "minecraft:grass_block", "minecraft:coarse_dirt", "minecraft:podzol", "minecraft:mycelium",
        "minecraft:rooted_dirt"
    );
    private static final Set<String> SAND = Set.of("minecraft:sand", "minecraft:red_sand");
    private static final Set<String> NATURAL = Set.of(
        "minecraft:air", "minecraft:cave_air", "minecraft:void_air", "minecraft:mud", "minecraft:clay", "minecraft:gravel",
        "minecraft:sand", "minecraft:red_sand", "minecraft:sandstone", "minecraft:red_sandstone", "minecraft:stone",
        "minecraft:granite", "minecraft:diorite", "minecraft:andesite", "minecraft:deepslate", "minecraft:tuff",
        "minecraft:calcite", "minecraft:terracotta", "minecraft:snow", "minecraft:snow_block", "minecraft:moss_block",
        "minecraft:moss_carpet", "minecraft:short_grass", "minecraft:tall_grass", "minecraft:fern", "minecraft:large_fern",
        "minecraft:dead_bush", "minecraft:vine", "minecraft:dandelion", "minecraft:poppy", "minecraft:blue_orchid",
        "minecraft:allium", "minecraft:azure_bluet", "minecraft:oxeye_daisy", "minecraft:cornflower",
        "minecraft:lily_of_the_valley", "minecraft:sunflower", "minecraft:lilac", "minecraft:rose_bush", "minecraft:peony",
        "minecraft:sweet_berry_bush", "minecraft:brown_mushroom", "minecraft:red_mushroom", "minecraft:bush",
        "minecraft:firefly_bush", "minecraft:leaf_litter", "minecraft:wildflowers", "minecraft:pink_petals",
        "minecraft:pumpkin", "minecraft:melon", "minecraft:bee_nest", "minecraft:cactus", "minecraft:sugar_cane",
        // Desert growth (the test server, 2026-11-14: Sandwall's first sand-pit site was refused for short dry grass), and the
        // wild ground and growth of every other overworld biome a village stands in (Minds, as director, the same day).
        "minecraft:short_dry_grass", "minecraft:tall_dry_grass", "minecraft:cactus_flower", "minecraft:ice", "minecraft:blue_ice",
        "minecraft:powder_snow", "minecraft:suspicious_sand", "minecraft:suspicious_gravel", "minecraft:mangrove_roots",
        "minecraft:muddy_mangrove_roots", "minecraft:mangrove_propagule", "minecraft:bamboo", "minecraft:bamboo_sapling",
        "minecraft:cocoa", "minecraft:glow_lichen", "minecraft:azalea", "minecraft:flowering_azalea", "minecraft:big_dripleaf",
        "minecraft:big_dripleaf_stem", "minecraft:small_dripleaf", "minecraft:spore_blossom", "minecraft:hanging_roots",
        "minecraft:cave_vines", "minecraft:cave_vines_plant", "minecraft:pointed_dripstone", "minecraft:dripstone_block",
        "minecraft:brown_mushroom_block", "minecraft:red_mushroom_block", "minecraft:mushroom_stem", "minecraft:pale_moss_block",
        "minecraft:pale_moss_carpet", "minecraft:pale_hanging_moss", "minecraft:open_eyeblossom", "minecraft:closed_eyeblossom",
        "minecraft:lily_pad", "minecraft:seagrass", "minecraft:tall_seagrass", "minecraft:kelp", "minecraft:kelp_plant",
        "minecraft:sea_pickle", "minecraft:torchflower", "minecraft:smooth_basalt"
    );

    private VillagerDirtPitLayout() {
    }

    /**
     * One cell of a pit.
     *
     * @param x block x
     * @param y block y
     * @param z block z
     * @param layer 0 for the top layer
     */
    public record Cell(int x, int y, int z, int layer) {
    }

    /**
     * Lists a pit's cells in digging order.
     *
     * @param originX the corner's x, the lowest of the square
     * @param surfaceY the height of the ground's top block
     * @param originZ the corner's z, the lowest of the square
     * @return every cell, layer by layer from the top, rows of z then x, the stepped rows left out
     */
    public static List<Cell> cells(final int originX, final int surfaceY, final int originZ) {
        final List<Cell> cells = new ArrayList<>();
        for (int layer = 0; layer < DEPTH; layer++) {
            for (int dz = layer; dz < SIDE; dz++) {
                for (int dx = 0; dx < SIDE; dx++) {
                    cells.add(new Cell(originX + dx, surfaceY - layer, originZ + dz, layer));
                }
            }
        }
        return List.copyOf(cells);
    }

    /** @return how many cells a whole pit has */
    public static int size() {
        int cells = 0;
        for (int layer = 0; layer < DEPTH; layer++) {
            cells += SIDE * (SIDE - layer);
        }
        return cells;
    }

    /**
     * @param index a cell's index in digging order, 0 to {@link #size()}
     * @return the layer it lies in, {@link #DEPTH} for {@link #size()}
     */
    public static int layerOf(final int index) {
        int end = 0;
        for (int layer = 0; layer < DEPTH; layer++) {
            end += SIDE * (SIDE - layer);
            if (index < end) {
                return layer;
            }
        }
        return DEPTH;
    }

    /**
     * Reports whether a block lies in a pit's square, from below its floor to above its rim, so
     * nothing there is taken for damage to mend.
     *
     * @param originX the corner's x
     * @param surfaceY the height of the ground's top block
     * @param originZ the corner's z
     * @param x block x
     * @param y block y
     * @param z block z
     * @return true inside the square, from {@link #DEPTH} below the surface to 3 above it
     */
    public static boolean contains(final int originX, final int surfaceY, final int originZ, final int x, final int y, final int z) {
        return x >= originX && x < originX + SIDE && z >= originZ && z < originZ + SIDE && y >= surfaceY - DEPTH && y <= surfaceY + 3;
    }

    /**
     * @param blockKey a block key
     * @return whether a pit digs it: dirt, grass and their kin, all of which leave dirt
     */
    public static boolean dirt(final String blockKey) {
        return DIRT.contains(blockKey);
    }

    /**
     * @param blockKey a block key
     * @return whether a pit may be topped by it where its village has no dirt ground: sand or red sand
     */
    public static boolean sand(final String blockKey) {
        return SAND.contains(blockKey);
    }

    /**
     * @param top the block a pit was topped by when it was sited
     * @return what its own ground leaves when dug: dirt for the dirt kinds, else the block itself (sand, red sand)
     */
    public static String drop(final String top) {
        return DIRT.contains(top) ? DROP : top;
    }

    /**
     * Reports whether a block occurs in open country, so a site with it nearby is not beside
     * something a person made. Water is not among them (a pit stands on dry ground), nor is
     * anything worked: planks, cobblestone, bricks, glass, wool, torches, fences, doors, chests,
     * crops, rails, farmland, a path.
     *
     * @param blockKey a block key
     * @return true for air, soil, stone, sand, gravel, clay, snow, wild plants, leaves, logs and ores
     */
    public static boolean natural(final String blockKey) {
        return DIRT.contains(blockKey) || NATURAL.contains(blockKey) || blockKey.endsWith("_leaves") || blockKey.endsWith("_log")
            || blockKey.endsWith("_sapling") || blockKey.endsWith("_ore") || blockKey.endsWith("_tulip")
            || blockKey.endsWith("_terracotta") && !blockKey.contains("glazed");
    }
}
