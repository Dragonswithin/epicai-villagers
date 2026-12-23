package ai.epic.villagers.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.runtime.VillagerFarmWorkCoordinator;
import ai.epic.villagers.runtime.VillagerRuntimeReads;
import ai.epic.villagers.runtime.VillagerVillageAlert;
import ai.epic.villagers.runtime.VillagerVillageFood;
import ai.epic.villagers.runtime.VillagerVillagePlans;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for the {@code villages} and {@code village} operations ({@link VillageAnswers}, {@link VillageIndex}): a village
 * is listed from its recorded residents whether or not anyone observes it, says why it is not awake, is found by its ID or
 * by its name in any case, and tells what it has and has to do with everything not read named; a wrong, ambiguous or
 * forgotten village is refused with what to give instead.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillageAnswersTest {
    private VillageToolsFixture village;
    private VillagerResident tam;
    private String home;
    private String far;

    @BeforeEach
    void twoVillages(final VillagerDatabase database, @TempDir final Path folder) throws Exception {
        this.village = new VillageToolsFixture(database, folder);
        this.tam = this.village.resident(4, "farmer", "Tam");
        this.village.resident(9, "guard", "Cleo");
        this.home = this.village.village(this.tam);
        this.far = this.village.village(this.village.resident(1_000, "mason", "Bo"));
        this.village.names.put(this.home, "Pinehollow");
        this.village.runtime.sights.put(this.home, new VillagerRuntimeReads.Sight(2, 1, Optional.empty()));
    }

    /** What the behaviours know of the first village: one chest of two read, one body of two, half its fields. */
    private void works(final Optional<VillagerVillagePlans.Status> plan, final Optional<List<String>> plots, final OptionalInt trees) {
        this.village.runtime.work.put(this.home, new VillagerRuntimeReads.VillageWork(new TreeMap<>(Map.of("active", 1, "sleeping", 1)), 1,
            new VillagerVillageFood(2, 1, 0, 1, 1, 0, 0, 3, 7, 12, 2, 1, new VillagerFarmWorkCoordinator.FieldCounts(20, 18, 10, 6, 1, 2, 1),
                2, 1, 1, 0, 0, 5, 4, "hands: 1 ripe cells wait to be harvested"),
            Map.of(new ItemKey("minecraft:bread"), 7, new ItemKey("minecraft:wheat"), 12), plan.map(VillagerVillagePlans.Status::pieces).orElse(0),
            plan, 9, 3, Set.of(new ItemKey("minecraft:oak_planks"), new ItemKey("minecraft:dirt")),
            List.of(new VillagerRuntimeReads.Pit(30, 64, 31, 5, 400, false)), Optional.empty(), Optional.of("  its plots wait for a frame block"),
            plots, trees, new TreeMap<>(Map.of("hoe", 1)), 1));
    }

    @Test
    void listsEveryVillageAndWhyOneIsNotAwake() throws Exception {
        final Map<String, Object> answer = this.village.answer("villages");
        assertEquals(2L, answer.get("total"));
        assertFalse(answer.containsKey("nextOffset"));
        assertEquals("working", answer.get("state"));
        final Map<String, Object> pinehollow = VillageToolsFixture.rows(answer, "villages").stream()
            .filter(row -> this.home.equals(row.get("id"))).findFirst().orElseThrow();
        assertEquals("Pinehollow", pinehollow.get("name"));
        assertEquals("world", pinehollow.get("world"));
        assertEquals(this.village.world.worldId().toString(), pinehollow.get("worldId"));
        assertEquals(List.of(7L, 64L, 0L), List.of(pinehollow.get("x"), pinehollow.get("y"), pinehollow.get("z")), "the middle of its beds");
        assertEquals(List.of(2L, 0L, 2L, 1L), List.of(pinehollow.get("population"), pinehollow.get("pendingReplacements"),
            pinehollow.get("observedResidents"), pinehollow.get("activeResidents")));
        assertEquals(true, pinehollow.get("awake"));
        assertFalse(pinehollow.containsKey("notAwakeBecause"));
        assertEquals("none", pinehollow.get("alarm"));

        final Map<String, Object> unseen = VillageToolsFixture.rows(answer, "villages").stream()
            .filter(row -> this.far.equals(row.get("id"))).findFirst().orElseThrow();
        assertNull(unseen.get("name"));
        assertEquals(1L, unseen.get("population"));
        assertEquals(false, unseen.get("awake"));
        assertTrue(((String) unseen.get("notAwakeBecause")).startsWith("Nobody is directed there: none of its residents has a living body"));
        assertNull(unseen.get("alarm"), "nobody can say");
    }

    @Test
    void aWorldThatIsNotLoadedAndAnOwedReplacementAreSaid() throws Exception {
        this.village.worldLoaded = false;
        this.village.died(this.tam);
        final Map<String, Object> pinehollow = this.village.answer("village", "village", this.home);
        assertNull(pinehollow.get("world"));
        assertEquals(this.village.world.worldId().toString(), pinehollow.get("worldId"));
        assertEquals(1L, pinehollow.get("pendingReplacements"));
        assertEquals(2L, pinehollow.get("population"), "a dead resident keeps its place until its replacement lives");
    }

    @Test
    void pagesTheVillagesInIdOrder() throws Exception {
        final Map<String, Object> first = this.village.answer("villages", "limit", 1L);
        assertEquals(2L, first.get("total"));
        assertEquals(1L, first.get("nextOffset"));
        final Map<String, Object> second = this.village.answer("villages", "limit", 1L, "offset", first.get("nextOffset"));
        assertFalse(second.containsKey("nextOffset"));
        assertEquals(List.of(this.home, this.far).stream().sorted().toList(), java.util.stream.Stream.of(first, second)
            .map(page -> VillageToolsFixture.rows(page, "villages").getFirst().get("id")).toList());
        final Map<String, Object> past = this.village.answer("villages", "offset", 5L);
        assertTrue(VillageToolsFixture.rows(past, "villages").isEmpty());
        assertFalse(past.containsKey("nextOffset"));
    }

    @Test
    void oneVillageTellsWhatItHasAndHasToDo() throws Exception {
        this.works(Optional.of(new VillagerVillagePlans.Status(6, 5, 3, 14, 11)),
            Optional.of(List.of("  unbuilt minecraft:wheat plot at 40,64,0")), OptionalInt.of(12));
        this.village.runtime.sights.put(this.home,
            new VillagerRuntimeReads.Sight(2, 1, Optional.of(new VillagerVillageAlert.Alarm(false, 90L))));
        this.village.bedless.add(this.tam);

        final Map<String, Object> answer = this.village.answer("village", "village", "pineHOLLOW");

        assertEquals(this.home, answer.get("id"));
        assertEquals("threats", answer.get("alarm"));
        assertEquals(90L, answer.get("alarmHoldsForTicks"));
        assertEquals(Map.of("farmer", 1L, "guard", 1L), answer.get("residentsByRole"));
        assertEquals(Map.of("active", 1L, "sleeping", 1L), answer.get("residentsByPhase"));
        assertEquals(1L, answer.get("guardsOnDuty"));
        final Map<String, Object> beds = VillageToolsFixture.part(answer, "beds");
        assertEquals(2L, beds.get("recorded"));
        assertEquals(1L, beds.get("residentsWithoutBed"));
        final Map<String, Object> without = VillageToolsFixture.rows(beds, "withoutBed").getFirst();
        assertEquals("Tam", without.get("resident"));
        assertEquals(this.tam.identityId().toString(), without.get("residentId"));
        assertEquals(4L, without.get("x"));

        assertEquals(Map.of("chests", 2L, "chestsNotLoaded", 1L, "itemKinds", 2L,
            "items", Map.of("minecraft:wheat", 12L, "minecraft:bread", 7L)), answer.get("stores"));
        final Map<String, Object> food = VillageToolsFixture.part(answer, "food");
        assertEquals("hands: 1 ripe cells wait to be harvested", food.get("lacksFirst"));
        assertEquals(Map.of("cells", 20L, "nearVillageHeight", 18L, "loaded", 10L, "sown", 6L, "ripe", 1L, "open", 2L, "trampled", 1L),
            food.get("fields"));
        final Map<String, Object> work = VillageToolsFixture.part(answer, "openWork");
        assertEquals(Map.of("pieces", 6L, "keptUp", 5L, "houses", 3L, "missingBlocks", 14L, "repairableNow", 11L), work.get("buildings"));
        assertEquals(Map.of("cellsToMend", 9L, "startableNow", 3L), work.get("ground"));
        assertEquals(List.of("minecraft:dirt", "minecraft:oak_planks"), work.get("itemsForRepairs"));
        assertEquals(Map.of("laidOut", 2L, "built", 1L, "waitsForFrame", "its plots wait for a frame block",
            "unbuilt", List.of("unbuilt minecraft:wheat plot at 40,64,0")), work.get("farmPlots"));
        assertEquals(List.of(Map.of("x", 30L, "y", 64L, "z", 31L, "cellsDone", 5L, "cells", 400L, "spent", false)), work.get("pits"));
        assertNull(work.get("wall"));
        assertEquals(12L, work.get("trees"));
        assertEquals(Map.of("hoe", 1L), work.get("toolsLacked"));
        assertEquals(List.of(
            "The tools that 1 of its residents lack: their wishlists cannot be read now.",
            "What 1 of its 2 chests hold: their chunks are not loaded.",
            "What 1 of its residents carry: Core has no body to read.",
            "How 10 of its 20 field cells stand: their chunks are not loaded."
        ), VillageToolsFixture.texts(answer, "notKnown"));
    }

    @Test
    void whatWasNeverReadIsNamedAndNotCalledNothing() throws Exception {
        this.works(Optional.empty(), Optional.empty(), OptionalInt.empty());
        final Map<String, Object> answer = this.village.answer("village", "village", this.home);
        final Map<String, Object> work = VillageToolsFixture.part(answer, "openWork");
        assertEquals(Map.of("pieces", 0L), work.get("buildings"));
        assertNull(work.get("trees"));
        assertNull(VillageToolsFixture.part(work, "farmPlots").get("unbuilt"));
        final List<String> notKnown = VillageToolsFixture.texts(answer, "notKnown");
        assertTrue(notKnown.contains("What its buildings miss: no building plan of it is recorded yet."), notKnown::toString);
        assertTrue(notKnown.contains("What its unbuilt farm plots lack: the chunk at its centre is not loaded."), notKnown::toString);
        assertTrue(notKnown.contains("Its trees: its woods have not been read yet."), notKnown::toString);
        assertFalse(answer.containsKey("alarmHoldsForTicks"));
    }

    @Test
    void aVillageNobodyObservesStillAnswersFromItsRecords() throws Exception {
        final Map<String, Object> unseen = this.village.answer("village", "village", this.far);
        assertEquals(Map.of("mason", 1L), unseen.get("residentsByRole"));
        assertFalse(unseen.containsKey("stores"));
        assertEquals(List.of("Its stores, food, alarm and open work: none of its residents has a living body that Core reports in a loaded world."),
            VillageToolsFixture.texts(unseen, "notKnown"));

        this.village.running = false;
        final Map<String, Object> stopped = this.village.answer("village", "village", this.home);
        assertEquals(false, stopped.get("awake"));
        assertEquals("The Villagers runtime is not running, so nobody is directed.", stopped.get("notAwakeBecause"));
        assertEquals(List.of("Its stores, food, alarm and open work: The Villagers runtime is not running, so nobody is directed."),
            VillageToolsFixture.texts(stopped, "notKnown"));
    }

    @Test
    void aRestingVillageIsNotAwakeThoughItWasObserved() throws Exception {
        this.village.runtime.resting = true;
        final Map<String, Object> answer = this.village.answer("villages");
        assertEquals("resting", answer.get("state"));
        final Map<String, Object> pinehollow = VillageToolsFixture.rows(answer, "villages").stream()
            .filter(row -> this.home.equals(row.get("id"))).findFirst().orElseThrow();
        assertEquals(false, pinehollow.get("awake"));
        assertEquals(answer.get("why"), pinehollow.get("notAwakeBecause"));
        assertEquals(2L, pinehollow.get("observedResidents"));
    }

    @Test
    void aWrongOrAmbiguousVillageIsRefusedWithWhatToGiveInstead() {
        final ToolFailure unknown = this.village.refusal("village", "village", "Nowhere");
        assertEquals(ToolFailure.Code.NOT_FOUND, unknown.code());
        assertEquals("No village of recorded residents has that ID or name. The villages operation lists them.", unknown.getMessage());

        this.village.names.put(this.far, "pinehollow");
        final ToolFailure two = this.village.refusal("village", "village", "Pinehollow");
        assertEquals(ToolFailure.Code.INVALID_INPUT, two.code());
        assertTrue(two.getMessage().startsWith("2 villages are called Pinehollow. Give one ID: "), two.getMessage());
        assertTrue(two.getMessage().contains(this.home) && two.getMessage().contains(this.far), two.getMessage());

        final ToolFailure none = this.village.refusal("village");
        assertEquals(ToolFailure.Code.INVALID_INPUT, none.code());
        assertTrue(none.getMessage().startsWith("village is required: "), none.getMessage());
    }

    @Test
    void aForgottenVillageIsToldFromOneThatNeverWas() throws Exception {
        for (final VillagerResident resident : this.village.roster.all()) {
            this.village.keepVillageKey(resident);
        }
        final String preview = this.village.command("forget", this.home).getLast();
        this.village.command("forget", this.home, preview.substring(preview.lastIndexOf(' ') + 1));

        final ToolFailure gone = this.village.refusal("village", "village", this.home);
        assertEquals(ToolFailure.Code.NOT_FOUND, gone.code());
        assertEquals("That village was forgotten by an operator: nobody lives in it and 2 of its beds take nobody.", gone.getMessage());
        assertEquals(1L, this.village.answer("villages").get("total"));
    }
}
