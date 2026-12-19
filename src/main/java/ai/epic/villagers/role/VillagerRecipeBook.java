package ai.epic.villagers.role;

import ai.epic.core.api.inventory.ItemKey;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The vanilla crafting recipes a village crafter knows: what each makes, how many, whether it needs
 * a crafting table, and what goes in (crafters make the tools, weapons, torches and
 * building materials residents need: planks, sticks, stairs, slabs, fences and gates, doors,
 * trapdoors, ladders, chests, beds, walls and bricks), the bread a baker makes from wheat, and a farmer's bucket from iron ingots.
 *
 * <p>Each wood's planks come from its own logs, and its stairs, slabs, fences, fence gates, doors,
 * trapdoors, pressure plates and buttons from its own planks, as in vanilla; sticks, crafting
 * tables, chests, ladders, beds (with their own colour of wool) and wooden tools take any planks.
 * Cobblestone, stone, stone bricks and sandstone make their stairs, slabs and walls; a house's own blocks are made as
 * vanilla makes them ("ways for the villagers to get the original blocks"): cut sandstone from
 * sandstone, smooth sandstone stairs and slabs, cut sandstone slabs, glass panes from glass, bricks from brick and mossy
 * cobblestone from cobblestone and a vine or moss block. Stone tools take
 * any cobblestone-like stone, iron tools iron ingots, torches coal or charcoal. A guard's gear (the maintainer,
 * 2026-10-28: guards arm themselves from what their village makes before a raid) is a bow from sticks
 * and string, arrows from flint, a stick and a feather, a crossbow with a tripwire hook and an iron
 * ingot, a shield from planks and an iron ingot, and leather or iron armour. A fisherman's rod is three sticks and two
 * string. A saddle for a village horse is three leather and an iron ingot. A shepherd's or weaver's shears are two
 * iron ingots. String is four from one wool of any colour ("Sheep's wool can be crafted into
 * string"), which is no vanilla recipe: the server has it from a datapack or from this plugin
 * ({@code VillagerStringRecipe}). A recipe's {@link Ingredient} lists the items
 * that serve, any of them counting. A recipe whose cells fit two rows of two crafts in the crafter's
 * own grid; the rest need a table. Smelted items (stone, glass, ingots) are a furnace's, not here.
 * Dyes come from picked flowers and other single items, wool is dyed from white and terracotta eight at a time (the maintainer,
 * 2026-12-02: dyes "Vanilla way"). Pure and Bukkit-free; native sugar uses sugar_from_sugar_cane, an item with
 * several vanilla recipes not keyed by its result ({@link #natives}: mossy cobblestone, dyes, dyed wool) the one picked by
 * the input the crafter carries, and string the key the host names
 * ({@link VillagerCraftingRecipes#stringRecipe(ai.epic.core.api.inventory.RecipeKey)}), while the other known recipe
 * keys are the result's item key.</p>
 */
public final class VillagerRecipeBook {
    /** Logs of every wood, the commonest first. */
    public static final List<String> WOODS = List.of(
        "oak", "spruce", "birch", "jungle", "acacia", "dark_oak", "mangrove", "cherry", "pale_oak"
    );
    /** The colours wool and beds come in. */
    static final List<String> COLOURS = List.of(
        "white", "orange", "magenta", "light_blue", "yellow", "lime", "pink", "gray", "light_gray", "cyan", "purple",
        "blue", "brown", "green", "red", "black"
    );

    /**
     * One input of a recipe.
     *
     * @param name a word for it in a wish, such as {@code "logs"}
     * @param accepted the items that serve, preferred first
     * @param count how many one craft takes
     */
    public record Ingredient(String name, List<ItemKey> accepted, int count) {
        /** Copies the list. */
        public Ingredient {
            accepted = List.copyOf(accepted);
        }
    }

    /**
     * One recipe.
     *
     * @param result what it makes
     * @param yield how many one craft makes
     * @param table whether it needs a crafting table
     * @param ingredients what goes in
     */
    public record Recipe(ItemKey result, int yield, boolean table, List<Ingredient> ingredients) {
        /** Copies the list. */
        public Recipe {
            ingredients = List.copyOf(ingredients);
        }
    }

    /**
     * One of an item's vanilla recipes keyed other than by its result: the server's recipe key and the one input that
     * picks it, one of which each craft takes.
     *
     * @param key the server's recipe key, such as {@code minecraft:red_dye_from_poppy}
     * @param input the input that picks this recipe
     */
    public record Native(String key, ItemKey input) {
    }

    /**
     * The flowers and other single items each dye is made from, one dye a craft, by vanilla 26.3's recipe keys
     * ({@code <colour>_dye_from_<item>}, or {@code <colour>_dye} for bone meal, lapis lazuli, ink sacs and cocoa beans).
     * in the question dialog: dyes "Vanilla way", from picked flowers.
     */
    private static final Map<String, List<String>> DYE_SOURCES = Map.ofEntries(
        Map.entry("red", List.of("poppy", "red_tulip", "beetroot")),
        Map.entry("yellow", List.of("dandelion", "wildflowers")),
        Map.entry("blue", List.of("cornflower", "lapis_lazuli")),
        Map.entry("light_blue", List.of("blue_orchid")),
        Map.entry("light_gray", List.of("azure_bluet", "oxeye_daisy", "white_tulip")),
        Map.entry("magenta", List.of("allium")),
        Map.entry("orange", List.of("orange_tulip", "torchflower", "open_eyeblossom")),
        Map.entry("pink", List.of("pink_tulip", "pink_petals", "cactus_flower")),
        Map.entry("white", List.of("lily_of_the_valley", "bone_meal")),
        Map.entry("black", List.of("ink_sac")),
        Map.entry("gray", List.of("closed_eyeblossom")),
        Map.entry("brown", List.of("cocoa_beans"))
    );
    /** Items whose own-named recipe is the dye itself rather than {@code <dye>_from_<item>}. */
    private static final java.util.Set<String> PLAIN_DYE_SOURCES = java.util.Set.of("lapis_lazuli", "bone_meal", "ink_sac", "cocoa_beans");
    /** The flowers a resident picks for a dye, every one a block it breaks by hand. */
    public static final java.util.Set<String> DYE_FLOWERS = java.util.Set.of("poppy", "red_tulip", "dandelion", "wildflowers",
        "cornflower", "blue_orchid", "azure_bluet", "oxeye_daisy", "white_tulip", "allium", "orange_tulip", "torchflower",
        "open_eyeblossom", "pink_tulip", "pink_petals", "lily_of_the_valley", "closed_eyeblossom");

    private static final List<ItemKey> PLANKS = WOODS.stream().map(wood -> key(wood + "_planks")).toList();
    private static final List<ItemKey> WOOL = COLOURS.stream().map(colour -> key(colour + "_wool")).toList();
    private static final Map<ItemKey, List<Native>> NATIVES = natives();
    private static final Map<ItemKey, Recipe> RECIPES = recipes();

    private VillagerRecipeBook() {
    }

    /**
     * Finds the recipe for an item.
     *
     * @param item an item
     * @return its recipe, or empty when a crafter cannot make it
     */
    public static Optional<Recipe> recipe(final ItemKey item) {
        return Optional.ofNullable(RECIPES.get(item));
    }

    /**
     * The vanilla recipes an item has that are keyed other than by its result, each picked by the input it takes.
     *
     * @param item an item
     * @return its recipes so keyed, in the order its ingredient accepts their inputs; empty for an item keyed by its result
     */
    public static List<Native> natives(final ItemKey item) {
        return NATIVES.getOrDefault(item, List.of());
    }

    /** @return every item a crafter can make, by key */
    public static List<ItemKey> items() {
        return RECIPES.keySet().stream().sorted(java.util.Comparator.comparing(ItemKey::value)).toList();
    }

    /** @return every log, of every wood */
    public static List<ItemKey> logs() {
        return WOODS.stream().map(wood -> key(wood + "_log")).toList();
    }

    /** @return the immutable, preference-ordered plank keys used by the recipes */
    public static List<ItemKey> planks() {
        return PLANKS;
    }

    /**
     * Whether an item's recipe takes iron ingots, so that making it waits on iron: a bucket, shears, a shield, iron tools.
     *
     * @param item an item
     * @return true when its recipe has an ingredient that only an iron ingot answers
     */
    public static boolean madeFromIron(final ItemKey item) {
        final ItemKey ingot = key("iron_ingot");
        return recipe(item).filter(recipe -> recipe.ingredients().stream()
            .anyMatch(ingredient -> ingredient.accepted().equals(List.of(ingot)))).isPresent();
    }

    /** @return wool of every colour, white first: any of them makes string */
    public static List<ItemKey> wool() {
        return WOOL;
    }

    private static Map<ItemKey, List<Native>> natives() {
        final Map<ItemKey, List<Native>> natives = new HashMap<>();
        natives.put(key("mossy_cobblestone"), List.of(new Native("minecraft:mossy_cobblestone_from_vine", key("vine")),
            new Native("minecraft:mossy_cobblestone_from_moss_block", key("moss_block"))));
        DYE_SOURCES.forEach((colour, sources) -> natives.put(key(colour + "_dye"), sources.stream()
            // Vanilla names red dye from a red tulip "red_dye_from_tulip".
            .map(source -> new Native("minecraft:" + colour + "_dye" + (PLAIN_DYE_SOURCES.contains(source) ? ""
                    : "_from_" + ("red_tulip".equals(source) ? "tulip" : source)),
                key(source))).toList()));
        COLOURS.forEach(colour -> natives.put(key(colour + "_wool"), List.of(new Native("minecraft:dye_" + colour + "_wool",
            key(colour + "_dye")))));
        return Map.copyOf(natives);
    }

    private static Map<ItemKey, Recipe> recipes() {
        final Map<ItemKey, Recipe> recipes = new HashMap<>();
        final Ingredient anyPlanks = new Ingredient("planks", planks(), 1);
        final Ingredient stick = new Ingredient("sticks", List.of(key("stick")), 1);
        final Ingredient stone = new Ingredient("cobblestone", keys("cobblestone", "cobbled_deepslate", "blackstone"), 1);
        final Ingredient copper = new Ingredient("copper ingots", List.of(key("copper_ingot")), 1);
        final Ingredient iron = new Ingredient("iron ingots", List.of(key("iron_ingot")), 1);
        for (String wood : WOODS) {
            final Ingredient planks = new Ingredient(wood + " planks", List.of(key(wood + "_planks")), 1);
            add(recipes, wood + "_planks", 4, false, new Ingredient("logs",
                keys(wood + "_log", "stripped_" + wood + "_log", wood + "_wood", "stripped_" + wood + "_wood"), 1));
            add(recipes, wood + "_stairs", 4, true, times(planks, 6));
            add(recipes, wood + "_slab", 6, true, times(planks, 3));
            add(recipes, wood + "_fence", 3, true, times(planks, 4), times(stick, 2));
            // Budget the exact planks before generic sticks. The spare planks from one log can supply both.
            add(recipes, wood + "_fence_gate", 1, true, times(planks, 2), times(stick, 4));
            add(recipes, wood + "_door", 3, true, times(planks, 6));
            add(recipes, wood + "_trapdoor", 2, true, times(planks, 6));
            add(recipes, wood + "_pressure_plate", 1, false, times(planks, 2));
            add(recipes, wood + "_button", 1, false, planks);
        }
        add(recipes, "stick", 4, false, times(anyPlanks, 2));
        add(recipes, "crafting_table", 1, false, times(anyPlanks, 4));
        add(recipes, "chest", 1, true, times(anyPlanks, 8));
        add(recipes, "furnace", 1, true, times(stone, 8));
        add(recipes, "bucket", 1, true, times(iron, 3));
        add(recipes, "ladder", 3, true, times(stick, 7));
        add(recipes, "torch", 4, false, new Ingredient("coal", keys("coal", "charcoal"), 1), stick);
        for (String colour : COLOURS) {
            add(recipes, colour + "_bed", 1, true, new Ingredient(colour + " wool", List.of(key(colour + "_wool")), 3), times(anyPlanks, 3));
        }
        for (String[] block : new String[][] {
            {"cobblestone", "cobblestone"}, {"stone", "stone"}, {"stone_brick", "stone_bricks"}, {"sandstone", "sandstone"},
            {"mossy_cobblestone", "mossy_cobblestone"}
        }) {
            final Ingredient base = new Ingredient(block[1].replace('_', ' '), List.of(key(block[1])), 1);
            add(recipes, block[0] + "_stairs", 4, true, times(base, 6));
            add(recipes, block[0] + "_slab", 6, true, times(base, 3));
            if (!"stone".equals(block[0])) {
                add(recipes, block[0] + "_wall", 6, true, times(base, 6));
            }
        }
        add(recipes, "bread", 1, true, new Ingredient("wheat", List.of(key("wheat")), 3));
        // Exact pinned 26.3 cake/eggs tag; Core keeps all three real bucket remainders.
        add(recipes, "sugar", 1, false, new Ingredient("sugar cane", keys("sugar_cane"), 1));
        add(recipes, "cake", 1, true, new Ingredient("milk buckets", keys("milk_bucket"), 3),
            new Ingredient("sugar", keys("sugar"), 2), new Ingredient("eggs", keys("egg", "blue_egg", "brown_egg"), 1),
            new Ingredient("wheat", keys("wheat"), 3));
        // Native 26.3 guest bedding: keep the entire real four-bed output, never a fractional craft.
        add(recipes, "wheat", 9, false, new Ingredient("hay bales", List.of(key("hay_block")), 1));
        add(recipes, "hay_block", 1, true, new Ingredient("wheat", List.of(key("wheat")), 9));
        add(recipes, "straw_bed", 4, true, new Ingredient("hay bales", List.of(key("hay_block")), 3));
        add(recipes, "stone_bricks", 4, false, new Ingredient("stone", List.of(key("stone")), 4));
        add(recipes, "sandstone", 1, false, new Ingredient("sand", List.of(key("sand")), 4));
        // A village's own building blocks, so a repair can be made of what the house was built of ("We need
        // to add ways for the villagers to get the original blocks"; live on the test server repairs waited on cut sandstone and
        // the like that no recipe made). Vanilla 26.3 recipes, each yield whole.
        add(recipes, "cut_sandstone", 4, false, new Ingredient("sandstone", List.of(key("sandstone")), 4));
        add(recipes, "smooth_sandstone_stairs", 4, true, new Ingredient("smooth sandstone", List.of(key("smooth_sandstone")), 6));
        add(recipes, "smooth_sandstone_slab", 6, true, new Ingredient("smooth sandstone", List.of(key("smooth_sandstone")), 3));
        add(recipes, "cut_sandstone_slab", 6, true, new Ingredient("cut sandstone", List.of(key("cut_sandstone")), 3));
        add(recipes, "glass_pane", 16, true, new Ingredient("glass", List.of(key("glass")), 6));
        add(recipes, "bricks", 1, false, new Ingredient("bricks", List.of(key("brick")), 4));
        add(recipes, "mossy_cobblestone", 1, false, new Ingredient("cobblestone", List.of(key("cobblestone")), 1),
            new Ingredient("vines or moss", keys("vine", "moss_block"), 1));
        // Dyes from picked flowers, wool dyed from white and terracotta dyed eight at a time (dyes "Vanilla
        // way"): a house's coloured wool and terracotta had no source. Vanilla 26.3 recipes, each yield whole.
        DYE_SOURCES.forEach((colour, sources) -> add(recipes, colour + "_dye", 1, false,
            new Ingredient("flowers for " + colour.replace('_', ' ') + " dye", sources.stream().map(VillagerRecipeBook::key).toList(), 1)));
        for (String colour : COLOURS) {
            if (!"white".equals(colour) && DYE_SOURCES.containsKey(colour)) {
                add(recipes, colour + "_wool", 1, false, new Ingredient(colour.replace('_', ' ') + " dye", List.of(key(colour + "_dye")), 1),
                    new Ingredient("white wool", List.of(key("white_wool")), 1));
            }
            if (DYE_SOURCES.containsKey(colour)) {
                add(recipes, colour + "_terracotta", 8, true, new Ingredient("terracotta", List.of(key("terracotta")), 8),
                    new Ingredient(colour.replace('_', ' ') + " dye", List.of(key(colour + "_dye")), 1));
            }
        }
        for (String tool : new String[] {"pickaxe", "axe", "hoe", "sword", "shovel"}) {
            final int heads = switch (tool) {
                case "pickaxe", "axe" -> 3;
                case "hoe", "sword" -> 2;
                default -> 1;
            };
            final int sticks = "sword".equals(tool) ? 1 : "shovel".equals(tool) ? 2 : 2;
            add(recipes, "wooden_" + tool, 1, true, times(anyPlanks, heads), times(stick, sticks));
            add(recipes, "stone_" + tool, 1, true, times(stone, heads), times(stick, sticks));
            add(recipes, "copper_" + tool, 1, true, times(copper, heads), times(stick, sticks));
            add(recipes, "iron_" + tool, 1, true, times(iron, heads), times(stick, sticks));
        }
        // A guard's gear (guards arm themselves from what their village makes).
        final Ingredient string = new Ingredient("string", List.of(key("string")), 1);
        // Native 26.3 lead: five string in a 3x3 table recipe, preserving both real outputs.
        add(recipes, "lead", 2, true, times(string, 5));
        add(recipes, "bow", 1, true, times(stick, 3), times(string, 3));
        // A fisherman's rod ("We need to teach villagers to fish"; string by "Gather it and trade").
        add(recipes, "fishing_rod", 1, true, times(stick, 3), times(string, 2));
        // "Sheep's wool can be crafted into string". One wool of any colour makes four, in the crafter's own
        // grid; live on the test server no rod was ever made, a spider, a cobweb or a trade being the only string.
        add(recipes, "string", 4, false, new Ingredient("wool", WOOL, 1));
        // Native 26.3 shears: two iron ingots on a diagonal, which fits the crafter's own grid ("Weavers
        // shear too": "with shears it gets like any other tool").
        add(recipes, "shears", 1, false, times(iron, 2));
        // Native 26.3 saddle: three leather around one iron ingot, two rows of three, so at a table.
        add(recipes, "saddle", 1, true, new Ingredient("leather", List.of(key("leather")), 3), iron);
        add(recipes, "arrow", 4, true, new Ingredient("flint", List.of(key("flint")), 1), stick,
            new Ingredient("feathers", List.of(key("feather")), 1));
        add(recipes, "tripwire_hook", 2, true, iron, stick, anyPlanks);
        add(recipes, "crossbow", 1, true, times(stick, 3), times(string, 2), iron,
            new Ingredient("a tripwire hook", List.of(key("tripwire_hook")), 1));
        add(recipes, "shield", 1, true, times(anyPlanks, 6), iron);
        final Ingredient leather = new Ingredient("leather", List.of(key("leather")), 1);
        for (String[] piece : new String[][] {{"helmet", "5"}, {"chestplate", "8"}, {"leggings", "7"}, {"boots", "4"}}) {
            add(recipes, "leather_" + piece[0], 1, true, times(leather, Integer.parseInt(piece[1])));
            add(recipes, "copper_" + piece[0], 1, true, times(copper, Integer.parseInt(piece[1])));
            add(recipes, "iron_" + piece[0], 1, true, times(iron, Integer.parseInt(piece[1])));
        }
        return Map.copyOf(recipes);
    }

    private static void add(
        final Map<ItemKey, Recipe> recipes,
        final String result,
        final int yield,
        final boolean table,
        final Ingredient... ingredients
    ) {
        recipes.put(key(result), new Recipe(key(result), yield, table, List.of(ingredients)));
    }

    private static Ingredient times(final Ingredient ingredient, final int count) {
        return new Ingredient(ingredient.name(), ingredient.accepted(), count);
    }

    private static List<ItemKey> keys(final String... names) {
        final List<ItemKey> keys = new ArrayList<>();
        for (String name : names) {
            keys.add(key(name));
        }
        return List.copyOf(keys);
    }

    private static ItemKey key(final String name) {
        return new ItemKey("minecraft:" + name);
    }
}
