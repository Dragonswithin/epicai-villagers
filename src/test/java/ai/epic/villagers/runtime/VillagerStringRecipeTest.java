package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.RecipeKey;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerStringRecipe}: with no recipe on the server that makes string from one wool the
 * plugin registers its own, names its key and removes it at disable; a datapack's recipe is used as it is, nothing is
 * registered beside it and nothing is removed; recipes that make string of something else, of more than one
 * ingredient, or something else of wool do not count; of several the one of most wool colours serves; a recipe a past
 * enable left under the plugin's key is kept and still removed; and a server that refuses the registration, or whose
 * recipes cannot be read, is said and registers nothing more.
 * The server's registry is a recording {@link VillagerStringRecipe.Recipes}; Paper's adapter is not run here.
 */
final class VillagerStringRecipeTest {
    private static final String OWN = "epicai-villagers:string_from_wool";
    private static final VillagerStringRecipe.Existing DATAPACK =
        new VillagerStringRecipe.Existing("wool_to_string:string", "minecraft:string", 4, 1, 16);
    /** Vanilla's only recipe with string and wool in it, the other way round, and two that only look alike. */
    private static final List<VillagerStringRecipe.Existing> VANILLA = List.of(
        new VillagerStringRecipe.Existing("minecraft:white_wool_from_string", "minecraft:white_wool", 1, 4, 0),
        new VillagerStringRecipe.Existing("minecraft:white_carpet", "minecraft:white_carpet", 3, 2, 0),
        new VillagerStringRecipe.Existing("other:string_from_cobweb", "minecraft:string", 9, 1, 0),
        new VillagerStringRecipe.Existing("other:string_from_wool_and_shears", "minecraft:string", 4, 2, 0),
        new VillagerStringRecipe.Existing("other:white_dye_from_wool", "minecraft:white_dye", 1, 1, 16));

    private final List<VillagerStringRecipe.Existing> server = new ArrayList<>(VANILLA);
    private final List<String> registered = new ArrayList<>();
    private final List<String> removed = new ArrayList<>();
    private final List<LogRecord> lines = new ArrayList<>();
    private boolean refuses;
    private boolean unreadable;

    private VillagerStringRecipe recipe() {
        final Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override
            public void publish(final LogRecord line) {
                VillagerStringRecipeTest.this.lines.add(line);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        return new VillagerStringRecipe(OWN, new VillagerStringRecipe.Recipes() {
            @Override
            public List<VillagerStringRecipe.Existing> crafting() {
                if (VillagerStringRecipeTest.this.unreadable) {
                    throw new IllegalStateException("a recipe would not convert");
                }
                return List.copyOf(VillagerStringRecipeTest.this.server);
            }

            @Override
            public boolean register(final String key) {
                VillagerStringRecipeTest.this.registered.add(key);
                return !VillagerStringRecipeTest.this.refuses;
            }

            @Override
            public void remove(final String key) {
                VillagerStringRecipeTest.this.removed.add(key);
            }
        }, logger);
    }

    @Test
    void aServerWithNoSuchRecipeGetsThePluginsOwnWhichIsRemovedAtDisable() {
        // Minecraft 26.3 makes no string: only minecraft:white_wool_from_string, four string to one wool.
        final VillagerStringRecipe.Decision decision = VillagerStringRecipe.decide(OWN, VANILLA);
        assertEquals(OWN, decision.key());
        assertTrue(decision.register());
        assertFalse(decision.left());

        final VillagerStringRecipe recipe = this.recipe();
        assertEquals(new RecipeKey(OWN), recipe.enable());
        assertEquals(List.of(OWN), this.registered);
        assertEquals(1, this.lines.size(), "one line says which recipe serves");
        assertEquals(Level.INFO, this.lines.getFirst().getLevel());
        assertEquals("String from wool: registered the recipe " + OWN
            + " (one wool of any colour makes 4 string); the server had no such recipe.", this.lines.getFirst().getMessage());
        assertTrue(this.removed.isEmpty());
        recipe.disable();
        recipe.disable();
        assertEquals(List.of(OWN), this.removed, "removed once");
    }

    @Test
    void aDatapacksRecipeIsUsedAsItIsAndNeverTouched() {
        // the maintainer's datapack: Vanilla Tweaks "wool to string", shapeless, #minecraft:wool for 4 string, wool_to_string:string.
        this.server.add(DATAPACK);
        final VillagerStringRecipe recipe = this.recipe();
        assertEquals(new RecipeKey("wool_to_string:string"), recipe.enable());
        assertTrue(this.registered.isEmpty(), "two recipes for one wool would contend for the grid");
        assertEquals("String from wool: residents use the server's recipe wool_to_string:string (one wool makes 4 string);"
            + " none is registered beside it.", this.lines.getFirst().getMessage());
        recipe.disable();
        assertTrue(this.removed.isEmpty(), "a recipe the plugin did not add is not its to remove");
    }

    @Test
    void ofSeveralTheRecipeOfMostWoolColoursServesThenTheFirstByKey() {
        final var whiteOnly = new VillagerStringRecipe.Existing("a:string_from_white_wool", "minecraft:string", 2, 1, 1);
        final var late = new VillagerStringRecipe.Existing("z:wool_string", "minecraft:string", 4, 1, 16);
        assertEquals("wool_to_string:string", VillagerStringRecipe.decide(OWN, List.of(whiteOnly, late, DATAPACK)).key());
        final VillagerStringRecipe.Decision narrow = VillagerStringRecipe.decide(OWN, List.of(whiteOnly));
        assertEquals("a:string_from_white_wool", narrow.key());
        assertFalse(narrow.register(), "its own beside it would contend for white wool");
        assertTrue(narrow.line().endsWith("(one wool makes 2 string); none is registered beside it."
            + " It accepts 1 of the 16 wool colours, and a craft from any other is refused."), narrow.line());
    }

    @Test
    void aRecipeAPastEnableLeftUnderThePluginsKeyIsKeptAndStillRemoved() {
        this.server.add(new VillagerStringRecipe.Existing(OWN, "minecraft:string", 4, 1, 16));
        final VillagerStringRecipe recipe = this.recipe();
        assertEquals(new RecipeKey(OWN), recipe.enable());
        assertTrue(this.registered.isEmpty(), "a key already taken is not registered twice");
        recipe.disable();
        assertEquals(List.of(OWN), this.removed);
    }

    @Test
    void aRefusedRegistrationIsSaidAndLeavesNothingToRemove() {
        this.refuses = true;
        final VillagerStringRecipe recipe = this.recipe();
        assertEquals(new RecipeKey(OWN), recipe.enable());
        assertEquals(Level.WARNING, this.lines.getFirst().getLevel());
        assertEquals(1, this.lines.size());
        recipe.disable();
        assertTrue(this.removed.isEmpty());
    }

    @Test
    void recipesThatCannotBeReadRegisterNothingAndLeaveThePluginEnabling() {
        this.unreadable = true;
        final VillagerStringRecipe recipe = this.recipe();
        assertEquals(new RecipeKey(OWN), recipe.enable());
        assertTrue(this.registered.isEmpty(), "another recipe for one wool may be there unseen");
        assertEquals(List.of(Level.WARNING), this.lines.stream().map(LogRecord::getLevel).toList());
        recipe.disable();
        assertTrue(this.removed.isEmpty());
    }
}
