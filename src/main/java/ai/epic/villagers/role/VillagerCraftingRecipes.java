package ai.epic.villagers.role;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.RecipeKey;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.IntSupplier;

/**
 * Plans what a village crafter does next toward an item, from what it carries and the recipes it
 * knows ({@link VillagerRecipeBook}; a crafter role makes tools, weapons, torches
 * and building materials, at a crafting table kept by the workstation; wooden tools first, stone
 * ones once the village has stone).
 *
 * <p>{@link #target} picks what to make for a wish: the first item it accepts that the crafter is
 * ready for (a stone tool once it carries the cobblestone for its head, anything else once it
 * carries its whole bill), else the first that is neither a stone nor a copper tool (usually wood), else the first
 * it can make at all. A sole makeable option requires no comparison of supplies. A choice
 * between nonstone recipes stops testing each recipe at its first shortage. {@link #plan} adds up
 * the whole bill of raw materials on a copy of what the crafter carries, making intermediate items
 * (planks from logs, sticks from planks) as needed and a crafting table when the chain needs one and
 * the village has none; anything still short is a {@link Gather} of those materials, all at once, so
 * the crafter's wishes name everything it lacks. Otherwise the step is the first craft whose inputs
 * the crafter carries, deepest first, then {@link PlaceTable} or the table-bound craft. A recipe's
 * logs are any logs, so the crafter uses whatever wood it gets. Wheat and hay bales are each the other's only
 * recipe; {@link #storageConversionInput} names that pair for whoever takes orders, since a plan guards only
 * itself against packing wheat to unpack it. String is made from wool ("Sheep's wool can be
 * crafted into string") as an intermediate step only when the wool for all of it is there: in the crafter's pockets,
 * or, for a caller that says how much wool its village holds ({@link #plan(ItemKey, int, Map, boolean, IntSupplier)}),
 * in the village; otherwise string is gathered as before. Its recipe is no vanilla one, so its key is the one the
 * host names once at enable ({@link #stringRecipe(RecipeKey)}). Bukkit-free, and pure but for that one settable key;
 * counts are Core's aggregate counts.</p>
 */
public final class VillagerCraftingRecipes {
    /** Logs a crafter turns into planks, the commonest first. */
    public static final List<ItemKey> LOGS = VillagerRecipeBook.logs();
    /** Stone a stone tool's head is made of. */
    public static final List<ItemKey> STONE = VillagerGuardKit.keys(
        "minecraft:cobblestone", "minecraft:cobbled_deepslate", "minecraft:blackstone"
    );
    /** What a torch burns. */
    public static final List<ItemKey> COAL = VillagerGuardKit.keys("minecraft:coal", "minecraft:charcoal");
    /** The table a 3x3 recipe needs. */
    public static final ItemKey CRAFTING_TABLE = new ItemKey("minecraft:crafting_table");
    /** String, which a crafter makes from wool when the wool is there and gathers when it is not. */
    public static final ItemKey STRING = new ItemKey("minecraft:string");
    /** Wool of every colour, any of which makes string. */
    public static final List<ItemKey> WOOL = VillagerRecipeBook.wool();
    private static final ItemKey WHEAT = new ItemKey("minecraft:wheat");
    private static final ItemKey HAY = new ItemKey("minecraft:hay_block");
    private static final IntSupplier NO_VILLAGE_WOOL = () -> 0;
    /**
     * The server's recipe that makes string from one wool. Minecraft has none, so the key is not the result's: it is
     * this plugin's own until the host names the recipe it found or registered at enable.
     */
    private static volatile RecipeKey stringRecipe = new RecipeKey("epicai-villagers:string_from_wool");
    private static final int MAXIMUM_CRAFTS = 64;
    private static final int MAXIMUM_DEPTH = 6;

    /**
     * The next thing a crafter does toward an item.
     */
    public sealed interface Step permits Craft, PlaceTable, Gather, Done {
    }

    /**
     * Craft a recipe.
     *
     * @param recipe the vanilla recipe
     * @param crafts how many times, 1 to 64
     * @param atTable whether it needs a crafting table
     */
    public record Craft(RecipeKey recipe, int crafts, boolean atTable) implements Step {
    }

    /** Place the carried crafting table, since the village has none. */
    public record PlaceTable() implements Step {
    }

    /**
     * Get raw materials first.
     *
     * @param missing each material still lacking: the items that serve and how many more
     */
    public record Gather(List<Material> missing) implements Step {
        /** Copies the list. */
        public Gather {
            missing = List.copyOf(missing);
        }
    }

    /** The crafter carries the item. */
    public record Done() implements Step {
    }

    /**
     * A raw material a crafter lacks.
     *
     * @param name a word for a log or a wish, such as {@code "logs"}
     * @param accepted the items that serve, preferred first
     * @param held how many of them it carries
     * @param missing how many more it needs, at least 1
     */
    public record Material(String name, List<ItemKey> accepted, int held, int missing) {
        /** Copies the list. */
        public Material {
            accepted = List.copyOf(accepted);
        }
    }

    private VillagerCraftingRecipes() {
    }

    /**
     * Names the server's recipe that makes string from one wool, which every later {@link Craft} of string carries.
     * The plugin sets it once when it enables ({@code VillagerStringRecipe}): a datapack's recipe when the server has
     * one, else the one the plugin registered. A static default, since every owner that submits a planned craft to
     * Core takes its key from the plan.
     *
     * @param key the recipe's key in the server's registry
     */
    public static void stringRecipe(final RecipeKey key) {
        stringRecipe = Objects.requireNonNull(key, "key");
    }

    /** @return the key a planned craft of string carries now */
    public static RecipeKey stringRecipe() {
        return stringRecipe;
    }

    /**
     * Chooses what to make for a wish.
     *
     * @param accepted the items that fill the wish
     * @param carried what the crafter carries
     * @return the first accepted item whose bill it carries, else the first that is neither a stone nor a copper tool
     *     nor made from iron, else the first not made from iron, else the first it can make; empty when it can make none
     */
    public static Optional<ItemKey> target(final List<ItemKey> accepted, final Map<ItemKey, Integer> carried) {
        final List<ItemKey> makeable = accepted.stream().filter(item -> VillagerRecipeBook.recipe(item).isPresent()).toList();
        if (makeable.size() < 2) {
            return makeable.stream().findFirst();
        }
        final Optional<ItemKey> ready = makeable.stream()
            .filter(item -> stoneTool(item) ? held(carried, STONE) >= stoneCount(item) : canSupplyOne(item, carried))
            .findFirst();
        if (ready.isPresent()) {
            return ready;
        }
        // Nothing is ready: wood before stone or copper, as a player starts; and never goods made from iron while another
        // choice is left (live 2026-12-01 on the test server: two miners' need for "a pickaxe of stone or better", to dig for iron,
        // became iron pickaxe orders that waited on the iron they were to dig).
        return makeable.stream().filter(item -> !stoneTool(item) && !item.value().startsWith("minecraft:copper_")
                && !VillagerRecipeBook.madeFromIron(item))
            .findFirst().or(() -> makeable.stream().filter(item -> !VillagerRecipeBook.madeFromIron(item)).findFirst())
            .or(() -> makeable.stream().findFirst());
    }

    /**
     * The input of a reversible storage conversion: hay bales for wheat, wheat for a hay bale. Each is the other's
     * only recipe, so an order for one whose input nobody holds only asks the next crafter for the other (live
     * 2026-11-29 on the test server: 56 of 123 crafting orders were wheat and hay orders going round so, and none was made).
     * The guard in {@link #plan} covers one crafter's plan, not orders between crafters; whoever takes orders asks
     * this before taking one.
     *
     * @param target the item an order would make
     * @return the one item it is made from, or empty for an item that is no storage conversion
     */
    public static Optional<ItemKey> storageConversionInput(final ItemKey target) {
        return WHEAT.equals(target) ? Optional.of(HAY) : HAY.equals(target) ? Optional.of(WHEAT) : Optional.empty();
    }

    /**
     * Plans the next step toward one of an item.
     *
     * @param item an item {@link #target} chose
     * @param carried what the crafter carries
     * @param tableNear whether the village has a crafting table to use
     * @return the next step
     */
    public static Step plan(final ItemKey item, final Map<ItemKey, Integer> carried, final boolean tableNear) {
        return plan(item, 1, carried, tableNear);
    }

    /**
     * Plans the next step toward an amount of an item, string being made from wool only when the crafter carries the wool.
     *
     * @param item an item with a recipe
     * @param amount how many the crafter should end up carrying, at least 1
     * @param carried what the crafter carries
     * @param tableNear whether the village has a crafting table to use
     * @return the next step
     */
    public static Step plan(final ItemKey item, final int amount, final Map<ItemKey, Integer> carried, final boolean tableNear) {
        return plan(item, amount, carried, tableNear, NO_VILLAGE_WOOL);
    }

    /**
     * Plans the next step toward an amount of an item for a crafter whose village may hold wool. An order that lacks
     * string (a fishing rod, a bow, a crossbow, a lead) makes it from wool when the crafter's pockets and its village
     * together hold the wool for all the string it lacks, and then gathers the wool it does not carry; with less wool
     * than that it gathers string, as it did before string had a recipe ("Sheep's wool can be crafted
     * into string"; his earlier sources, spiders, cobwebs and trade, stay).
     *
     * @param item an item with a recipe
     * @param amount how many the crafter should end up carrying, at least 1
     * @param carried what the crafter carries
     * @param tableNear whether the village has a crafting table to use
     * @param villageWool how many wool, of any colour, the crafter's village holds for string besides its own pockets;
     *     asked only when string is short and the pockets' wool does not make it
     * @return the next step
     */
    public static Step plan(
        final ItemKey item, final int amount, final Map<ItemKey, Integer> carried, final boolean tableNear, final IntSupplier villageWool
    ) {
        if (VillagerRecipeBook.recipe(item).isEmpty()) {
            throw new IllegalArgumentException("Not makeable: " + item.value());
        }
        if (carried.getOrDefault(item, 0) >= amount) {
            return new Done();
        }
        final Map<String, Material> missing = bill(item, amount, carried, tableNear, villageWool);
        if (!missing.isEmpty()) {
            return new Gather(List.copyOf(missing.values()));
        }
        final Craft craft = firstCraft(item, amount, new HashMap<>(carried), 0);
        if (craft.atTable() && !tableNear) {
            return carried.getOrDefault(CRAFTING_TABLE, 0) > 0 ? new PlaceTable() : firstCraft(CRAFTING_TABLE, 1, new HashMap<>(carried), 0);
        }
        return craft;
    }

    /** Compares one candidate against a private copy of the current stock, with a table assumed for ranking. */
    public static boolean canSupplyOne(final ItemKey item, final Map<ItemKey, Integer> carried) {
        return simulate(item, 1, new HashMap<>(carried), null, new boolean[1], 0, false, NO_VILLAGE_WOOL);
    }

    /** The raw materials still lacking for an amount of an item, a table included when one is needed and none is near. */
    private static Map<String, Material> bill(
        final ItemKey item,
        final int amount,
        final Map<ItemKey, Integer> carried,
        final boolean tableNear,
        final IntSupplier villageWool
    ) {
        final Map<ItemKey, Integer> stock = new HashMap<>(carried);
        final Map<String, Material> missing = new LinkedHashMap<>();
        final boolean[] table = {false};
        simulate(item, amount, stock, missing, table, 0, false, villageWool);
        if (table[0] && !tableNear && carried.getOrDefault(CRAFTING_TABLE, 0) == 0) {
            simulate(CRAFTING_TABLE, 1, stock, missing, table, 0, true, villageWool);
        }
        missing.replaceAll((name, material) -> new Material(material.name(), material.accepted(),
            held(carried, material.accepted()), material.missing()));
        return missing;
    }

    /**
     * Takes an amount of an item from the stock, crafting what is short and noting raw shortfalls.
     *
     * @param missing the complete bill to collect, or null when testing readiness should stop at the first shortage
     * @param anyWood whether the item stands for an ingredient any wood serves (any planks, a table), so that a log it lacks
     *     may be of any wood; one made of one wood only (a jungle button's jungle planks) lacks that wood's log and no other
     *     (live 2026-11-15, 09:14-09:44: Sandwall's crafter fetched oak and birch logs eleven times for a jungle button that
     *     only jungle logs make)
     * @param villageWool the wool the crafter's village holds for string besides the stock ({@link #woolMakes})
     * @return whether the stock could supply the requested quantity
     */
    private static boolean simulate(
        final ItemKey item,
        final int amount,
        final Map<ItemKey, Integer> stock,
        final Map<String, Material> missing,
        final boolean[] table,
        final int depth,
        final boolean anyWood,
        final IntSupplier villageWool
    ) {
        final int have = stock.getOrDefault(item, 0);
        if (have >= amount) {
            stock.put(item, have - amount);
            return true;
        }
        stock.put(item, 0);
        final int needed = amount - have;
        if (item.equals(WHEAT)) {
            // Reversible storage conversion may consume real bales only. Never plan to
            // compress wheat merely to unpack it while filling the same shortage.
            final int bales = Math.min(stock.getOrDefault(HAY, 0), ceil(needed, 9));
            stock.merge(HAY, -bales, Integer::sum);
            final int unpacked = bales * 9;
            stock.put(WHEAT, Math.max(0, unpacked - needed));
            if (unpacked < needed && missing != null) {
                if (depth == 0) {
                    missing.put("hay bales", new Material("hay bales", List.of(HAY), 0, ceil(needed - unpacked, 9)));
                } else {
                    missing.merge("wheat", new Material("wheat", List.of(WHEAT), 0, needed - unpacked),
                        (left, right) -> new Material(left.name(), left.accepted(), 0, left.missing() + right.missing()));
                }
            }
            return unpacked >= needed;
        }
        final Optional<VillagerRecipeBook.Recipe> recipe = VillagerRecipeBook.recipe(item);
        if (recipe.isEmpty() || depth > MAXIMUM_DEPTH) {
            if (missing != null) {
                missing.merge(item.value(), new Material(item.value(), List.of(item), 0, needed),
                    (left, right) -> new Material(left.name(), left.accepted(), 0, left.missing() + right.missing()));
            }
            return false;
        }
        table[0] |= recipe.orElseThrow().table();
        final int crafts = ceil(needed, recipe.orElseThrow().yield());
        boolean supplied = true;
        for (VillagerRecipeBook.Ingredient ingredient : recipe.orElseThrow().ingredients()) {
            int short_ = ingredient.count() * crafts;
            for (ItemKey accepted : ingredient.accepted()) {
                final int taken = Math.min(short_, stock.getOrDefault(accepted, 0));
                stock.merge(accepted, -taken, Integer::sum);
                short_ -= taken;
            }
            if (short_ == 0) {
                continue;
            }
            final Optional<ItemKey> made = choose(ingredient, stock, short_, villageWool);
            if (made.isPresent()) {
                final boolean anyPlanks = missing != null && ingredient.accepted().stream()
                    .filter(VillagerRecipeBook.planks()::contains).limit(2).count() > 1;
                if (!simulate(made.orElseThrow(), short_, stock, missing, table, depth + 1, anyWood || anyPlanks, villageWool)) {
                    if (missing == null) {
                        return false;
                    }
                    supplied = false;
                }
            } else {
                if (missing == null) {
                    return false;
                }
                supplied = false;
                final boolean logs = ingredient.accepted().stream().anyMatch(LOGS::contains);
                final List<ItemKey> ofItsWood = ingredient.accepted().stream().filter(LOGS::contains).toList();
                final String name = !logs ? ingredient.name() : anyWood ? "logs"
                    : ofItsWood.getFirst().value().replace("minecraft:", "").replace("_log", "") + " logs";
                final List<ItemKey> accepted = !logs ? ingredient.accepted() : anyWood ? LOGS : ingredient.accepted();
                final int lacking = short_;
                missing.merge(name, new Material(name, accepted, 0, lacking),
                    (left, right) -> new Material(left.name(), left.accepted(), 0, left.missing() + right.missing()));
            }
        }
        stock.merge(item, crafts * recipe.orElseThrow().yield() - needed, Integer::sum);
        return supplied;
    }

    /** The first craft, deepest first, whose inputs the stock holds. */
    private static Craft firstCraft(final ItemKey item, final int amount, final Map<ItemKey, Integer> stock, final int depth) {
        final VillagerRecipeBook.Recipe recipe = VillagerRecipeBook.recipe(item).orElseThrow();
        final int crafts = Math.min(MAXIMUM_CRAFTS, ceil(Math.max(1, amount - stock.getOrDefault(item, 0)), recipe.yield()));
        for (VillagerRecipeBook.Ingredient ingredient : recipe.ingredients()) {
            final int needed = ingredient.count() * crafts;
            final int have = held(stock, ingredient.accepted());
            if (have < needed && depth <= MAXIMUM_DEPTH) {
                // A step is crafted only once the whole bill is carried, so string's wool is in the stock or string is not made.
                final Optional<ItemKey> made = choose(ingredient, stock, needed - have, NO_VILLAGE_WOOL);
                if (made.isPresent()) {
                    return firstCraft(made.orElseThrow(), needed - have, stock, depth + 1);
                }
            }
        }
        // An item whose vanilla recipes are keyed by their input, as mossy cobblestone or a dye: the first whose input is
        // carried, one input a craft, so a mixed stock crafts one recipe at a time.
        for (VillagerRecipeBook.Native alternative : VillagerRecipeBook.natives(item)) {
            final int held = stock.getOrDefault(alternative.input(), 0);
            if (held > 0) {
                return new Craft(new RecipeKey(alternative.key()), Math.min(crafts, held), recipe.table());
            }
        }
        return new Craft(item.equals(STRING) ? stringRecipe
            : new RecipeKey(item.value().equals("minecraft:sugar") ? "minecraft:sugar_from_sugar_cane" : item.value()), crafts, recipe.table());
    }

    /**
     * The accepted item to craft for an ingredient: one whose own inputs the stock holds, else the first craftable.
     * Wheat is craftable only from a carried bale, and string only when the wool for all that is lacking is there.
     *
     * @param lacking how many of the ingredient the stock is short of
     */
    private static Optional<ItemKey> choose(
        final VillagerRecipeBook.Ingredient ingredient, final Map<ItemKey, Integer> stock, final int lacking, final IntSupplier villageWool
    ) {
        final List<ItemKey> craftable = ingredient.accepted().stream()
            .filter(item -> VillagerRecipeBook.recipe(item).isPresent())
            .filter(item -> !item.equals(WHEAT) || stock.getOrDefault(HAY, 0) > 0)
            .filter(item -> !item.equals(STRING) || woolMakes(lacking, stock, villageWool))
            // Wool is dyed for itself or a bed of its colour, never as any wool, such as string's: that would dye wool to
            // unmake it into string.
            .filter(item -> !WOOL.contains(item) || ingredient.accepted().size() == 1)
            .toList();
        return craftable.stream()
            .filter(item -> VillagerRecipeBook.recipe(item).orElseThrow().ingredients().stream()
                .allMatch(input -> held(stock, input.accepted()) > 0))
            .findFirst()
            .or(() -> craftable.stream().findFirst());
    }

    /**
     * Whether the wool at hand makes all the string an order lacks: the stock's own, or with it what the village holds.
     * With less, string stays a material to gather, so an order for a rod does not ask for wool nobody has, nor take a
     * wool that leaves it short of string all the same.
     */
    private static boolean woolMakes(final int string, final Map<ItemKey, Integer> stock, final IntSupplier villageWool) {
        final int wool = ceil(string, VillagerRecipeBook.recipe(STRING).orElseThrow().yield());
        final int own = held(stock, WOOL);
        return own >= wool || own + villageWool.getAsInt() >= wool;
    }

    private static int stoneCount(final ItemKey item) {
        return VillagerRecipeBook.recipe(item).orElseThrow().ingredients().stream()
            .filter(ingredient -> ingredient.accepted().equals(STONE))
            .mapToInt(VillagerRecipeBook.Ingredient::count).sum();
    }

    private static boolean stoneTool(final ItemKey item) {
        return VillagerRecipeBook.recipe(item).orElseThrow().ingredients().stream()
            .anyMatch(ingredient -> ingredient.accepted().equals(STONE));
    }

    private static int held(final Map<ItemKey, Integer> carried, final List<ItemKey> accepted) {
        return accepted.stream().mapToInt(item -> carried.getOrDefault(item, 0)).sum();
    }

    private static int ceil(final int amount, final int per) {
        return (amount + per - 1) / per;
    }
}
