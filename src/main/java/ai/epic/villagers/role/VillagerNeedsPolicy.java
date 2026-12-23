package ai.epic.villagers.role;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Turns a resident's role and what it carries into its wishlist (a guard wants
 * a sword, a farmer a hoe, a miner a pickaxe, and every resident food).
 *
 * <p>Every resident needs {@link #FOOD_NEEDED} food items and wants up to {@link #FOOD_WANTED}.
 * A guard needs a sword and wants a shield, a ranged weapon with {@link #ARROWS_WANTED} arrows,
 * each piece of armour, and a light to hold on duty at night. A forester needs an axe (it fells bare-handed until a crafter makes one), a crop
 * farmer needs a hoe to till, a miner needs a pickaxe, and a shepherd or a weaver, who shear sheep
 * ({@link VillagerLivestockKind#shorn}), needs shears. Every resident but
 * a guard wants {@link #BARRICADE_BLOCKS_WANTED} full blocks to barricade the gather building's door
 * in a raid on Hard ({@code VillagerDoorBarricade}). Each wish
 * names its items preferred first: the stone version a village can make from its own stone, then
 * the wooden one, then the rest. A worker or guard whose only tool or sword of its kind is wooden
 * wants the stone one. A wish is listed only while the resident carries fewer than it wants. Pure and Bukkit-free: it reads Core's aggregate item counts, which include worn and held
 * items.</p>
 */
public final class VillagerNeedsPolicy {
    /** Food items every resident needs to carry. */
    public static final int FOOD_NEEDED = 4;
    /** Food items every resident wants to carry. */
    public static final int FOOD_WANTED = 16;
    /** Arrows a guard wants to carry. */
    public static final int ARROWS_WANTED = 32;
    /** What a resident eats, the simplest a village makes first. */
    public static final List<ItemKey> FOODS = VillagerGuardKit.keys(
        "minecraft:bread", "minecraft:baked_potato", "minecraft:carrot", "minecraft:apple",
        "minecraft:beetroot", "minecraft:cooked_beef", "minecraft:cooked_porkchop", "minecraft:cooked_mutton",
        "minecraft:cooked_chicken", "minecraft:cooked_cod", "minecraft:cooked_salmon", "minecraft:pumpkin_pie",
        "minecraft:cookie", "minecraft:golden_carrot", "minecraft:sweet_berries",
        // Any other food a resident can get, as a player eats what it has.
        "minecraft:potato", "minecraft:melon_slice", "minecraft:glow_berries", "minecraft:dried_kelp",
        "minecraft:cooked_rabbit", "minecraft:mushroom_stew", "minecraft:beetroot_soup", "minecraft:rabbit_stew",
        "minecraft:honey_bottle", "minecraft:beef", "minecraft:porkchop", "minecraft:mutton", "minecraft:rabbit",
        "minecraft:cod", "minecraft:salmon",
        // Last: Core's hunger reflex eats raw chicken only when a body carries no plain food (Core, 2026-11-13, shown
        // by its test runs: food 13 to 19 on raw chicken alone, and bread eaten first when both are carried).
        "minecraft:chicken"
    );

    /** Native single-use guest bedding every resident keeps, independent of its profession. */
    public static final ItemKey GUEST_BED = new ItemKey("minecraft:straw_bed");

    /** Seed items a crop farmer needs to carry. */
    public static final int SEEDS_NEEDED = 4;
    /**
     * Full blocks a resident may barricade a door with, the preferred first: wood before dirt (the maintainer,
     * 2026-11-11, "Wood doors + dirt pit": residents shut their doors with planks made from the
     * foresters' logs, which leaves dirt for the ground), planks before logs, and dirt last, so a
     * village without wood still shuts its doors. Only blocks a bare hand breaks back into an item,
     * since the barricade is taken down and kept every morning (actors do not mine
     * a block that drops nothing without a tool unless it only blocks the way and is not meant to
     * be recovered; stone, cobblestone and bricks drop nothing by hand).
     */
    public static final List<ItemKey> BARRICADE_BLOCKS = VillagerGuardKit.keys(
        "minecraft:oak_planks",
        "minecraft:spruce_planks", "minecraft:birch_planks", "minecraft:jungle_planks", "minecraft:acacia_planks",
        "minecraft:dark_oak_planks", "minecraft:mangrove_planks", "minecraft:cherry_planks", "minecraft:pale_oak_planks",
        "minecraft:oak_log", "minecraft:spruce_log", "minecraft:birch_log", "minecraft:jungle_log", "minecraft:acacia_log",
        "minecraft:dark_oak_log", "minecraft:mangrove_log", "minecraft:cherry_log", "minecraft:pale_oak_log",
        "minecraft:dirt"
    );

    /**
     * Reports whether a wish is a resident's want for the blocks that shut its door.
     *
     * @param wish a wish from {@link #wishes}
     * @return true for the {@link #BARRICADE_BLOCKS} want
     */
    public static boolean doorBlocks(final VillagerWish wish) {
        return wish.kind() == VillagerWishKind.WANT && wish.purpose() == VillagerWishPurpose.BUILDING
            && wish.accepted().equals(BARRICADE_BLOCKS);
    }

    /** Barricade blocks a resident other than a guard keeps, one for each cell of a door. */
    public static final int BARRICADE_BLOCKS_WANTED = 2;

    /** What a crop farmer plants. */
    public static final List<ItemKey> SEEDS = VillagerGuardKit.keys(
        "minecraft:wheat_seeds", "minecraft:beetroot_seeds", "minecraft:carrot", "minecraft:potato"
    );

    private VillagerNeedsPolicy() {
    }

    /**
     * Lists a resident's wishes.
     *
     * @param professionId the resident's role
     * @param carried Core's aggregate counts of what it carries, worn and held items included
     * @return its wishes, needs first, each with fewer held than wanted
     */
    public static List<VillagerWish> wishes(final String professionId, final Map<ItemKey, Integer> carried) {
        final List<VillagerWish> needs = new ArrayList<>();
        final List<VillagerWish> wants = new ArrayList<>();
        final int food = held(carried, FOODS);
        if (food < FOOD_NEEDED) {
            needs.add(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.FOOD, FOODS, FOOD_NEEDED, food,
                "a resident needs food"));
        } else if (food < FOOD_WANTED) {
            wants.add(new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.FOOD, FOODS, FOOD_WANTED, food,
                "a resident wants food to spare"));
        }
        if (VillagerRolePolicyCatalog.isGuardRole(professionId)) {
            add(needs, wants, VillagerWishKind.NEED, VillagerWishPurpose.WEAPON,
                preferStone(VillagerGuardKit.SWORDS), 1, carried, "a guard needs a sword");
            upgrade(wants, VillagerWishPurpose.WEAPON, new ItemKey("minecraft:stone_sword"), "_sword", carried,
                "a guard wants a stone or copper sword");
            add(needs, wants, VillagerWishKind.WANT, VillagerWishPurpose.WEAPON,
                VillagerGuardKit.keys("minecraft:shield"), 1, carried, "a guard wants a shield");
            add(needs, wants, VillagerWishKind.WANT, VillagerWishPurpose.WEAPON,
                List.of(VillagerGuardKit.RANGED_WEAPONS.getLast(), VillagerGuardKit.RANGED_WEAPONS.getFirst()), 1, carried,
                "a guard wants a bow or crossbow");
            add(needs, wants, VillagerWishKind.WANT, VillagerWishPurpose.AMMUNITION,
                VillagerGuardKit.keys("minecraft:arrow"), ARROWS_WANTED, carried, "a guard wants arrows");
            add(needs, wants, VillagerWishKind.WANT, VillagerWishPurpose.LIGHT, VillagerGuardKit.LIGHTS, 1, carried,
                "a guard wants a torch for the night");
            for (String piece : List.of("helmet", "chestplate", "leggings", "boots")) {
                add(needs, wants, VillagerWishKind.WANT, VillagerWishPurpose.ARMOR, armor(piece), 1, carried,
                    "a guard wants " + (piece.endsWith("s") ? piece : "a " + piece));
            }
        }
        final int doorStock = barricadeBlocksKept(professionId);
        if (doorStock > 0) {
            // Two full blocks to barricade the gather building's door in a raid on Hard.
            add(needs, wants, VillagerWishKind.WANT, VillagerWishPurpose.BUILDING, BARRICADE_BLOCKS, doorStock,
                carried, "a resident keeps blocks to barricade the door in a raid");
        }
        if (VillagerRolePolicyCatalog.isForesterRole(professionId)) {
            // A forester fells bare-handed without one, but needs an axe so a crafter makes it.
            tool(needs, wants, VillagerWishKind.NEED, VillagerWorkTool.AXE, carried, "a forester needs an axe");
        }
        if (VillagerRolePolicyCatalog.isCropFarmerRole(professionId)) {
            tool(needs, wants, VillagerWishKind.NEED, VillagerWorkTool.HOE, carried, "a farmer needs a hoe");
            // Seed to plant its fields and lay out a plot for each crop it carries.
            add(needs, wants, VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, SEEDS, SEEDS_NEEDED, carried, "a farmer needs seeds");
        }
        if ("miner".equals(professionId)) {
            tool(needs, wants, VillagerWishKind.NEED, VillagerWorkTool.PICKAXE, carried, "a miner needs a pickaxe");
        }
        if (VillagerLivestockKind.keptBy(professionId).filter(VillagerLivestockKind::shorn).isPresent()) {
            // Whoever keeps sheep shears them: a shepherd, and a weaver too ("Weavers shear too": "with
            // shears it gets like any other tool").
            tool(needs, wants, VillagerWishKind.NEED, VillagerWorkTool.SHEARS, carried,
                "weaver".equals(professionId) ? "a weaver needs shears" : "a shepherd needs shears");
        }
        final List<VillagerWish> all = new ArrayList<>(needs);
        all.addAll(wants);
        return List.copyOf(all);
    }

    /**
     * How many of an item a resident can give away without needing it back: what it carries
     * beyond what its role wants to keep. Food is kept up to {@link #FOOD_WANTED} across every
     * kind of food ({@link #spareFood}; a baker or crop farmer keeps only {@link #FOOD_NEEDED}); a tool, weapon or armour piece its role wants is kept up to the number wanted
     * across its whole family (any sword, any hoe), and of a tool family the best tier is the one kept
     * ({@link VillagerWorkTool#bestFirst}), so the lesser tool is the spare one; anything its role does not want is all spare.
     *
     * @param professionId the giver's role
     * @param carried Core's aggregate counts of what it carries
     * @param item the item asked for
     * @return how many it can give, 0 to what it carries
     */
    public static int spare(final String professionId, final Map<ItemKey, Integer> carried, final ItemKey item) {
        return spare(professionId, carried, item, Integer.MAX_VALUE);
    }

    private static int barricadeBlocksKept(final String professionId) {
        return VillagerRolePolicyCatalog.isGuardRole(professionId) ? 0 : BARRICADE_BLOCKS_WANTED;
    }

    /**
     * The door reserve's upper limit on giving any one kind of barricade block from this pocket.
     * Relief applies the same limit to each wood type as {@link #spare(String, Map, ItemKey)}.
     * All barricade materials, including dirt, count toward the reserve.
     *
     * @param professionId the resident's role
     * @param carried its current available material counts
     * @return the family surplus, or {@link Integer#MAX_VALUE} when the role keeps no door stock
     */
    public static int spareBarricadeLimit(final String professionId, final Map<ItemKey, Integer> carried) {
        final int kept = barricadeBlocksKept(professionId);
        return kept == 0 ? Integer.MAX_VALUE : Math.max(0, held(carried, BARRICADE_BLOCKS) - kept);
    }

    /**
     * {@link #spare}, with the barricade blocks a resident keeps to shut its door lowered to at most {@code barricadeKept}:
     * for a neighbour's first-ranked need, a hoe, pickaxe or furnace waiting on a log (Minds, 2026-11-14, as director:
     * needs before wants, as long as the giver keeps one block to shut its door).
     *
     * @param professionId the giver's role
     * @param carried Core's aggregate counts of what it carries
     * @param item the item asked for
     * @param barricadeKept the most barricade blocks it keeps back
     * @return how many it can give, 0 to what it carries
     */
    public static int spare(final String professionId, final Map<ItemKey, Integer> carried, final ItemKey item, final int barricadeKept) {
        final int held = carried.getOrDefault(item, 0);
        if (held == 0) {
            return 0;
        }
        if (FOODS.contains(item)) {
            return Math.min(held, spareFood(professionId, carried));
        }
        if (GUEST_BED.equals(item)) {
            return Math.max(0, held - 1);
        }
        int spare = held;
        for (VillagerWish want : wishes(professionId, Map.of())) {
            if (want.purpose() == VillagerWishPurpose.TOOL) {
                for (VillagerWorkTool tool : VillagerWorkTool.values()) {
                    if (tool.preferred().equals(want.preferred()) && tool.matches(item)) {
                        final int family = carried.entrySet().stream().filter(entry -> tool.matches(entry.getKey()))
                            .mapToInt(Map.Entry::getValue).sum();
                        spare = Math.min(spare, Math.max(0, family - want.wanted()));
                        // Of its family the resident keeps the best it carries, and what it spares is the lesser. Live
                        // 2026-11-29 on the test server: every tool of a family counted as equally spare, and Stonefield's only
                        // miner paid a neighbour with his stone pickaxe while he also carried a wooden one.
                        int keep = want.wanted();
                        for (ItemKey tier : tool.bestFirst()) {
                            final int kept = Math.min(keep, carried.getOrDefault(tier, 0));
                            keep -= kept;
                            if (tier.equals(item)) {
                                spare = Math.min(spare, held - kept);
                            }
                        }
                    }
                }
            } else if (want.accepted().contains(item)) {
                final int kept = want.accepted().equals(BARRICADE_BLOCKS) ? Math.min(want.wanted(), barricadeKept) : want.wanted();
                spare = Math.min(spare, Math.max(0, held(carried, want.accepted()) - kept));
            }
        }
        return Math.min(held, spare);
    }

    /**
     * Names the kind of thing a wish is for, for an operator's line: the word its accepted items all end in, such as
     * {@code axe} for a wooden, stone or iron axe, since any of them fills it.
     *
     * @param wish a wish
     * @return that word, or the preferred item's key when the accepted items share none
     */
    public static String kindName(final VillagerWish wish) {
        final List<String> ends = wish.accepted().stream()
            .map(item -> item.value().substring(Math.max(item.value().lastIndexOf('_'), item.value().lastIndexOf(':')) + 1)).distinct().toList();
        return ends.size() == 1 ? ends.getFirst() : wish.preferred().value();
    }

    /**
     * Names what fills a wish, for an operator's line and the AI tools: any food for a food wish, any tool of a kind for
     * one such as a hoe, else the preferred item. A food wish is filled by any food; naming its first item read as "eats
     * only bread", and "stone_axe" as if a wooden axe would not do.
     *
     * @param wish a wish
     * @return {@code any food}, {@code any} and the kind's word, or the preferred item's key
     */
    public static String filledBy(final VillagerWish wish) {
        if (wish.purpose() == VillagerWishPurpose.FOOD) {
            return "any food";
        }
        final String kind = kindName(wish);
        return wish.accepted().size() > 1 && !kind.contains(":") ? "any " + kind : wish.preferred().value();
    }

    /**
     * How many of an item that is not food a hungry resident may give to get food: all it carries but what its food work
     * needs (Minds, as director, 2026-11-15, under the maintainer's "A starving villager should value food over emeralds or other items
     * in a trade or deal"; villagers-review's floor): a farmer's or baker's hoe, seed and wheat, a fisher's rod, a guard's
     * weapons, arrows and armour, and the barricade blocks that shut its door. Its other keeps do not hold. Food is
     * {@link #spare}'s, unchanged.
     *
     * @param professionId the resident's role
     * @param carried Core's aggregate counts of what it carries, what it owes left out
     * @param item the item it would give
     * @return how many it may give, 0 to what it carries
     */
    public static int spareForFood(final String professionId, final Map<ItemKey, Integer> carried, final ItemKey item) {
        final int held = carried.getOrDefault(item, 0);
        if (held == 0 || FOODS.contains(item)) {
            return FOODS.contains(item) ? spare(professionId, carried, item) : 0;
        }
        final String key = item.value();
        final boolean grows = ai.epic.villagers.behavior.VillagerRolePolicyCatalog.isCropFarmerRole(professionId) || "baker".equals(professionId);
        if (grows && (key.endsWith("_hoe") || SEEDS.contains(item) || "minecraft:wheat".equals(key))) {
            final int kept = key.endsWith("_hoe") ? 1 : SEEDS.contains(item) ? SEEDS_NEEDED : held;
            final int family = key.endsWith("_hoe") ? carried.entrySet().stream().filter(entry -> entry.getKey().value().endsWith("_hoe"))
                .mapToInt(Map.Entry::getValue).sum() : SEEDS.contains(item) ? held(carried, SEEDS) : held;
            return Math.min(held, Math.max(0, family - kept));
        }
        if (("fisherman".equals(professionId) || "fishmonger".equals(professionId)) && "minecraft:fishing_rod".equals(key)) {
            return Math.max(0, held - 1);
        }
        if (ai.epic.villagers.behavior.VillagerRolePolicyCatalog.isGuardRole(professionId)
            && (VillagerGuardKit.CARRIED_WEAPONS.contains(item) || key.endsWith("arrow") || key.endsWith("_helmet")
                || key.endsWith("_chestplate") || key.endsWith("_leggings") || key.endsWith("_boots") || "minecraft:shield".equals(key))) {
            return 0;
        }
        if (BARRICADE_BLOCKS.contains(item)) {
            return Math.min(held, Math.max(0, held(carried, BARRICADE_BLOCKS) - BARRICADE_BLOCKS_WANTED));
        }
        return held;
    }

    /**
     * How much food, of every kind together, a resident can give away: what it carries beyond
     * {@link #FOOD_WANTED}, or beyond {@link #FOOD_NEEDED} for a baker or crop farmer, who make the
     * village's food (a farmer's carrots and potatoes and the bread it bakes go to the hungry).
     *
     * @param professionId the giver's role
     * @param carried Core's aggregate counts of what it carries
     * @return food items it can give
     */
    public static int spareFood(final String professionId, final Map<ItemKey, Integer> carried) {
        final boolean producer = "baker".equals(professionId)
            || VillagerRolePolicyCatalog.isCropFarmerRole(professionId);
        return Math.max(0, held(carried, FOODS) - (producer ? FOOD_NEEDED : FOOD_WANTED));
    }

    /** How many of the accepted items a resident carries. */
    static int held(final Map<ItemKey, Integer> carried, final List<ItemKey> accepted) {
        return accepted.stream().mapToInt(item -> carried.getOrDefault(item, 0)).sum();
    }

    private static void tool(
        final List<VillagerWish> needs,
        final List<VillagerWish> wants,
        final VillagerWishKind kind,
        final VillagerWorkTool tool,
        final Map<ItemKey, Integer> carried,
        final String reason
    ) {
        final int held = (int) carried.entrySet().stream()
            .filter(entry -> tool.matches(entry.getKey()))
            .mapToInt(Map.Entry::getValue)
            .sum();
        if (held < 1) {
            (kind == VillagerWishKind.NEED ? needs : wants).add(new VillagerWish(
                kind, VillagerWishPurpose.TOOL, tool.family(), 1, 0, reason
            ));
        } else if (tool.preferred().value().startsWith("minecraft:stone_")) {
            upgrade(wants, VillagerWishPurpose.TOOL, tool.preferred(), tool.preferred().value().substring("minecraft:stone".length()),
                carried, reason.replace(" needs a ", " wants a stone or copper ").replace(" needs an ", " wants a stone or copper "));
        }
    }

    /**
     * Adds the want for a stone or copper tool or sword by a resident whose only one of its kind is wooden
     * (wooden tools first, stone ones once the village has stone).
     */
    private static void upgrade(
        final List<VillagerWish> wants,
        final VillagerWishPurpose purpose,
        final ItemKey stone,
        final String suffix,
        final Map<ItemKey, Integer> carried,
        final String reason
    ) {
        final List<ItemKey> kind = carried.entrySet().stream()
            .filter(entry -> entry.getValue() > 0 && entry.getKey().value().endsWith(suffix))
            .map(Map.Entry::getKey)
            .toList();
        if (!kind.isEmpty() && kind.stream().allMatch(item -> item.value().startsWith("minecraft:wooden_"))) {
            wants.add(new VillagerWish(VillagerWishKind.WANT, purpose, List.of(stone, new ItemKey("minecraft:copper" + suffix)), 1, 0, reason));
        }
    }

    private static void add(
        final List<VillagerWish> needs,
        final List<VillagerWish> wants,
        final VillagerWishKind kind,
        final VillagerWishPurpose purpose,
        final List<ItemKey> accepted,
        final int wanted,
        final Map<ItemKey, Integer> carried,
        final String reason
    ) {
        final int held = held(carried, accepted);
        if (held < wanted) {
            (kind == VillagerWishKind.NEED ? needs : wants).add(new VillagerWish(kind, purpose, accepted, wanted, held, reason));
        }
    }

    /** The stone version first, then the rest best first. */
    private static List<ItemKey> preferStone(final List<ItemKey> bestFirst) {
        final List<ItemKey> ordered = new ArrayList<>();
        bestFirst.stream().filter(item -> item.value().contains("stone_")).forEach(ordered::add);
        bestFirst.stream().filter(item -> !item.value().contains("stone_")).forEach(ordered::add);
        return List.copyOf(ordered);
    }

    private static List<ItemKey> armor(final String piece) {
        return VillagerGuardKit.keys(
            "minecraft:leather_" + piece, "minecraft:copper_" + piece, "minecraft:iron_" + piece, "minecraft:chainmail_" + piece,
            "minecraft:golden_" + piece, "minecraft:diamond_" + piece, "minecraft:netherite_" + piece
        );
    }
}
