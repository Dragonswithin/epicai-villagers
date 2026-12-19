package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.RecipeKey;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Tag;
import org.bukkit.inventory.CraftingRecipe;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.Recipe;
import org.bukkit.inventory.RecipeChoice;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.inventory.ShapelessRecipe;
import org.bukkit.plugin.Plugin;

/**
 * Sees that the server has a crafting recipe that makes string from one wool, and names it for the crafters (the maintainer,
 * 2026-11-30: "Sheep's wool can be crafted into string"; on how residents get the recipe, "Plugin adds the same
 * recipe": "Villagers registers "any wool makes 4 string" itself when the server has no such recipe, so it works on
 * any server with no datapack to install. Players on that server can use it too.").
 *
 * <p>Minecraft 26.3 has no recipe that produces string, so a fishing rod, a bow, a crossbow or a lead waited on a
 * spider, a cobweb or a trade (live 2026-11-29 on the test server: 68 "needs [2 string]" lines in a day and no rod made).
 * {@link #enable} reads the server's crafting recipes once and chooses ({@link #decide}): a recipe already there that
 * makes string from a single ingredient which accepts wool, such as the Vanilla Tweaks datapack's
 * {@code wool_to_string:string}, is used as it is and none is registered beside it, since Core crafts only when the
 * recipe Paper matches to the grid is the one it was asked for and two recipes for one wool would contend; of several
 * the one that accepts the most wool colours, then the first by key. With none, it registers its own shapeless recipe
 * under the plugin's namespace: one item of the wool item tag makes {@link #YIELD} string. The key it returns is the
 * one {@code VillagerCraftingRecipes.stringRecipe} gives every planned craft of string. {@link #disable} removes the
 * recipe of the plugin's own key, and only that one: the one it registered, or one a past enable left under that key.
 * One line at enable says which recipe serves.</p>
 *
 * <p>The choice is pure; every Paper call is behind {@link Recipes}, Paper's own in production ({@link #paper}).
 * Recipes a datapack reload removes or adds later are not looked at again before the next enable. A server whose
 * recipes cannot be read, or that refuses the registration, is said in a warning and the plugin enables all the same;
 * a craft of string then fails in Core as any refused step of a crafter does, and string is still gathered and traded.
 * It keeps one flag, whether the recipe of its own key is its to remove. Server-thread only.</p>
 */
public final class VillagerStringRecipe {
    /** The item the recipe makes. */
    static final String STRING = "minecraft:string";
    /** String one wool makes by the plugin's own recipe, as the crafters' book counts it. */
    static final int YIELD = 4;
    /** How many colours wool comes in. */
    static final int WOOL_COLOURS = 16;

    /**
     * A crafting recipe the server has.
     *
     * @param key its namespaced key
     * @param result the item it makes
     * @param amount how many of it one craft makes
     * @param ingredients how many ingredients one craft takes
     * @param wool how many wool colours its ingredient accepts when it takes exactly one ingredient, else 0
     */
    public record Existing(String key, String result, int amount, int ingredients, int wool) {
    }

    /**
     * What to do at enable.
     *
     * @param key the recipe residents craft string by
     * @param register whether the plugin registers its own recipe under that key
     * @param left whether a recipe of the plugin's own key was there already, left by a past enable, which the plugin
     *     removes at disable as it does one it registers
     * @param line what to say in the log
     */
    public record Decision(String key, boolean register, boolean left, String line) {
    }

    /** The server's crafting recipes, as far as this owner reads and changes them. */
    public interface Recipes {
        /** @return every shaped and shapeless crafting recipe registered now */
        List<Existing> crafting();

        /**
         * Registers the shapeless recipe "one wool of any colour makes {@link #YIELD} string".
         *
         * @param key the key to register it under
         * @return whether the server took it
         */
        boolean register(String key);

        /** Removes the recipe of a key, if the server has one. */
        void remove(String key);
    }

    private final String ownKey;
    private final Recipes recipes;
    private final Logger logger;
    private boolean owned;

    /**
     * Creates the owner.
     *
     * @param ownKey the key the plugin registers its own recipe under
     * @param recipes the server's crafting recipes
     * @param logger plugin logger
     */
    public VillagerStringRecipe(final String ownKey, final Recipes recipes, final Logger logger) {
        this.ownKey = Objects.requireNonNull(ownKey, "ownKey");
        this.recipes = Objects.requireNonNull(recipes, "recipes");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Creates the owner over Paper's recipe registry, its own recipe keyed {@code string_from_wool} in the plugin's
     * namespace.
     *
     * @param plugin the plugin
     * @return the owner, which has read and registered nothing yet
     */
    public static VillagerStringRecipe paper(final Plugin plugin) {
        return new VillagerStringRecipe(new NamespacedKey(plugin, "string_from_wool").toString(), paperRecipes(), plugin.getLogger());
    }

    /**
     * Chooses the recipe residents craft string by.
     *
     * @param ownKey the plugin's own recipe key
     * @param existing the server's crafting recipes now
     * @return an existing recipe that makes string from one ingredient accepting wool, the one of most colours and then
     *     the first by key; else the plugin's own, to register
     */
    static Decision decide(final String ownKey, final List<Existing> existing) {
        final boolean left = existing.stream().anyMatch(recipe -> recipe.key().equals(ownKey));
        final Optional<Existing> found = existing.stream()
            .filter(recipe -> STRING.equals(recipe.result()) && recipe.ingredients() == 1 && recipe.wool() > 0)
            .max(Comparator.comparingInt(Existing::wool).thenComparing(Existing::key, Comparator.reverseOrder()));
        if (found.isEmpty()) {
            return new Decision(ownKey, true, left, "String from wool: registered the recipe " + ownKey
                + " (one wool of any colour makes " + YIELD + " string); the server had no such recipe.");
        }
        final Existing recipe = found.orElseThrow();
        return new Decision(recipe.key(), false, left, "String from wool: residents use "
            + (recipe.key().equals(ownKey) ? "the plugin's recipe " + ownKey + ", left registered by an earlier enable"
                : "the server's recipe " + recipe.key())
            + " (one wool makes " + recipe.amount() + " string); none is registered beside it."
            + (recipe.wool() < WOOL_COLOURS ? " It accepts " + recipe.wool() + " of the " + WOOL_COLOURS
                + " wool colours, and a craft from any other is refused." : ""));
    }

    /**
     * Reads the server's recipes, registers the plugin's own when no other serves, and says which serves.
     *
     * @return the key of the recipe residents craft string by
     */
    public RecipeKey enable() {
        final List<Existing> existing;
        try {
            existing = this.recipes.crafting();
        } catch (RuntimeException unreadable) {
            // Unread, another recipe for one wool may be there, and a second would contend with it: none is registered.
            this.logger.warning("String from wool: the server's recipes could not be read (" + unreadable
                + "), so none is registered and no string is made from wool; string is gathered and traded as before.");
            return new RecipeKey(this.ownKey);
        }
        final Decision decision = decide(this.ownKey, existing);
        final boolean registered = decision.register() && this.recipes.register(decision.key());
        this.owned = registered || decision.left();
        if (decision.register() && !registered) {
            this.logger.warning("String from wool: the server refused the recipe " + decision.key()
                + ", so no string is made from wool; string is gathered and traded as before.");
        } else {
            this.logger.info(decision.line());
        }
        return new RecipeKey(decision.key());
    }

    /** Removes the plugin's own recipe, when it registered one or found one of its key at enable; no other is touched. */
    public void disable() {
        if (this.owned) {
            this.recipes.remove(this.ownKey);
            this.owned = false;
        }
    }

    /**
     * Paper's recipe registry.
     *
     * @return the adapter: reads through {@code Bukkit.recipeIterator}, registers with {@code Bukkit.addRecipe} and the
     *     wool item tag, removes with {@code Bukkit.removeRecipe}; a registration the server throws on is a refusal
     */
    private static Recipes paperRecipes() {
        return new Recipes() {
            @Override
            public List<Existing> crafting() {
                final List<ItemStack> wool = Tag.ITEMS_WOOL.getValues().stream().map(ItemStack::new).toList();
                final List<Existing> found = new ArrayList<>();
                for (final Iterator<Recipe> all = Bukkit.recipeIterator(); all.hasNext();) {
                    if (!(all.next() instanceof CraftingRecipe recipe)) {
                        continue;
                    }
                    final List<RecipeChoice> cells = new ArrayList<>();
                    if (recipe instanceof ShapelessRecipe shapeless) {
                        cells.addAll(shapeless.getChoiceList());
                    } else if (recipe instanceof ShapedRecipe shaped) {
                        // A shaped recipe of one cell matches a lone wool in the grid as a shapeless one does.
                        final var choices = shaped.getChoiceMap();
                        for (String row : shaped.getShape()) {
                            row.chars().mapToObj(cell -> choices.get((char) cell)).filter(Objects::nonNull).forEach(cells::add);
                        }
                    } else {
                        continue;
                    }
                    final int accepted = cells.size() != 1 ? 0 : (int) wool.stream().filter(cells.getFirst()::test).count();
                    found.add(new Existing(recipe.getKey().toString(), recipe.getResult().getType().getKey().toString(),
                        recipe.getResult().getAmount(), cells.size(), accepted));
                }
                return found;
            }

            @Override
            public boolean register(final String key) {
                final NamespacedKey name = NamespacedKey.fromString(key);
                try {
                    return name != null && Bukkit.addRecipe(new ShapelessRecipe(name, new ItemStack(Material.STRING, YIELD))
                        .addIngredient(new RecipeChoice.MaterialChoice(Tag.ITEMS_WOOL)));
                } catch (IllegalStateException | IllegalArgumentException refused) {
                    // Paper throws for a key already taken; the plugin goes on without the recipe.
                    return false;
                }
            }

            @Override
            public void remove(final String key) {
                final NamespacedKey name = NamespacedKey.fromString(key);
                if (name != null) {
                    Bukkit.removeRecipe(name);
                }
            }
        };
    }
}
