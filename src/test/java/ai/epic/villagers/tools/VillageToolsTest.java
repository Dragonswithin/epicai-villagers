package ai.epic.villagers.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for the catalog that {@link VillageTools} builds: which operations a caller is offered with which access and on
 * which lane each runs, that those with positions, player names or player IDs say for whom they are, that every one refuses
 * inputs it does not take, and that asking all of them, a plan for each change included, changes nothing in the database, in
 * Core or in the plugin's folder. What each answers or changes is tested in the test of its own class.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillageToolsTest {
    private static final List<String> OPERATIONS =
        List.of("status", "villages", "village", "residents", "resident", "replacements", "village_records");
    /** Each change with the one input it takes. */
    private static final Map<String, Map<String, Object>> CHANGES = Map.of("set_activity_log", Map.of("on", true),
        "forget_village", Map.of("village", "x"), "pardon_player", Map.of("player", "x"));

    private VillageToolsFixture village;
    private VillagerResident tam;
    private Path folder;

    @BeforeEach
    void aVillageWithALossToMakeGood(final VillagerDatabase database, @TempDir final Path folder) throws Exception {
        this.folder = folder;
        this.village = new VillageToolsFixture(database, folder);
        this.tam = this.village.resident(4, "farmer", "Tam");
        this.village.keepVillageKey(this.tam);
        this.village.died(this.village.resident(9, "guard", "Cleo"));
        this.village.runtime.works(this.tam);
    }

    @Test
    void offersSevenReadsStatusFirst() {
        final Map<String, Object> described = this.village.catalog.describe(ToolAccess.READ);

        assertEquals(YamlConfiguration.loadConfiguration(new InputStreamReader(
            VillageToolsTest.class.getResourceAsStream("/plugin.yml"), StandardCharsets.UTF_8)).getString("name"), described.get("plugin"));
        assertEquals("9.9", described.get("version"));
        final List<Map<String, Object>> operations = VillageToolsFixture.rows(described, "operations");
        assertEquals(OPERATIONS, operations.stream().map(operation -> operation.get("name")).toList());
        assertTrue(operations.stream().allMatch(operation -> "read".equals(operation.get("effect"))));
        for (final String name : List.of("villages", "village", "resident", "replacements", "village_records")) {
            assertTrue(operations.stream().filter(operation -> name.equals(operation.get("name")))
                .allMatch(operation -> ((String) operation.get("description")).contains("for the server's owner")), name);
        }
    }

    @Test
    void onlyFullAccessIsOfferedAndMayPlanTheThreeChanges() {
        final List<Map<String, Object>> offered = VillageToolsFixture.rows(this.village.catalog.describe(ToolAccess.FULL), "operations");
        assertEquals(OPERATIONS, offered.stream().map(operation -> operation.get("name")).limit(7L).toList());
        final List<Map<String, Object>> changes = offered.stream().filter(operation -> "change".equals(operation.get("effect"))).toList();
        assertEquals(List.of("set_activity_log", "forget_village", "pardon_player"),
            changes.stream().map(operation -> operation.get("name")).toList());
        for (final Map<String, Object> change : changes) {
            final String name = (String) change.get("name");
            assertEquals(List.copyOf(CHANGES.get(name).keySet()), VillageToolsFixture.texts(VillageToolsFixture.part(change, "input"), "required"));
            assertEquals(!"set_activity_log".equals(name), ((String) change.get("description")).contains("for the server's owner"), name);
            assertEquals(ToolFailure.Code.FORBIDDEN, assertThrows(ToolFailure.class,
                () -> this.village.catalog.prepare(name, CHANGES.get(name), ToolAccess.READ)).code(), name);
        }

        this.refused("on is required: ", "set_activity_log");
        this.refused("on must be true or false", "set_activity_log", "on", "on");
        this.refused("village is required: ", "forget_village");
        this.refused("Unknown input. forget_village takes village", "forget_village", "village", "x", "fingerprint", "x");
        this.refused("player is required: ", "pardon_player");
    }

    @Test
    void onlyTheSavedRecordsAreReadOffTheServerThread() throws Exception {
        final String home = this.village.village(this.tam);
        for (final String name : OPERATIONS) {
            final Map<String, Object> input = switch (name) {
                case "village", "village_records" -> Map.of("village", home);
                case "resident" -> Map.of("resident", "Tam");
                default -> Map.of();
            };
            assertEquals("village_records".equals(name) ? ToolCatalog.Lane.WORKER : ToolCatalog.Lane.SERVER,
                this.village.catalog.prepare(name, input, ToolAccess.READ).lane(), name);
        }
    }

    @Test
    void everyOperationRefusesWhatItDoesNotTake() {
        this.refused("Unknown input. status takes none", "status", "limit", 5L);
        this.refused("Unknown input. village takes village", "village", "village", "x", "limit", 5L);
        this.refused("Unknown input. resident takes resident", "resident", "resident", "Tam", "village", "x");
        for (final String paged : List.of("villages", "residents", "replacements")) {
            this.refused("limit must be a whole number from 1 to 100", paged, "limit", 0L);
            this.refused("limit must be a whole number from 1 to 100", paged, "limit", 101L);
            this.refused("limit must be a whole number from 1 to 100", paged, "limit", "all");
            this.refused("offset must be a whole number from 0 to ", paged, "offset", -1L);
            this.refused("Unknown input. " + paged + " takes ", paged, "page", 2L);
        }
        this.refused("limit must be a whole number from 1 to 100", "village_records", "village", "x", "limit", 101L);
        this.refused("village is required: ", "village_records");
        assertEquals(ToolFailure.Code.UNKNOWN_TOOL, this.village.refusal("forget", "village", "x").code());
    }

    private void refused(final String start, final String operation, final Object... input) {
        final ToolFailure refusal = this.village.refusal(operation, input);
        assertEquals(ToolFailure.Code.INVALID_INPUT, refusal.code(), operation);
        assertTrue(refusal.getMessage().startsWith(start), refusal.getMessage());
    }

    @Test
    void askingEverythingLeavesNoTrace() throws Exception {
        final String home = this.village.village(this.tam);
        final UUID player = UUID.randomUUID();
        this.village.hostility.trespass(player, home, 0L);
        final long rows = this.rowsChanged();
        final List<String> files = this.files();
        final List<VillagerResident> residents = this.village.roster.all();
        final int gone = this.village.core.actors.removed.size();

        this.village.answer("status");
        this.village.answer("villages");
        this.village.answer("village", "village", home);
        this.village.answer("residents");
        this.village.answer("resident", "resident", "Tam");
        this.village.answer("resident", "resident", "Cleo");
        this.village.answer("replacements");
        this.village.answer("village_records", "village", home);
        this.village.answer("village_records", "village", home, "table", "residents");
        this.village.plan("set_activity_log", "on", true);
        this.village.plan("forget_village", "village", home);
        this.village.plan("pardon_player", "player", player.toString());

        assertEquals(rows, this.rowsChanged(), "no row was written");
        assertEquals(1, this.village.hostility.standings().size());
        assertTrue(this.village.forgotten.barredBeds().isEmpty());
        assertEquals(files, this.files(), "no file came or went");
        assertEquals(residents, this.village.roster.all());
        assertEquals(1, this.village.replacements.pendingDebts().size());
        assertEquals(gone, this.village.core.actors.removed.size());
        assertTrue(this.village.core.mannequins.submissions.isEmpty(), "no body was asked for");
        assertTrue(this.village.core.navigation.submissions.isEmpty());
        assertTrue(this.village.core.inventory.transfers.isEmpty());
        assertTrue(this.village.core.worldActions.submissions.isEmpty());
        assertTrue(this.village.core.survey.requests.isEmpty() && this.village.core.survey.retains.isEmpty(), "Core was asked for no area");
    }

    private long rowsChanged() throws IOException {
        return this.village.database.read(connection -> {
            try (var statement = connection.createStatement(); var result = statement.executeQuery("SELECT total_changes()")) {
                result.next();
                return result.getLong(1);
            }
        });
    }

    private List<String> files() throws IOException {
        try (Stream<Path> found = Files.walk(this.folder)) {
            return found.map(Path::toString).sorted().toList();
        }
    }
}
