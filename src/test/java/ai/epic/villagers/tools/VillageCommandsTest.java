package ai.epic.villagers.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for the command list of {@link VillageCommands}: every form that {@code /epicaivillagers} offers an operator is
 * either listed as changing something or named here as one that only reads, so a new form cannot be forgotten;
 * {@code forget} says what it takes away, what it leaves and that it shows a fingerprint first; and {@code park} says what
 * does not come back, and {@code unpark} what becomes of a resident that cannot come back at once.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillageCommandsTest {
    /** The offered forms that change nothing: they print, and at most look at a resident's surroundings. */
    private static final Set<String> ONLY_READ = Set.of("status", "residents", "wishes", "bedding", "boats", "pens", "farmproof",
        "store", "storelot", "carriedlot", "spawning", "walls", "barricades", "guards");

    @Test
    void everyOfferedFormIsListedOrOnlyReads(final VillagerDatabase database, @TempDir final Path folder) throws Exception {
        final VillageToolsFixture village = new VillageToolsFixture(database, folder);
        final List<Map<String, Object>> commands = VillageToolsFixture.rows(village.catalog.describe(ToolAccess.READ), "commands");
        assertTrue(commands.stream().allMatch(command -> ((String) command.get("usage")).startsWith("/epicaivillagers ")));
        final Set<String> listed = commands.stream()
            .flatMap(command -> Arrays.stream(((String) command.get("usage")).split(" ")[1].split("\\|"))).collect(Collectors.toSet());

        final List<String> offered = village.offered();

        assertTrue(offered.contains("forget"), offered::toString);
        assertEquals(List.of(), offered.stream().filter(word -> !listed.contains(word) && !ONLY_READ.contains(word)).toList(),
            "list it in VillageCommands with its effect, or name it here when it only reads");
        assertEquals(List.of(), listed.stream().filter(ONLY_READ::contains).toList());
    }

    @Test
    void forgetSaysWhatItTakesWhatItLeavesAndWhatItShowsFirst(final VillagerDatabase database, @TempDir final Path folder) throws Exception {
        final Map<String, Object> forget = command(new VillageToolsFixture(database, folder), "forget <village ID> [fingerprint]");
        final String effect = (String) forget.get("effect");
        for (final String part : List.of("Removes a village's residents and bars its beds", "it changes no block",
            "Without the fingerprint it changes nothing", "prints the fingerprint that the real call needs", "There is no undo.")) {
            assertTrue(effect.contains(part), effect);
        }
        assertFalse(forget.containsKey("operation"), "it is described, never run");
    }

    @Test
    void parkSaysWhatDoesNotComeBack(final VillagerDatabase database, @TempDir final Path folder) throws Exception {
        final String effect = (String) command(new VillageToolsFixture(database, folder), "park").get("effect");
        for (final String part : List.of("The villages stand empty until unpark, also over a restart", "Not everything comes back",
            "what players had asked of residents ends", "park status only reads")) {
            assertTrue(effect.contains(part), effect);
        }
    }

    @Test
    void unparkSaysThatWhoCannotComeBackKeepsBedAndGoodsAndIsTriedAgain(final VillagerDatabase database, @TempDir final Path folder)
        throws Exception {
        final String effect = (String) command(new VillageToolsFixture(database, folder), "unpark").get("effect");
        for (final String part : List.of("finds no safe place there stays missing", "keeps its bed and goods",
            "at least every 10 minutes while a player is online", "from try 10 on, after about an hour, at its own bed as well")) {
            assertTrue(effect.contains(part), effect);
        }
    }

    private static Map<String, Object> command(final VillageToolsFixture village, final String form) {
        return VillageToolsFixture.rows(village.catalog.describe(ToolAccess.READ), "commands").stream()
            .filter(command -> ("/epicaivillagers " + form).equals(command.get("usage"))).findFirst().orElseThrow();
    }
}
