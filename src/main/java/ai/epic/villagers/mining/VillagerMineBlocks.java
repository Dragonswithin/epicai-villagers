package ai.epic.villagers.mining;

import ai.epic.core.api.inventory.ItemKey;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * What a village miner may dig, what each block leaves to pick up, and the pickaxe it takes (the maintainer,
 * 2026-10-23: miners quarry dirt, stone and cobblestone and do not stop at stone, but mine copper,
 * coal and every other ore too).
 *
 * <p>{@link #kind} sorts a block key (miners "need to start collecting all block
 * types", so every natural block a dig meets is taken: mud and moss by hand, basalt, blackstone,
 * mossy cobblestone and the terracottas of the badlands with a pickaxe; packed ice and obsidian are
 * not, the one leaving nothing and the other needing a diamond pickaxe a stair would wait for):
 * {@link Kind#SOIL} digs by hand (dirt, grass, sand, gravel, clay), {@link Kind#STONE} and {@link Kind#ORE} need a pickaxe of at least {@link #tier} (wood 1,
 * stone 2, iron 3, as vanilla harvests them: coal with wood, copper, iron and lapis with stone,
 * gold, redstone, diamond and emerald with iron), {@link Kind#OPEN} is air the dig passes through,
 * and {@link Kind#STOP} is anything else, a block a miner must not take (a fluid, bedrock, a
 * player's chest, a building block, a cave's open edge is judged by the layout). {@link #drop} names
 * the item Core's natural break leaves for the miner to pick up. {@link #pickaxeTier} reads the best
 * pickaxe carried, and {@link #FILLS} the blocks a miner puts back as a missing stair tread. A cobweb ({@link #web}) is
 * none of these: a miner carrying a sword cuts one its dig uncovers for the string it drops (string by
 * "Gather it and trade"; Minds, as director, the same day: a miner cuts the webs its quarry uncovers). Pure
 * and Bukkit-free; keys are namespaced block and item keys.</p>
 */
public final class VillagerMineBlocks {
    /** A cobweb, which drops string only to a sword. */
    public static final String COBWEB = "minecraft:cobweb";
    /** What a cobweb cut with a sword leaves. */
    public static final String STRING = "minecraft:string";

    /**
     * @param blockKey a namespaced block key
     * @return whether it is a cobweb
     */
    public static boolean web(final String blockKey) {
        return COBWEB.equals(blockKey);
    }

    /** How a block is treated by the dig. */
    public enum Kind {
        /** Dug by hand. */
        SOIL,
        /** Dug with a pickaxe. */
        STONE,
        /** An ore, dug with a pickaxe of its tier and followed along its vein. */
        ORE,
        /** Air the dig passes through. */
        OPEN,
        /** Never dug. */
        STOP
    }

    private static final Set<String> FLUIDS = Set.of("minecraft:water", "minecraft:lava", "minecraft:bubble_column");
    private static final Set<String> OPEN = Set.of("minecraft:air", "minecraft:cave_air", "minecraft:short_grass",
        "minecraft:tall_grass", "minecraft:fern", "minecraft:large_fern", "minecraft:dead_bush", "minecraft:snow");
    private static final Map<String, String> SOIL = Map.ofEntries(
        Map.entry("minecraft:dirt", "minecraft:dirt"), Map.entry("minecraft:grass_block", "minecraft:dirt"),
        Map.entry("minecraft:coarse_dirt", "minecraft:coarse_dirt"), Map.entry("minecraft:podzol", "minecraft:dirt"),
        Map.entry("minecraft:rooted_dirt", "minecraft:rooted_dirt"), Map.entry("minecraft:mycelium", "minecraft:dirt"),
        Map.entry("minecraft:sand", "minecraft:sand"), Map.entry("minecraft:red_sand", "minecraft:red_sand"),
        Map.entry("minecraft:gravel", "minecraft:gravel"), Map.entry("minecraft:clay", "minecraft:clay_ball"),
        Map.entry("minecraft:snow_block", "minecraft:snowball"), Map.entry("minecraft:mud", "minecraft:mud"),
        Map.entry("minecraft:moss_block", "minecraft:moss_block")
    );
    private static final Map<String, String> STONE = Map.ofEntries(
        Map.entry("minecraft:stone", "minecraft:cobblestone"), Map.entry("minecraft:cobblestone", "minecraft:cobblestone"),
        Map.entry("minecraft:deepslate", "minecraft:cobbled_deepslate"),
        Map.entry("minecraft:granite", "minecraft:granite"), Map.entry("minecraft:diorite", "minecraft:diorite"),
        Map.entry("minecraft:andesite", "minecraft:andesite"), Map.entry("minecraft:tuff", "minecraft:tuff"),
        Map.entry("minecraft:calcite", "minecraft:calcite"), Map.entry("minecraft:sandstone", "minecraft:sandstone"),
        Map.entry("minecraft:red_sandstone", "minecraft:red_sandstone"), Map.entry("minecraft:dripstone_block", "minecraft:dripstone_block"),
        Map.entry("minecraft:basalt", "minecraft:basalt"), Map.entry("minecraft:smooth_basalt", "minecraft:smooth_basalt"),
        Map.entry("minecraft:blackstone", "minecraft:blackstone"), Map.entry("minecraft:mossy_cobblestone", "minecraft:mossy_cobblestone"),
        Map.entry("minecraft:terracotta", "minecraft:terracotta"), Map.entry("minecraft:white_terracotta", "minecraft:white_terracotta"),
        Map.entry("minecraft:orange_terracotta", "minecraft:orange_terracotta"),
        Map.entry("minecraft:yellow_terracotta", "minecraft:yellow_terracotta"),
        Map.entry("minecraft:brown_terracotta", "minecraft:brown_terracotta"), Map.entry("minecraft:red_terracotta", "minecraft:red_terracotta"),
        Map.entry("minecraft:light_gray_terracotta", "minecraft:light_gray_terracotta")
    );
    /**
     * Carried blocks a miner fills a missing stair tread with, in order of preference: full blocks
     * that do not fall, as sand and gravel would.
     */
    public static final List<ItemKey> FILLS = Stream.of(
        "minecraft:cobblestone", "minecraft:cobbled_deepslate", "minecraft:andesite", "minecraft:diorite",
        "minecraft:granite", "minecraft:tuff", "minecraft:calcite", "minecraft:sandstone", "minecraft:red_sandstone",
        "minecraft:dirt", "minecraft:coarse_dirt", "minecraft:rooted_dirt"
    ).map(ItemKey::new).toList();
    /** Each ore's drop and the tier it needs. */
    private static final Map<String, Ore> ORES = ores();

    private record Ore(String drop, int tier) {
    }

    private VillagerMineBlocks() {
    }

    /**
     * Sorts a block.
     *
     * @param blockKey a namespaced block key
     * @return how the dig treats it
     */
    public static Kind kind(final String blockKey) {
        if (OPEN.contains(blockKey)) {
            return Kind.OPEN;
        }
        if (SOIL.containsKey(blockKey)) {
            return Kind.SOIL;
        }
        if (STONE.containsKey(blockKey)) {
            return Kind.STONE;
        }
        return ORES.containsKey(blockKey) ? Kind.ORE : Kind.STOP;
    }

    /**
     * Reports whether a block is a thin cover lying on a block's top, which a miner breaks first: a
     * player's crosshair meets it before the block under it (Core's standpoint needs a clear line to
     * the target, live 2026-10-23 at the snowy quarry).
     *
     * @param blockKey a namespaced block key
     * @return true for snow layers, grass, ferns, dead bushes and carpets
     */
    public static boolean cover(final String blockKey) {
        return OPEN.contains(blockKey) && !"minecraft:air".equals(blockKey) && !"minecraft:cave_air".equals(blockKey)
            || blockKey.endsWith("_carpet");
    }

    /**
     * Reports whether a block is a fluid a dig must not open.
     *
     * @param blockKey a namespaced block key
     * @return true for water, lava and bubble columns
     */
    public static boolean fluid(final String blockKey) {
        return FLUIDS.contains(blockKey);
    }

    /**
     * The pickaxe tier a block takes.
     *
     * @param blockKey a namespaced block key
     * @return 0 for soil and open cells, 1 for stone, the ore's tier for an ore
     */
    public static int tier(final String blockKey) {
        final Ore ore = ORES.get(blockKey);
        if (ore != null) {
            return ore.tier();
        }
        return STONE.containsKey(blockKey) ? 1 : 0;
    }

    /**
     * The item a block leaves when broken.
     *
     * @param blockKey a namespaced block key
     * @return its drop, empty for an open cell or a block a miner never digs
     */
    public static Optional<ItemKey> drop(final String blockKey) {
        final String drop = SOIL.containsKey(blockKey) ? SOIL.get(blockKey)
            : STONE.containsKey(blockKey) ? STONE.get(blockKey)
            : ORES.containsKey(blockKey) ? ORES.get(blockKey).drop() : null;
        return Optional.ofNullable(drop).map(ItemKey::new);
    }

    /** @return every item a dig leaves, soil, stone and ore */
    public static Set<ItemKey> drops() {
        return java.util.stream.Stream.of(SOIL.values().stream(), STONE.values().stream(), ORES.values().stream().map(Ore::drop))
            .flatMap(stream -> stream)
            .map(ItemKey::new)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /** @return every item an ore leaves */
    public static Set<ItemKey> oreDrops() {
        return ORES.values().stream().map(Ore::drop).map(ItemKey::new).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /**
     * The best pickaxe tier among carried items.
     *
     * @param carried Core's aggregate counts
     * @return 0 without a pickaxe, 1 wood or gold, 2 stone or copper, 3 iron, 4 diamond or netherite
     */
    public static int pickaxeTier(final Map<ItemKey, Integer> carried) {
        int best = 0;
        for (Map.Entry<ItemKey, Integer> entry : carried.entrySet()) {
            if (entry.getValue() <= 0 || !entry.getKey().value().endsWith("_pickaxe")) {
                continue;
            }
            final String value = entry.getKey().value();
            final int tier = value.contains("netherite") || value.contains("diamond") ? 4
                : value.contains("iron") ? 3 : value.contains("stone") || value.contains("copper") ? 2 : 1;
            best = Math.max(best, tier);
        }
        return best;
    }

    private static Map<String, Ore> ores() {
        final Map<String, Ore> ores = new java.util.HashMap<>();
        for (String prefix : new String[] {"minecraft:", "minecraft:deepslate_"}) {
            ores.put(prefix + "coal_ore", new Ore("minecraft:coal", 1));
            ores.put(prefix + "copper_ore", new Ore("minecraft:raw_copper", 2));
            ores.put(prefix + "iron_ore", new Ore("minecraft:raw_iron", 2));
            ores.put(prefix + "lapis_ore", new Ore("minecraft:lapis_lazuli", 2));
            ores.put(prefix + "gold_ore", new Ore("minecraft:raw_gold", 3));
            ores.put(prefix + "redstone_ore", new Ore("minecraft:redstone", 3));
            ores.put(prefix + "diamond_ore", new Ore("minecraft:diamond", 3));
            ores.put(prefix + "emerald_ore", new Ore("minecraft:emerald", 3));
        }
        return Map.copyOf(ores);
    }
}
