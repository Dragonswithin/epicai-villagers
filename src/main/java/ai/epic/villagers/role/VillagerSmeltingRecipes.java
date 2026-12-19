package ai.epic.villagers.role;

import ai.epic.core.api.inventory.ItemKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What a village smelter can make in a furnace and what it burns (items are made
 * by player-like crafting at a crafting table and smelting in a furnace, through Core).
 *
 * <p>Each recipe turns one input item into one output in vanilla's ten seconds
 * ({@link #TICKS_PER_ITEM}): glass from sand, stone from cobblestone, smooth stone from stone,
 * smooth sandstone from sandstone (a desert village's wall),
 * ingots from raw iron, copper and gold, a brick from a clay ball, terracotta from a clay block, cooked meat and cooked cod and salmon from their raw
 * forms ({@link #cookedFoods}), and charcoal from any log, the
 * village's own fuel for torches. Fuel is counted in items smelted: coal and charcoal burn
 * {@link #COAL_ITEMS} items each, logs and planks one and a half; a smelter burns the first kind it
 * carries enough of, coal first. Pure and Bukkit-free.</p>
 */
public final class VillagerSmeltingRecipes {
    /** Ticks a furnace takes to smelt one item. */
    public static final long TICKS_PER_ITEM = 200L;
    /** Items one coal or charcoal smelts. */
    static final int COAL_ITEMS = 8;

    /**
     * One furnace recipe.
     *
     * @param output what it makes
     * @param input what goes in, any of them, preferred first
     */
    public record Recipe(ItemKey output, List<ItemKey> input) {
        /** Copies the list. */
        public Recipe {
            input = List.copyOf(input);
        }
    }

    /**
     * Fuel for a batch.
     *
     * @param item what burns
     * @param count how many
     */
    public record Fuel(ItemKey item, int count) {
    }

    private static final Map<ItemKey, Recipe> RECIPES = recipes();

    private VillagerSmeltingRecipes() {
    }

    /**
     * Finds the recipe for an item.
     *
     * @param output an item
     * @return its furnace recipe, or empty when a furnace does not make it
     */
    public static Optional<Recipe> recipe(final ItemKey output) {
        return Optional.ofNullable(RECIPES.get(output));
    }

    /** @return every fuel a smelter burns, best first */
    public static List<ItemKey> fuels() {
        final List<ItemKey> fuels = new ArrayList<>(List.of(key("coal"), key("charcoal")));
        fuels.addAll(VillagerRecipeBook.logs());
        fuels.addAll(VillagerRecipeBook.planks());
        return List.copyOf(fuels);
    }

    /**
     * Chooses the fuel for a batch from what the smelter carries.
     *
     * @param items items to smelt
     * @param carried what the smelter carries
     * @return the first fuel it carries enough of, or empty
     */
    public static Optional<Fuel> fuel(final int items, final Map<ItemKey, Integer> carried) {
        for (ItemKey fuel : fuels()) {
            final int needed = needed(fuel, items);
            if (carried.getOrDefault(fuel, 0) >= needed) {
                return Optional.of(new Fuel(fuel, needed));
            }
        }
        return Optional.empty();
    }

    /** One food batch payable with a single kind of real fuel, including the amount already in the cook's pockets. */
    public record CookingFuel(int items, Fuel fuel, int carried) {
        /** Whether the cook can pay the exact fuel bill without another chest trip. */
        public boolean inHand() { return carried >= fuel.count(); }
    }

    /**
     * Chooses the largest batch, up to the requested item count, payable with one fuel type in the
     * cook's pockets and its village stores. A furnace slot holds only one type at once. Ties favor
     * a complete carried stack and then the ordinary fuel preference. No unseen wood is promised.
     */
    public static Optional<CookingFuel> cookingFuel(int atMost, Map<ItemKey,Integer> carried,
                                                   java.util.function.ToIntFunction<ItemKey> stored) {
        if (atMost <= 0) { return Optional.empty(); }
        var ready = fuel(atMost,carried);
        if (ready.isPresent()) {
            var complete = ready.get();
            return Optional.of(new CookingFuel(atMost,complete,carried.get(complete.item())));
        }
        CookingFuel best = null;
        for (var item : fuels()) {
            int held = Math.max(0,carried.getOrDefault(item,0));
            long total = (long)held + Math.max(0,stored.applyAsInt(item));
            boolean coal = item.value().equals("minecraft:coal") || item.value().equals("minecraft:charcoal");
            int payable = (int)Math.min(atMost,coal ? total * COAL_ITEMS : total * 3 / 2);
            if (payable <= 0) { continue; }
            var candidate = new CookingFuel(payable,new Fuel(item,needed(item,payable)),held);
            if (best == null || payable > best.items() || payable == best.items() && !best.inHand() && candidate.inHand()) {
                best = candidate;
            }
        }
        return Optional.ofNullable(best);
    }

    /**
     * Counts the fuel items a batch burns.
     *
     * @param fuel a fuel from {@link #fuels}
     * @param items items to smelt
     * @return how many of the fuel
     */
    public static int needed(final ItemKey fuel, final int items) {
        final boolean coal = fuel.equals(key("coal")) || fuel.equals(key("charcoal"));
        return coal ? (items + COAL_ITEMS - 1) / COAL_ITEMS : (items * 2 + 2) / 3;
    }

    private static Map<ItemKey, Recipe> recipes() {
        final Map<ItemKey, Recipe> recipes = new java.util.HashMap<>();
        add(recipes, "glass", key("sand"), key("red_sand"));
        add(recipes, "stone", key("cobblestone"));
        add(recipes, "smooth_stone", key("stone"));
        add(recipes, "smooth_sandstone", key("sandstone"));
        add(recipes, "iron_ingot", key("raw_iron"));
        add(recipes, "copper_ingot", key("raw_copper"));
        add(recipes, "gold_ingot", key("raw_gold"));
        add(recipes, "brick", key("clay_ball"));
        // A house's terracotta, from the clay block ("ways for the villagers to get the original blocks").
        add(recipes, "terracotta", key("clay"));
        // Meat, cooked where a village has a furnace and fuel (Minds, 2026-11-13).
        add(recipes, "cooked_beef", key("beef"));
        add(recipes, "cooked_porkchop", key("porkchop"));
        add(recipes, "cooked_mutton", key("mutton"));
        add(recipes, "cooked_chicken", key("chicken"));
        // Fish a fisherman brings (Minds, as director, 2026-11-14: cod and salmon join the furnace's recipes).
        add(recipes, "cooked_cod", key("cod"));
        add(recipes, "cooked_salmon", key("salmon"));
        recipes.put(key("charcoal"), new Recipe(key("charcoal"), VillagerRecipeBook.logs()));
        return Map.copyOf(recipes);
    }

    /** @return the cooked meats and fish a smelter makes, each from its raw form */
    public static List<ItemKey> cookedFoods() {
        return List.of(key("cooked_beef"), key("cooked_porkchop"), key("cooked_mutton"), key("cooked_chicken"), key("cooked_cod"),
            key("cooked_salmon"));
    }

    /** Native 26.3 furnace recipe for this directed input. Raw ores have separate recipes from ore blocks. */
    public static String nativeRecipeKey(ItemKey raw, ItemKey result) {
        if (recipe(result).filter(known -> known.input().contains(raw)).isEmpty()) {
            throw new IllegalArgumentException("Unknown village furnace recipe.");
        }
        return switch (result.value()) {
            case "minecraft:iron_ingot", "minecraft:copper_ingot", "minecraft:gold_ingot" ->
                result.value() + "_from_smelting_" + raw.value().substring("minecraft:".length());
            default -> result.value();
        };
    }

    private static void add(final Map<ItemKey, Recipe> recipes, final String output, final ItemKey... inputs) {
        recipes.put(key(output), new Recipe(key(output), List.of(inputs)));
    }

    private static ItemKey key(final String name) {
        return new ItemKey("minecraft:" + name);
    }
}
