package ai.epic.villagers.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.runtime.VillagerRuntimeReads;
import ai.epic.villagers.runtime.VillagerVillageAlert;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for the {@code status} operation: {@link StatusAnswer} counts what {@code /epicaivillagers status} counts, names
 * whom an unpark could not bring back as that command and {@code park status} do, and says whether the database answers, and
 * {@link RuntimeState} names each state that keeps residents from being directed with its reason, the one that stops the
 * others first.
 */
@ExtendWith(VillagerTestDatabase.class)
final class StatusAnswerTest {
    private VillageToolsFixture village;
    private VillagerResident tam;

    @BeforeEach
    void threeResidentsInTwoVillages(final VillagerDatabase database, @TempDir final Path folder) throws Exception {
        this.village = new VillageToolsFixture(database, folder);
        this.tam = this.village.resident(4, "farmer", "Tam");
        this.village.resident(8, "guard", "Cleo");
        this.village.resident(1_000, "mason", "Bo");
    }

    private void state(final String word, final String reason) throws Exception {
        final Map<String, Object> status = this.village.answer("status");
        assertEquals(word, status.get("state"));
        assertTrue(((String) status.get("why")).contains(reason), () -> status.get("why") + " should say " + reason);
    }

    @Test
    void countsWhatTheStatusCommandCounts() throws Exception {
        this.village.died(this.tam);
        final String seen = this.village.village(this.tam);
        this.village.runtime.sights.put(seen, new VillagerRuntimeReads.Sight(1, 1, Optional.of(new VillagerVillageAlert.Alarm(true, 40L))));
        this.village.runtime.onTheRoad.add(this.tam.identityId());

        final Map<String, Object> status = this.village.answer("status");
        final Map<String, Object> counts = VillageToolsFixture.part(status, "counts");

        final List<String> printed = this.village.command("status");
        assertEquals("Village residents: " + counts.get("residents") + "; pending replacements: " + counts.get("pendingReplacements")
            + "; parking: active", printed.getFirst());
        assertEquals(Map.of("villages", 2L, "residents", 3L, "pendingReplacements", 1L, "missingSinceUnpark", 0L, "observedVillages", 1L,
            "alarmedVillages", 1L, "observedResidents", 3L, "onTheRoadToAnotherVillage", 1L), counts);
        assertEquals(List.of(), status.get("missingSinceUnpark"));
        assertEquals("9.9", status.get("version"));
        assertEquals(Map.of("found", "3.53", "required", "3.52"), status.get("coreApi"));
        final Map<String, Object> passes = VillageToolsFixture.part(status, "runtime");
        assertEquals(3L, passes.get("lastPassBeganTicksAgo"));
        assertNull(passes.get("lastRestedOrParkedTicksAgo"), "never");
        assertTrue(passes.containsKey("lastRestedOrParkedTicksAgo"));
        assertEquals(Map.of("repairs", 1L, "field work", 2L), passes.get("residentsByTaskAtLastFullPass"));
        assertEquals(Map.of("active", 2L, "sleeping", 1L), passes.get("residentsByPhase"));
    }

    @Test
    void namesWhomAnUnparkCouldNotBringBackAndLeavesNoTrace(@TempDir final Path folder) throws Exception {
        this.village.core.inventory.carry(this.tam.actorId(), "minecraft:bread", 12);
        this.village.notBroughtBack(this.tam, "safe_spawn_unavailable");
        final int asked = this.village.core.mannequins.submissions.size();

        final Map<String, Object> status = this.village.answer("status");
        assertEquals(1L, VillageToolsFixture.part(status, "counts").get("missingSinceUnpark"));
        assertEquals("working", status.get("state"), "the villages run without him");
        assertEquals(List.of(ToolJson.object("id", this.tam.identityId().toString(), "name", "Tam", "role", "farmer",
            "why", "safe_spawn_unavailable", "failedTries", 1L, "since", "1970-01-01T00:00:30Z", "triedNow", false, "nextTryInSeconds", 30L,
            "returnsTo", List.of(ToolJson.object("place", "where it stood", "world", "world", "worldId", this.village.world.worldId().toString(),
                "x", 4L, "y", 64L, "z", 0L)),
            "itsBedFromTry", 10L, "goodsKept", true)), VillageToolsFixture.rows(status, "missingSinceUnpark"));

        final String line = "- missing=Tam id=" + this.tam.identityId() + " role=farmer bed=" + this.tam.bedSlotKey()
            + " returns_to=minecraft:overworld 4,64,0 why=safe_spawn_unavailable failed_tries=1 since=1970-01-01T00:00:30Z next_try=in 30 s goods=kept";
        final List<String> printed = this.village.command("status");
        assertTrue(printed.getFirst().endsWith("; parking: active; missing since an unpark: 1"), printed::toString);
        assertEquals(line, printed.getLast());
        final List<String> parkStatus = this.village.command("park", "status");
        assertEquals(line, parkStatus.getLast());
        assertTrue(parkStatus.get(1).startsWith(this.tam.identityId() + " Tam attempts=0 status=pending"), parkStatus::toString);

        assertEquals(status, this.village.answer("status"), "a look changes nothing");
        assertEquals(asked, this.village.core.mannequins.submissions.size(), "and asks Core for nobody");
    }

    @Test
    void saysWhetherTheDatabaseAnswers() throws Exception {
        final Map<String, Object> open = VillageToolsFixture.part(this.village.answer("status"), "database");
        assertEquals(true, open.get("readable"));
        assertEquals((long) this.village.database.schemaVersion(), open.get("schemaVersion"));
        assertEquals(VillagerDatabase.FILE_NAME, open.get("file"));

        this.village.database.close();
        final Map<String, Object> closed = VillageToolsFixture.part(this.village.answer("status"), "database");
        assertEquals(false, closed.get("readable"));
        assertFalse(((String) closed.get("why")).isBlank());
        assertFalse(((String) closed.get("why")).contains("/"), "no path");
    }

    @Test
    void namesAForgottenVillageWithItsBarredBeds() throws Exception {
        final String gone = this.village.village(this.tam);
        for (final VillagerResident resident : this.village.roster.all()) {
            this.village.keepVillageKey(resident);
        }
        final String preview = this.village.command("forget", gone).getLast();
        this.village.command("forget", gone, preview.substring(preview.lastIndexOf(' ') + 1));

        final Map<String, Object> status = this.village.answer("status");

        assertEquals(List.of(Map.of("id", gone, "barredBeds", 2L)), VillageToolsFixture.rows(status, "forgottenVillages"));
        assertEquals(List.of("Forgotten village " + gone + ": 2 beds barred."), this.village.command("forget", "list"));
        assertEquals(1L, VillageToolsFixture.part(status, "counts").get("residents"));
    }

    @Test
    void namesEachStateThatStopsTheVillagesWithItsReason() throws Exception {
        this.state("working", "passes run");

        this.village.runtime.resting = true;
        this.state("resting", "No player is online");

        this.village.runtime.passes = VillageToolsFixture.Runtime.passes(OptionalLong.of(5L), OptionalLong.of(15L), OptionalLong.empty(), 4L);
        this.state("failing", "began 5 ticks ago and did not run through; 4 failed since the start");
        this.village.runtime.passes = VillageToolsFixture.Runtime.passes(OptionalLong.of(900L), OptionalLong.of(900L), OptionalLong.empty(), 0L);
        this.state("failing", "began 900 ticks ago and none has begun since");
        this.village.runtime.passes = VillageToolsFixture.Runtime.passes(OptionalLong.empty(), OptionalLong.empty(), OptionalLong.empty(), 0L);
        this.state("starting", "No pass has begun");

        this.village.parking.park(List::of);
        this.state("parked", "until /epicaivillagers unpark");
        this.village.parking.unpark();
        this.state("restoring", "are being put back");

        this.village.running = false;
        this.state("not_running", "runtime is not running");
        final Map<String, Object> status = this.village.answer("status");
        assertNull(status.get("runtime"));
        assertFalse(VillageToolsFixture.part(status, "counts").containsKey("observedVillages"), "nobody can say");
    }
}
