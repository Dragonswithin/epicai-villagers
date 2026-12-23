package ai.epic.villagers.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for the change {@code forget_village} ({@link ForgetVillageChange}): the plan names who leaves for which village,
 * who is removed and why, the replacements and debts that go with them, and that nothing can undo it, and touches nothing;
 * applied, exactly that happens, as with {@code /epicaivillagers forget} and its fingerprint. Without the second agreement,
 * for an unknown or already forgotten village, and after a newcomer, a new debt or a lost destination nothing is done. A
 * journey that does not begin is never reported as made, and beds that the database does not take leave everyone where they
 * are. The plan of a village of 200 counts them all, lists first who is lost, stays well under what the connector lets
 * through, and is refused also after a change among those it does not list.
 */
@ExtendWith(VillagerTestDatabase.class)
final class ForgetVillageChangeTest {
    private static final String CHANGE = "forget_village";
    private static final UUID STEVE = new UUID(0L, 1L);
    private static final UUID UNKNOWN = new UUID(0L, 2L);

    private VillageToolsFixture village;
    private VillagerResident tam;
    private VillagerResident una;
    private VillagerResident bo;
    private VillagerResident cleo;
    private VillagerResident hal;
    private String oakham;
    private String birch;

    /** Oakham: Tam and Una can go to Birch, where Hal lives; Bo is on a trip, and Cleo is dead with a replacement owed. */
    @BeforeEach
    void aVillageWithAWayOutForSome(final VillagerDatabase database, @TempDir final Path folder) throws Exception {
        this.village = new VillageToolsFixture(database, folder);
        this.tam = this.village.resident(0, "farmer", "Tam");
        this.una = this.village.resident(4, "guard", "Una");
        this.cleo = this.village.resident(8, "farmer", "Cleo");
        this.bo = this.village.resident(12, "trader", "Bo");
        this.hal = this.village.resident(500, "farmer", "Hal");
        for (final VillagerResident resident : this.village.roster.all()) {
            this.village.keepVillageKey(resident);
        }
        this.oakham = this.village.village(this.tam);
        this.birch = this.village.village(this.hal);
        this.village.names.put(this.oakham, "Oakham");
        this.village.names.put(this.birch, "Birch");
        this.village.players.put("Steve", STEVE);
        this.village.owes(this.bo, STEVE, "minecraft:emerald", 3);
        this.village.owes(this.bo, UNKNOWN, "minecraft:bread", 2);
        this.village.owes(this.tam, STEVE, "minecraft:bread", 1);
        this.village.onTrips.add(this.bo.actorId());
        this.village.died(this.cleo);
        this.village.look();
    }

    private Map<String, Object> plan() throws Exception {
        return this.village.plan(CHANGE, "village", this.oakham);
    }

    private ToolFailure refused(final Map<String, Object> plan) {
        return assertThrows(ToolFailure.class, () -> this.village.agree(plan, CHANGE, "village", this.oakham));
    }

    private void nothingWasDone(final List<VillagerResident> residents) {
        assertEquals(residents, this.village.roster.all());
        assertEquals(Map.of(), this.village.forgotten.barredBeds());
        assertTrue(this.village.core.actors.rekeys.isEmpty());
        assertTrue(this.village.roads.lines().isEmpty());
        assertEquals(1, this.village.replacements.pendingDebts().size());
    }

    /** Does something and adds what the plugin logs meanwhile. */
    private static <T> T logging(final List<String> log, final Callable<T> action) throws Exception {
        final Handler listener = new Handler() {
            @Override public void publish(final LogRecord written) {
                log.add(written.getMessage());
            }

            @Override public void flush() {
            }

            @Override public void close() {
            }
        };
        final Logger logger = Logger.getLogger(VillageToolsFixture.LOG);
        logger.addHandler(listener);
        try {
            return action.call();
        } finally {
            logger.removeHandler(listener);
        }
    }

    private static Map<String, Object> counts(final long removed, final long leaving, final long replacements, final long debts) {
        return Map.of("removedForGood", removed, "leaving", leaving, "replacementsOwed", replacements, "debtsToPlayers", debts);
    }

    /**
     * A village of 200 beds, R0 to R199. R0 to R59 died and R60 to R119 are traders on a trip, so 120 would be lost; the rest
     * can go to Birch. R60 to R99 owe Steve three things each and R120 to R129 one.
     */
    private List<VillagerResident> large() throws Exception {
        final List<VillagerResident> all = new ArrayList<>();
        for (int number = 0; number < 200; number++) {
            all.add(this.village.resident(5_000 + number, number < 60 ? "farmer" : "trader", "R" + number));
        }
        for (final VillagerResident resident : all) {
            this.village.keepVillageKey(resident);
        }
        for (final VillagerResident trader : all.subList(60, 100)) {
            this.village.owes(trader, STEVE, "minecraft:emerald", 3);
            this.village.owes(trader, STEVE, "minecraft:bread", 2);
            this.village.owes(trader, UNKNOWN, "minecraft:stick", 1);
        }
        for (final VillagerResident leaving : all.subList(120, 130)) {
            this.village.owes(leaving, STEVE, "minecraft:bread", 1);
        }
        all.subList(60, 120).forEach(trader -> this.village.onTrips.add(trader.actorId()));
        this.village.look();
        all.subList(0, 60).forEach(this.village::died);
        return all;
    }

    private static Map<String, Object> row(final VillagerResident resident, final String goesTo, final String goesToName, final String removedBecause) {
        final Map<String, Object> row = new HashMap<>();
        row.put("id", resident.identityId().toString());
        row.put("name", resident.identityName());
        row.put("role", resident.owner().professionId());
        row.put("goesTo", goesTo);
        row.put("goesToName", goesToName);
        row.put("removedBecause", removedBecause);
        return row;
    }

    @Test
    void thePlanSaysWhatBecomesOfEveryoneAndTouchesNothing() throws Exception {
        final List<VillagerResident> residents = this.village.roster.all();

        final Map<String, Object> plan = this.plan();

        assertEquals("Forgets Oakham (" + this.oakham + "). Its 4 beds, and any within 80 blocks that no other village has, take nobody any "
            + "more; no block changes. Leaving with all they carry and owe, to live as guests until they have a bed: 2 for Birch (" + this.birch
            + "). Removed for good with everything they carry: Bo (away on a trader's trip); Cleo (dead). Nobody comes any more to replace Cleo. "
            + "What the removed owe players is dropped: 2 debts, listed under debtsToPlayers. The village's saved records are deleted at the "
            + "next server start. Only the beds can be freed again, with /epicaivillagers forget restore " + this.oakham + ".", plan.get("effect"));
        assertEquals("Nothing can undo this.", plan.get("undo"));
        assertEquals(true, plan.get("permanent"));
        final Map<String, Object> before = VillageToolsFixture.part(plan, "before");
        assertEquals(this.oakham, before.get("villageId"));
        assertEquals("Oakham", before.get("villageName"));
        assertEquals(4L, before.get("beds"));
        assertEquals(0L, before.get("bedsThatTakeNobody"));
        assertEquals("kept", before.get("savedRecords"));
        assertEquals(counts(2, 2, 1, 2), before.get("counts"));
        assertEquals(List.of(row(this.bo, null, null, "away on a trader's trip"), row(this.cleo, null, null, "dead"),
            row(this.tam, this.birch, "Birch", null), row(this.una, this.birch, "Birch", null)), before.get("residents"),
            "who is lost first, then who leaves, both in bed order");
        assertEquals(List.of(Map.of("deceased", "Cleo", "replacement",
            this.village.replacements.pendingDebts().getFirst().replacementName())), before.get("replacementsOwed"));
        final String bo = this.bo.identityId().toString();
        assertEquals(List.of(
            Map.of("residentId", bo, "resident", "Bo", "playerId", STEVE.toString(), "player", "Steve", "item", "minecraft:emerald", "amount", 3L),
            Map.of("residentId", bo, "resident", "Bo", "playerId", UNKNOWN.toString(), "player", UNKNOWN.toString(), "item", "minecraft:bread",
                "amount", 2L)), before.get("debtsToPlayers"), "without Tam's, who takes it along");
        assertEquals(List.of(), before.get("notListed"));
        this.nothingWasDone(residents);
    }

    @Test
    void appliedEveryoneFaresAsThePlanSaid() throws Exception {
        final Map<String, Object> plan = this.plan();

        final Map<String, Object> done = this.village.agree(plan, CHANGE, "village", this.oakham);

        assertEquals(plan.get("before"), done.get("before"));
        assertEquals("Nothing can undo this.", done.get("undo"));
        final Map<String, Object> after = VillageToolsFixture.part(done, "after");
        assertEquals(VillageToolsFixture.part(plan, "before").keySet(), after.keySet());
        assertEquals(4L, after.get("bedsThatTakeNobody"));
        assertEquals(counts(0, 0, 0, 0), after.get("counts"));
        assertEquals(List.of(), after.get("residents"));
        assertEquals(List.of(), after.get("replacementsOwed"));
        assertEquals(List.of(), after.get("debtsToPlayers"));
        assertEquals("deleted at the next server start", after.get("savedRecords"));

        assertEquals(List.of("Hal", "Tam", "Una"), this.village.roster.all().stream().map(VillagerResident::identityName).sorted().toList());
        for (final VillagerResident gone : List.of(this.tam, this.una)) {
            final VillagerResident guest = this.village.roster.all().stream()
                .filter(resident -> resident.identityId().equals(gone.identityId())).findFirst().orElseThrow();
            assertEquals(gone.actorId(), guest.actorId(), "the same body");
            assertEquals(this.birch, this.village.village(guest));
            assertTrue(this.village.roads.relocating(gone.identityId()));
        }
        assertEquals(List.of(this.cleo.actorId(), this.bo.actorId()), this.village.core.actors.removed, "the dead one's body was gone before");
        assertTrue(this.village.replacements.pendingDebts().isEmpty());
        assertEquals(List.of(Map.of("id", this.oakham, "barredBeds", 4L)), this.village.answer("status").get("forgottenVillages"));
    }

    @Test
    void withoutTheSecondAgreementNothingIsDoneAndThePlanIsUsedUp() throws Exception {
        final List<VillagerResident> residents = this.village.roster.all();
        final Map<String, Object> plan = this.plan();

        final ToolFailure refused = assertThrows(ToolFailure.class, () -> this.village.apply(plan, CHANGE, "village", this.oakham));

        assertEquals(ToolFailure.Code.INVALID_INPUT, refused.code());
        assertTrue(refused.getMessage().startsWith("Nothing can undo this change, so nothing was done."), refused.getMessage());
        this.nothingWasDone(residents);
        assertEquals(ToolFailure.Code.NOT_FOUND, this.refused(plan).code());
        this.nothingWasDone(residents);
    }

    @Test
    void refusesAVillageThatIsNotKeptAndOneThatIsForgottenAlready() throws Exception {
        for (final String none : List.of("Oakham", this.oakham + "0")) {
            final ToolFailure refused = assertThrows(ToolFailure.class, () -> this.village.plan(CHANGE, "village", none));
            assertEquals(ToolFailure.Code.NOT_FOUND, refused.code());
            assertTrue(refused.getMessage().contains("The villages operation gives the exact ID"), refused.getMessage());
        }
        this.village.agree(this.plan(), CHANGE, "village", this.oakham);

        final ToolFailure again = assertThrows(ToolFailure.class, this::plan);

        assertEquals(ToolFailure.Code.REFUSED, again.code());
        assertEquals("That village is forgotten already: 4 of its beds take nobody. /epicaivillagers forget restore " + this.oakham
            + " frees them, and brings nobody back.", again.getMessage());
        this.village.command("forget", "restore", this.oakham);
        assertTrue(((String) this.plan().get("effect")).contains("Nobody lives there."), "freed beds can be given up again");
    }

    @Test
    void whatMovedInBetweenRefusesThePlan() throws Exception {
        final Map<String, Object> beforeADebt = this.plan();
        this.village.owes(this.bo, STEVE, "minecraft:stick", 1);
        assertEquals(ToolFailure.Code.CHANGED, this.refused(beforeADebt).code());

        // Birch loses its last body: the beds, the residents and so the fingerprint are the same, but nobody has a place to go.
        final Map<String, Object> beforeTheLoss = this.plan();
        this.village.core.actors.remove(VillagerOwnership.PLUGIN_KEY, this.hal.actorId());
        this.village.look();
        assertEquals(ToolFailure.Code.CHANGED, this.refused(beforeTheLoss).code());
        final Map<String, Object> afterTheLoss = this.plan();
        assertEquals(VillageToolsFixture.part(beforeTheLoss, "before").get("fingerprint"),
            VillageToolsFixture.part(afterTheLoss, "before").get("fingerprint"));
        assertTrue(((String) afterTheLoss.get("effect")).contains("Removed for good with everything they carry: Tam and Una (no other village of "
            + "that world has a resident with a living body now); Bo (away on a trader's trip); Cleo (dead)."), afterTheLoss::toString);

        final Map<String, Object> beforeANewcomer = this.plan();
        this.village.keepVillageKey(this.village.resident(16, "farmer", "New"));
        final List<VillagerResident> residents = this.village.roster.all();
        assertEquals(ToolFailure.Code.CHANGED, this.refused(beforeANewcomer).code());
        this.nothingWasDone(residents);
    }

    @Test
    void theCommandSaysAndDoesTheSame() throws Exception {
        final String fingerprint = (String) VillageToolsFixture.part(this.plan(), "before").get("fingerprint");

        final List<String> preview = this.village.command("forget", this.oakham);

        assertTrue(preview.getFirst().contains("4 beds would be barred from ever taking a resident. 2 residents would travel the traders' road and "
            + "live as guests until they have a bed: [Tam to " + this.birch + ", Una to " + this.birch + "]."), preview.getFirst());
        assertTrue(preview.get(1).startsWith("2 residents would be removed: [Bo (away on a trader's trip), Cleo (dead)]."), preview.get(1));
        assertTrue(preview.get(1).contains("2 debts of removed residents to players would be dropped"), preview.get(1));
        assertEquals("Nothing has changed. To do it: forget " + this.oakham + " " + fingerprint, preview.getLast());

        final List<String> done = this.village.command("forget", this.oakham, fingerprint);

        assertTrue(done.getFirst().startsWith("Forgot village " + this.oakham + ": barred 4 beds. 2 residents set out"), done.getFirst());
        assertTrue(done.get(1).startsWith("2 residents were removed: [Bo (away on a trader's trip), Cleo (dead)]; 2 debts to players dropped."),
            done.get(1));
        assertEquals(ToolFailure.Code.REFUSED, assertThrows(ToolFailure.class, this::plan).code());
    }

    @Test
    void aJourneyThatDoesNotBeginIsNeverReportedAsMade() throws Exception {
        final Map<String, Object> plan = this.plan();
        this.village.core.actors.rekeyFails = true;
        final List<String> log = new ArrayList<>();

        final ToolFailure broken = logging(log, () -> this.refused(plan));

        assertEquals(ToolFailure.Code.FAILED, broken.code());
        assertTrue(broken.getMessage().contains("part of it may be done"), broken.getMessage());
        assertTrue(log.stream().anyMatch(line -> line.contains("4 removed [Tam (its journey could not begin; the log says why), Bo (away")), log::toString);
        assertEquals(List.of("Hal"), this.village.roster.all().stream().map(VillagerResident::identityName).toList(), "as the command does it");
        assertEquals(Map.of(this.oakham, 4), this.village.forgotten.barredBeds());
    }

    @Test
    void bedsThatTheDatabaseDoesNotTakeLeaveEveryoneWhereTheyAre() throws Exception {
        final List<VillagerResident> residents = this.village.roster.all();
        final Map<String, Object> plan = this.plan();
        this.village.database.write(connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE TRIGGER no_room BEFORE INSERT ON forgotten_beds BEGIN SELECT RAISE(ABORT, 'no room'); END");
            }
        });

        assertEquals(ToolFailure.Code.FAILED, this.refused(plan).code());

        this.nothingWasDone(residents);
        assertEquals(plan.get("before"), this.plan().get("before"));
        this.village.database.close();
        assertThrows(IOException.class, this::plan);
    }

    @Test
    void aLargeVillageIsCountedInFullAndListedAsFarAsItFits() throws Exception {
        final List<VillagerResident> all = this.large();
        final String id = this.village.village(all.getFirst());

        final Map<String, Object> plan = this.village.plan(CHANGE, "village", id);

        final int characters = ToolJson.write(plan).length();
        assertTrue(characters < ToolMcp.MAX_READ / 2, "a plan of " + characters + " characters");
        final Map<String, Object> before = VillageToolsFixture.part(plan, "before");
        assertEquals(200L, before.get("beds"));
        assertEquals(counts(120, 80, 60, 120), before.get("counts"));
        final List<Map<String, Object>> residents = VillageToolsFixture.rows(before, "residents");
        assertEquals(all.subList(0, 50).stream().map(VillagerResident::identityName).toList(),
            residents.stream().map(resident -> resident.get("name")).toList(), "only who is lost, in bed order");
        assertTrue(residents.stream().allMatch(resident -> resident.get("removedBecause") != null), residents::toString);
        assertEquals(50, VillageToolsFixture.rows(before, "replacementsOwed").size());
        assertEquals(50, VillageToolsFixture.rows(before, "debtsToPlayers").size());
        assertEquals(List.of("150 more residents, 70 of them removed for good. The residents operation with this village's ID lists everyone.",
            "10 more replacements owed. The replacements operation lists them with those of other villages.",
            "70 more dropped debts. The village_records operation with this village's ID and the table obligations lists them, with what those "
                + "who leave owe."), before.get("notListed"));
        final String effect = (String) plan.get("effect");
        assertTrue(effect.contains("80 for Birch (" + this.birch + ")"), effect);
        assertTrue(effect.contains("R11 and 48 more (dead); R60, "), effect);
        assertTrue(effect.contains("R71 and 48 more (away on a trader's trip)."), effect);
        assertTrue(effect.contains("What the removed owe players is dropped: 120 debts, the first 50 listed under debtsToPlayers."), effect);

        // The reads it names do have the rest.
        assertEquals(200L, this.village.answer("residents", "village", id).get("total"));
        assertEquals(61L, this.village.answer("replacements").get("total"), "with Cleo's");
        assertEquals(130L, this.village.answer("village_records", "village", id, "table", "obligations").get("total"));
    }

    @Test
    void aChangeAmongThoseNotListedRefusesThePlan() throws Exception {
        final List<VillagerResident> all = this.large();
        final String id = this.village.village(all.getFirst());
        final List<VillagerResident> residents = this.village.roster.all();
        final Map<String, Object> plan = this.village.plan(CHANGE, "village", id);
        final Map<String, Object> before = VillageToolsFixture.part(plan, "before");

        // A trader comes home and another one leaves: neither is listed, neither owes anything, and every count is the same.
        this.village.onTrips.remove(all.get(119).actorId());
        this.village.onTrips.add(all.get(199).actorId());

        final Map<String, Object> now = this.village.plan(CHANGE, "village", id);
        final Map<String, Object> after = VillageToolsFixture.part(now, "before");
        assertEquals(plan.get("effect"), now.get("effect"));
        assertEquals(List.of("fingerprintOfAll"), before.keySet().stream().filter(part -> !Objects.equals(before.get(part), after.get(part)))
            .toList(), "nothing else shows it");
        final ToolFailure refused = assertThrows(ToolFailure.class, () -> this.village.agree(plan, CHANGE, "village", id));
        assertEquals(ToolFailure.Code.CHANGED, refused.code());
        assertEquals(residents, this.village.roster.all());
        assertEquals(Map.of(), this.village.forgotten.barredBeds());
    }

    @Test
    void aLargeVillageIsForgottenAsPlannedAndTheLogKeepsEveryDebt() throws Exception {
        final List<VillagerResident> all = this.large();
        final String id = this.village.village(all.getFirst());
        final Map<String, Object> plan = this.village.plan(CHANGE, "village", id);
        final List<String> log = new ArrayList<>();

        final Map<String, Object> done = logging(log, () -> this.village.agree(plan, CHANGE, "village", id));

        assertEquals(plan.get("before"), done.get("before"));
        assertEquals(counts(0, 0, 0, 0), VillageToolsFixture.part(done, "after").get("counts"));
        final String line = log.stream().filter(written -> written.startsWith("Village " + id + " was forgotten: ")).findFirst().orElseThrow();
        assertTrue(line.contains(" 80 residents travel [") && line.contains(" 120 removed [") && line.contains(" 120 debts to players dropped ["), line);
        for (final VillagerResident trader : all.subList(60, 100)) {
            assertTrue(line.contains(trader.identityId() + " owed " + STEVE + " 3 minecraft:emerald"), "the debt of " + trader.identityName());
        }
        assertFalse(line.contains(all.get(120).identityId().toString()), "who leaves takes its debt along");
    }

    @Test
    void aLongListIsCutInTheEffectAndCompleteInTheStateBefore(final VillagerDatabase database, @TempDir final Path other) throws Exception {
        // As right after a server start: no pass has read who stands where, so nobody can be sent.
        final VillageToolsFixture started = new VillageToolsFixture(database, other);
        String large = null;
        for (int number = 10; number < 24; number++) {
            final VillagerResident resident = started.resident(2_000 + number, "farmer", "R" + number);
            started.keepVillageKey(resident);
            large = started.village(resident);
        }

        final Map<String, Object> plan = started.plan(CHANGE, "village", large);

        assertTrue(((String) plan.get("effect")).contains("Removed for good with everything they carry: R10, R11, R12, R13, R14, R15, R16, R17, "
            + "R18, R19, R20, R21 and 2 more (the villages have not been read yet since the server started)."), plan::toString);
        assertEquals(14, VillageToolsFixture.rows(VillageToolsFixture.part(plan, "before"), "residents").size());
        assertFalse(((String) plan.get("effect")).contains("Leaving"), plan::toString);
    }
}
