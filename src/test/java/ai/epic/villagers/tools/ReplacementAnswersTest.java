package ai.epic.villagers.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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
 * Unit tests for the {@code replacements} operation ({@link ReplacementAnswers}): it lists what {@code /epicaivillagers status}
 * lists, says for each which rule holds it now and what the last try was refused for, and pages.
 */
@ExtendWith(VillagerTestDatabase.class)
final class ReplacementAnswersTest {
    private VillageToolsFixture village;
    private VillagerResident tam;

    @BeforeEach
    void twoResidents(final VillagerDatabase database, @TempDir final Path folder) throws Exception {
        this.village = new VillageToolsFixture(database, folder);
        this.tam = this.village.resident(4, "farmer", "Tam");
        this.village.world.time(6_000L);
    }

    private Map<String, Object> only() throws Exception {
        final Map<String, Object> answer = this.village.answer("replacements");
        assertEquals(1L, answer.get("total"));
        return VillageToolsFixture.rows(answer, "replacements").getFirst();
    }

    @Test
    void nothingOwedIsAnEmptyList() throws Exception {
        final Map<String, Object> answer = this.village.answer("replacements");
        assertEquals(0L, answer.get("total"));
        assertTrue(VillageToolsFixture.rows(answer, "replacements").isEmpty());
        assertEquals(1, this.village.command("status").size());
    }

    @Test
    void saysWhatTheStatusCommandSaysAndWhatHoldsIt() throws Exception {
        this.village.died(this.tam);
        // An operator's try passes over the cooldown and the hour, and finds no bed.
        this.village.command("run");

        final Map<String, Object> owed = this.only();

        assertEquals("- bed=" + owed.get("bedId") + " role=" + owed.get("role") + " gender=" + owed.get("gender") + " deceased=" + owed.get("deceased")
            + " replacement=" + owed.get("replacement") + " started=" + owed.get("bodyAskedFor") + " last_admission_refusal=" + owed.get("lastRefusal"),
            this.village.command("status").getLast());
        assertEquals("Tam", owed.get("deceased"));
        assertEquals(false, owed.get("sameCharacter"));
        assertEquals(this.village.village(this.tam), owed.get("villageId"));
        assertEquals("1970-01-01T00:00:00.001Z", owed.get("recordedAt"));
        assertEquals("1970-01-01T00:01:00.001Z", owed.get("eligibleAt"));
        assertTrue(((String) owed.get("lastRefusal")).startsWith("replacement_bed_missing:"), owed::toString);
        final List<Map<String, Object>> waits = VillageToolsFixture.rows(owed, "waiting");
        assertEquals(List.of("31 s are left", "the time of day is 6000 ticks"), waits.subList(0, 2).stream().map(wait -> wait.get("saw")).toList());
        assertEquals("a bed stands at that block again", waits.getLast().get("satisfiedBy"));
        assertFalse(owed.containsKey("waitingNote"));
    }

    @Test
    void aWorldThatIsNotLoadedIsTheReasonGiven() throws Exception {
        this.village.died(this.tam);
        this.village.worldLoaded = false;
        final Map<String, Object> owed = this.only();
        assertNull(VillageToolsFixture.part(owed, "bed").get("world"));
        assertTrue(VillageToolsFixture.rows(owed, "waiting").stream().anyMatch(wait -> "The bed's world must be loaded.".equals(wait.get("rule"))));
        assertNull(owed.get("lastRefusal"), "nothing was tried");
    }

    @Test
    void pagesInBedOrder() throws Exception {
        this.village.died(this.tam);
        this.village.died(this.village.resident(9, "guard", "Cleo"));
        final Map<String, Object> first = this.village.answer("replacements", "limit", 1L);
        assertEquals(2L, first.get("total"));
        assertEquals(1L, first.get("nextOffset"));
        final Map<String, Object> second = this.village.answer("replacements", "limit", 1L, "offset", 1L);
        assertFalse(second.containsKey("nextOffset"));
        final List<String> printed = this.village.command("status");
        assertTrue(printed.get(1).startsWith("- bed=" + VillageToolsFixture.rows(first, "replacements").getFirst().get("bedId") + " "), printed::toString);
        assertTrue(printed.get(2).startsWith("- bed=" + VillageToolsFixture.rows(second, "replacements").getFirst().get("bedId") + " "), printed::toString);
    }
}
