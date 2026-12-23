package ai.epic.villagers.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for the {@code village_records} operation ({@link RecordAnswers}): the rows saved of a village, counted by table
 * or read a page at a time, with binary values and long texts cut, and each wrong ID or table refused with what is valid.
 * That these are the dump's rows is tested in {@code ai.epic.villagers.storage.VillagerVillageRecordsTest}.
 */
@ExtendWith(VillagerTestDatabase.class)
final class RecordAnswersTest {
    private VillageToolsFixture village;
    private String home;

    @BeforeEach
    void aSavedVillage(final VillagerDatabase database, @TempDir final Path folder) throws Exception {
        this.village = new VillageToolsFixture(database, folder);
        final VillagerResident tam = this.village.resident(4, "farmer", "Tam");
        final VillagerResident cleo = this.village.resident(9, "guard", "Cleo");
        this.home = this.village.village(tam);
        this.village.keepVillageKey(tam);
        this.village.keepVillageKey(cleo);
        database.write(connection -> {
            try (var plan = connection.prepareStatement("INSERT INTO village_plans VALUES(?, X'00FF1122')");
                var name = connection.prepareStatement("INSERT INTO village_names VALUES(?, ?, 'operator')")) {
                plan.setString(1, this.home);
                plan.executeUpdate();
                name.setString(1, this.home);
                name.setString(2, "x".repeat(2_500));
                name.executeUpdate();
            }
        });
    }

    @Test
    void countsTheRowsByTable() throws Exception {
        final Map<String, Object> answer = this.village.answer("village_records", "village", this.home);

        assertEquals(this.home, answer.get("villageId"));
        assertEquals(Map.of("residents", 2L, "village_keys", 2L, "village_names", 1L, "village_plans", 1L), answer.get("rowsByTable"));
        assertTrue(VillageToolsFixture.texts(answer, "emptyTables").contains("farm_plots"));
        assertFalse(VillageToolsFixture.texts(answer, "emptyTables").contains("residents"));
        assertTrue(VillageToolsFixture.texts(answer, "notToldApartByVillage").contains("player_item_authorizations"));
    }

    @Test
    void readsOneTablePageByPage() throws Exception {
        final Map<String, Object> first = this.village.answer("village_records", "village", this.home, "table", "residents", "limit", 1L);
        assertEquals(2L, first.get("total"));
        assertEquals(1L, first.get("nextOffset"));
        assertEquals("residents", first.get("table"));
        assertEquals("Tam", VillageToolsFixture.rows(first, "rows").getFirst().get("identity_name"));
        final Map<String, Object> second = this.village.answer("village_records", "village", this.home, "table", "residents", "limit", 1L, "offset", 1L);
        assertEquals("Cleo", VillageToolsFixture.rows(second, "rows").getFirst().get("identity_name"));
        assertFalse(second.containsKey("nextOffset"));
        final Map<String, Object> empty = this.village.answer("village_records", "village", this.home, "table", "farm_plots");
        assertEquals(0L, empty.get("total"), "a table with none of its rows is an answer, not a refusal");
    }

    @Test
    void cutsWhatIsBinaryOrLong() throws Exception {
        assertTrue(VillageToolsFixture.rows(this.village.answer("village_records", "village", this.home, "table", "village_plans"), "rows")
            .getFirst().containsValue(Map.of("binaryBytes", 4L)));
        assertTrue(VillageToolsFixture.rows(this.village.answer("village_records", "village", this.home, "table", "village_names"), "rows")
            .getFirst().containsValue(ToolJson.object("textStart", "x".repeat(2_000), "characters", 2_500L)));
    }

    @Test
    void refusesWhatItCannotTellApartOrDoesNotKnow() {
        final ToolFailure nobody = this.village.refusal("village_records", "village", "Pinehollow");
        assertEquals(ToolFailure.Code.NOT_FOUND, nobody.code());
        assertEquals("Nothing is saved under that exact village ID. The villages operation lists the IDs.", nobody.getMessage());

        final ToolFailure unscoped = this.village.refusal("village_records", "village", this.home, "table", "player_item_authorizations");
        assertEquals(ToolFailure.Code.INVALID_INPUT, unscoped.code());
        assertEquals("The rows of player_item_authorizations do not say which village they are of, so they cannot be given for one.",
            unscoped.getMessage());

        final ToolFailure unknown = this.village.refusal("village_records", "village", this.home, "table", "residents; DROP TABLE residents");
        assertEquals(ToolFailure.Code.INVALID_INPUT, unknown.code());
        assertTrue(unknown.getMessage().startsWith("No table is called residents; DROP TABLE residents. Tables: "), unknown.getMessage());
        assertTrue(unknown.getMessage().contains("farm_plots, "), unknown.getMessage());
        assertEquals(List.of("Tam", "Cleo"), this.village.roster.all().stream().map(VillagerResident::identityName).sorted(java.util.Comparator.reverseOrder())
            .toList(), "and nothing was dropped");
    }
}
