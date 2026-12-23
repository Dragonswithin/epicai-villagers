package ai.epic.villagers.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.WorldPosition;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.population.VillagerMissingResident;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for the {@code residents} and {@code resident} operations ({@link ResidentAnswers}): they list whom
 * {@code /epicaivillagers residents} lists and want what {@code /epicaivillagers wishes} prints; each says what it does, or
 * why that is not known; one is found by its name in any case, its ID or its actor ID; a dead one comes with the
 * replacement owed at its bed, and one an unpark could not bring back with its tries and the places the next one asks for;
 * and an unknown or ambiguous resident, role or village is refused with what to give instead.
 */
@ExtendWith(VillagerTestDatabase.class)
final class ResidentAnswersTest {
    private VillageToolsFixture village;
    private VillagerResident tam;
    private VillagerResident cleo;
    private VillagerResident bo;

    @BeforeEach
    void threeResidentsInTwoVillages(final VillagerDatabase database, @TempDir final Path folder) throws Exception {
        this.village = new VillageToolsFixture(database, folder);
        this.tam = this.village.resident(4, "farmer", "Tam");
        this.cleo = this.village.resident(9, "guard", "Cleo");
        this.bo = this.village.resident(1_000, "mason", "Bo");
        this.village.names.put(this.village.village(this.tam), "Pinehollow");
        this.village.runtime.works(this.tam);
    }

    private List<Object> named(final Object... input) throws Exception {
        return VillageToolsFixture.rows(this.village.answer("residents", input), "residents").stream().map(row -> row.get("name")).toList();
    }

    @Test
    void listsWhomTheResidentsCommandLists() throws Exception {
        final Map<String, Object> answer = this.village.answer("residents");
        final List<String> printed = this.village.command("residents");

        assertEquals("Village residents: " + answer.get("total"), printed.getFirst());
        for (final Map<String, Object> row : VillageToolsFixture.rows(answer, "residents")) {
            assertTrue(printed.stream().anyMatch(line -> line.startsWith("- " + row.get("name") + " role=" + row.get("role") + " ")), printed::toString);
        }
        final Map<String, Object> working = VillageToolsFixture.rows(answer, "residents").stream()
            .filter(row -> "Tam".equals(row.get("name"))).findFirst().orElseThrow();
        assertEquals(ToolJson.object("id", this.tam.identityId().toString(), "name", "Tam", "role", "farmer",
            "villageId", this.village.village(this.tam), "villageName", "Pinehollow", "replacementOwed", false, "missingSinceUnpark", false,
            "activity", "working", "phase", "active", "onDuty", false, "task", "field work"), working);
        final Map<String, Object> unread = VillageToolsFixture.rows(answer, "residents").stream()
            .filter(row -> "Bo".equals(row.get("name"))).findFirst().orElseThrow();
        assertNull(unread.get("activity"));
        assertEquals("resident_not_observed: The resident has no live body in a loaded world.", unread.get("activityNotKnown"));
        assertNull(unread.get("villageName"));
        assertEquals("working", answer.get("state"));
    }

    @Test
    void narrowsByVillageAndRoleAndPages() throws Exception {
        assertEquals(List.of("Bo"), this.named("village", this.village.village(this.bo)));
        assertEquals(java.util.Set.of("Tam", "Cleo"), java.util.Set.copyOf(this.named("village", "pinehollow")));
        assertEquals(List.of("Cleo"), this.named("role", "GUARD"));
        assertEquals(List.of("Tam"), this.named("village", "Pinehollow", "role", "farmer"));

        final Map<String, Object> first = this.village.answer("residents", "limit", 2L);
        assertEquals(3L, first.get("total"));
        assertEquals(2L, first.get("nextOffset"));
        final Map<String, Object> rest = this.village.answer("residents", "limit", 2L, "offset", 2L);
        assertEquals(1, VillageToolsFixture.rows(rest, "residents").size());
        assertFalse(rest.containsKey("nextOffset"));
    }

    @Test
    void aRoleOrVillageNobodyHasIsRefused() {
        final ToolFailure role = this.village.refusal("residents", "village", "Pinehollow", "role", "mason");
        assertEquals(ToolFailure.Code.NOT_FOUND, role.code());
        assertEquals("No recorded resident there has the role mason. Roles there: farmer, guard", role.getMessage());
        assertEquals(ToolFailure.Code.NOT_FOUND, this.village.refusal("residents", "village", "Nowhere").code());
    }

    @Test
    void oneResidentIsTheSameByNameIdOrActor() throws Exception {
        final Map<String, Object> answer = this.village.answer("resident", "resident", "tAM");
        assertEquals(answer, this.village.answer("resident", "resident", this.tam.identityId().toString()));
        assertEquals(answer, this.village.answer("resident", "resident", this.tam.actorId().toString()));

        assertEquals("Farmer", answer.get("roleName"));
        assertEquals("male", answer.get("gender"));
        assertEquals("standard", answer.get("schedule"));
        assertEquals("1970-01-01T00:00:01Z", answer.get("recordedAt"));
        assertEquals("working", answer.get("activity"));
        assertEquals("field work", answer.get("task"));
        assertEquals(17L, answer.get("food"));
        assertEquals(Map.of("minecraft:bread", 2L, "minecraft:dirt", 9L), answer.get("carries"));
        assertEquals(Map.of("minecraft:dirt", 4L), answer.get("setAside"));
        final Map<String, Object> body = VillageToolsFixture.part(answer, "body");
        assertEquals(List.of(true, "active", false, "world", 4L, 64L, -4L), List.of(body.get("present"), body.get("state"), body.get("inBed"),
            body.get("world"), body.get("x"), body.get("y"), body.get("z")), "whole blocks, also below zero");
        assertEquals(List.of(ToolJson.object("for", "field work", "world", "world", "worldId", this.village.world.worldId().toString(),
            "x", 4L, "y", 64L, "z", -4L)), answer.get("plans"));
        assertEquals(List.of(Map.of("rule", "By its role a farmer needs a hoe.", "saw", "it carries 0 of 1 (any hoe)",
            "satisfiedBy", "it gets 1 more: any hoe")), answer.get("waiting"));
        assertNull(answer.get("replacementOwed"));
        assertTrue(VillageToolsFixture.texts(answer, "notKnown").isEmpty());
    }

    @Test
    void itWantsWhatTheWishesCommandPrints() throws Exception {
        final Map<String, Object> want = VillageToolsFixture.rows(this.village.answer("resident", "resident", "Tam"), "wants").getFirst();

        assertEquals("- " + want.get("kind") + " " + want.get("purpose") + " " + want.get("item") + " " + want.get("held") + "/"
            + want.get("wanted") + ": " + want.get("reason"), this.village.command("wishes", "Tam").getLast());
    }

    @Test
    void oneThatNothingHoldsSaysWhichRulesWereNotRead() throws Exception {
        this.village.runtime.worksFreely(this.tam);
        final Map<String, Object> answer = this.village.answer("resident", "resident", "Tam");
        assertTrue(VillageToolsFixture.rows(answer, "waiting").isEmpty());
        assertTrue(((String) answer.get("waitingNote")).contains("A rule inside one job may"));
    }

    @Test
    void aDeadResidentComesWithTheReplacementOwedForIt() throws Exception {
        this.village.died(this.cleo);
        final Map<String, Object> answer = this.village.answer("resident", "resident", "Cleo");

        assertNull(answer.get("body"));
        assertNull(answer.get("activity"));
        assertNull(answer.get("carries"));
        assertNull(answer.get("setAside"), "not known, which is not the same as nothing");
        final Map<String, Object> owed = VillageToolsFixture.part(answer, "replacementOwed");
        assertEquals("Cleo", owed.get("deceased"));
        assertEquals("guard", owed.get("role"));
        assertFalse(VillageToolsFixture.rows(owed, "waiting").isEmpty());
        final List<String> notKnown = VillageToolsFixture.texts(answer, "notKnown");
        assertEquals(List.of("What the last full pass planned for it: resident_not_observed: No body.",
            "What it wants: resident_not_observed: No body.", "What it carries: Core has no body of it to read.",
            "Its food: Core cannot read it now."), notKnown);
        assertEquals(1L, VillageToolsFixture.rows(this.village.answer("residents"), "residents").stream()
            .filter(row -> Boolean.TRUE.equals(row.get("replacementOwed"))).count());
    }

    @Test
    void oneAnUnparkCouldNotBringBackComesWithItsTries() throws Exception {
        assertNull(this.village.answer("resident", "resident", "Cleo").get("missingSinceUnpark"));
        this.village.notBroughtBack(this.cleo, "safe_spawn_unavailable");
        final Map<String, Object> answer = this.village.answer("resident", "resident", "Cleo");

        assertNull(answer.get("body"));
        assertNull(answer.get("replacementOwed"), "she is not dead, and nobody new comes for her bed");
        final Map<String, Object> missing = VillageToolsFixture.part(answer, "missingSinceUnpark");
        assertEquals(List.of("safe_spawn_unavailable", 1L, false, 30L, false), List.of(missing.get("why"), missing.get("failedTries"),
            missing.get("triedNow"), missing.get("nextTryInSeconds"), missing.get("goodsKept")));
        assertEquals(List.of("Cleo"), VillageToolsFixture.rows(this.village.answer("residents"), "residents").stream()
            .filter(row -> Boolean.TRUE.equals(row.get("missingSinceUnpark"))).map(row -> row.get("name")).toList());
    }

    @Test
    void theNextTryOfOneMissingNamesItsPlacesInTheirOrder() {
        final String worldId = this.village.world.worldId().toString();
        final Map<String, Object> stood = ToolJson.object("place", "where it stood", "world", "world", "worldId", worldId, "x", 40, "y", 31, "z", -13);
        final Map<String, Object> bed = ToolJson.object("place", "its bed", "world", "world", "worldId", worldId, "x", 9, "y", 64, "z", 0);
        final Optional<WorldPosition> kept = Optional.of(VillagerCoreApiFixture.position(40.5D, 31.0D, -12.5D));

        final Map<String, Object> early = this.missing(3, kept, false);
        assertEquals(List.of(List.of(stood), 10, 3), List.of(early.get("returnsTo"), early.get("itsBedFromTry"), early.get("failedTries")));
        final Map<String, Object> afterAnHour = this.missing(9, kept, true);
        assertEquals(List.of(List.of(stood, bed), 10, 9),
            List.of(afterAnHour.get("returnsTo"), afterAnHour.get("itsBedFromTry"), afterAnHour.get("failedTries")));
        final Map<String, Object> placeNotKept = this.missing(1, Optional.empty(), true);
        assertEquals(List.of(List.of(bed), 1), List.of(placeNotKept.get("returnsTo"), placeNotKept.get("itsBedFromTry")));
    }

    private Map<String, Object> missing(final int failures, final Optional<WorldPosition> place, final boolean atItsBed) {
        return Answers.missing(new VillagerMissingResident(this.cleo, failures, "safe_spawn_unavailable", Instant.EPOCH, 600L, false, place,
            atItsBed, true), id -> this.village.world.world());
    }

    @Test
    void withoutARuntimeItSaysSoInsteadOfGivingNothing() throws Exception {
        this.village.running = false;
        final Map<String, Object> answer = this.village.answer("resident", "resident", "Tam");
        assertEquals("The Villagers runtime is not running, so nobody is directed.", answer.get("activityNotKnown"));
        assertEquals(List.of("Its body, plans, food, wants and what it carries: The Villagers runtime is not running, so nobody is directed."),
            VillageToolsFixture.texts(answer, "notKnown"));
        assertEquals("not_running", VillageToolsFixture.rows(answer, "waiting").getFirst().get("saw"));
        assertNull(answer.get("wants"));
        assertEquals("farmer", answer.get("role"), "the records still answer");
        assertEquals(3L, this.village.answer("residents").get("total"));
    }

    @Test
    void aTaskIsNamedOnlyWhilePassesRun() throws Exception {
        this.village.runtime.resting = true;
        final Map<String, Object> answer = this.village.answer("resident", "resident", "Tam");
        assertTrue(answer.containsKey("task"));
        assertNull(answer.get("task"), "the last full pass is old by then");
    }

    @Test
    void anUnknownOrAmbiguousResidentIsRefused() throws Exception {
        final ToolFailure unknown = this.village.refusal("resident", "resident", "Zed");
        assertEquals(ToolFailure.Code.NOT_FOUND, unknown.code());
        assertEquals("No recorded resident has that name or ID. The residents operation lists them.", unknown.getMessage());
        assertEquals(ToolFailure.Code.NOT_FOUND, this.village.refusal("resident", "resident", UUID.randomUUID().toString()).code());
        assertEquals(List.of("No resident is named Zed."), this.village.command("wishes", "Zed"), "as the command says");

        final VillagerResident other = this.village.resident(1_004, "baker", "TAM");
        final ToolFailure two = this.village.refusal("resident", "resident", "Tam");
        assertEquals(ToolFailure.Code.INVALID_INPUT, two.code());
        assertTrue(two.getMessage().startsWith("2 residents are called Tam. Give one ID: "), two.getMessage());
        assertTrue(two.getMessage().contains(this.tam.identityId() + " (farmer)"), two.getMessage());
        assertTrue(two.getMessage().contains(other.identityId() + " (baker)"), two.getMessage());
        assertTrue(this.village.refusal("resident").getMessage().startsWith("resident is required: "));
    }
}
