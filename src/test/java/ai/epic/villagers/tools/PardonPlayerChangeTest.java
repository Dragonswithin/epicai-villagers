package ai.epic.villagers.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.defence.VillagerHostilityLedger;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for the change {@code pardon_player} ({@link PardonPlayerChange}): the plan names every village that holds
 * something against the player and that nothing can undo it, and touches nothing; applied, no village does any more, also
 * after a restart, and other players' standings stay, exactly as with {@code /epicaivillagers hostility pardon}. Without the
 * second agreement, for an unknown player, for one with nothing in force and after another offence nothing is done, and a
 * pardon that the file does not take is never reported as made.
 */
@ExtendWith(VillagerTestDatabase.class)
final class PardonPlayerChangeTest {
    private static final String CHANGE = "pardon_player";
    private static final UUID STEVE = new UUID(0L, 1L);
    private static final UUID OTHER = new UUID(0L, 2L);
    private static final long NOW = 1_000L;

    private VillageToolsFixture village;
    private Path folder;
    private String oakham;
    private String birch;

    /** Steve killed somebody in Oakham and was seen at a chest in Birch, which has no name; another player struck in Oakham. */
    @BeforeEach
    void aPlayerWithAKillAndAWarning(final VillagerDatabase database, @TempDir final Path folder) throws Exception {
        this.folder = folder;
        this.village = new VillageToolsFixture(database, folder);
        this.oakham = this.village.village(this.village.resident(0, "farmer", "Tam"));
        this.birch = this.village.village(this.village.resident(500, "farmer", "Hal"));
        this.village.names.put(this.oakham, "Oakham");
        this.village.players.put("Steve", STEVE);
        this.village.world.time(NOW);
        this.village.hostility.strike(STEVE, this.oakham, 9.5D, true, NOW);
        this.village.hostility.trespass(STEVE, this.birch, NOW);
        this.village.hostility.strike(OTHER, this.oakham, 2.0D, false, NOW);
        this.village.hostilityFile.save(this.village.hostility);
    }

    private ToolFailure refused(final String player) {
        return assertThrows(ToolFailure.class, () -> this.village.plan(CHANGE, "player", player));
    }

    private static Map<String, Object> held(final String id, final String name, final String state, final double damage, final Long until) {
        final Map<String, Object> row = new HashMap<>();
        row.put("villageId", id);
        row.put("villageName", name);
        row.put("state", state);
        row.put("warnedAtTick", NOW);
        row.put("damageInHalfHearts", damage);
        row.put("hostileUntilTick", until);
        return row;
    }

    private static Map<String, Object> state(final List<Map<String, Object>> villages) {
        return Map.of("playerId", STEVE.toString(), "player", "Steve", "villages", villages);
    }

    @Test
    void thePlanNamesWhatEveryVillageHoldsAndTouchesNothing() throws Exception {
        final var standings = this.village.hostility.standings();

        final Map<String, Object> plan = this.village.plan(CHANGE, "player", "Steve");

        assertEquals("Steve is no longer held hostile by Oakham (" + this.oakham + "), so guards there leave them alone. The warning against them by "
            + "the village " + this.birch + " is dropped. A next offence there earns only a warning again, unless it kills a resident. The "
            + "record is deleted for good.", plan.get("effect"));
        assertEquals("Nothing can undo this.", plan.get("undo"));
        assertEquals(true, plan.get("permanent"));
        assertEquals(state(List.of(held(this.oakham, "Oakham", "hostile", 9.5D, NOW + VillagerHostilityLedger.FORGIVENESS_TICKS),
            held(this.birch, null, "warned", 0.0D, null))), plan.get("before"), "in the order of the village IDs");
        assertEquals(standings, this.village.hostility.standings());
        assertEquals(standings, this.village.hostilityFile.load().standings());
    }

    @Test
    void appliedNoVillageHoldsAnythingAlsoAfterARestart() throws Exception {
        final Map<String, Object> done = this.village.agree(this.village.plan(CHANGE, "player", STEVE.toString()), CHANGE, "player",
            STEVE.toString());

        assertEquals(state(List.of()), done.get("after"));
        assertFalse(this.village.hostility.hostile(STEVE, this.oakham, NOW));
        assertEquals(List.of(new VillagerHostilityLedger.Key(OTHER, this.oakham)), List.copyOf(this.village.hostility.standings().keySet()),
            "another player's warning stays");
        assertEquals(this.village.hostility.standings(), this.village.hostilityFile.load().standings());
        assertEquals(VillagerHostilityLedger.Verdict.WARNED, this.village.hostility.trespass(STEVE, this.oakham, NOW + 200L), "a first offence again");
    }

    @Test
    void withoutTheSecondAgreementNothingIsDone() throws Exception {
        final Map<String, Object> plan = this.village.plan(CHANGE, "player", "Steve");

        final ToolFailure refused = assertThrows(ToolFailure.class, () -> this.village.apply(plan, CHANGE, "player", "Steve"));

        assertEquals(ToolFailure.Code.INVALID_INPUT, refused.code());
        assertTrue(this.village.hostility.hostile(STEVE, this.oakham, NOW));
        assertEquals(ToolFailure.Code.NOT_FOUND,
            assertThrows(ToolFailure.class, () -> this.village.agree(plan, CHANGE, "player", "Steve")).code(), "the plan is used up");
    }

    @Test
    void refusesAnUnknownPlayerAndOneWithNothingToPardon() {
        assertEquals(ToolFailure.Code.NOT_FOUND, this.refused("Nobody").code());
        assertEquals(ToolFailure.Code.REFUSED, this.refused(UUID.randomUUID().toString()).code());

        // Everything has run out by the villages' clock, though the ledger lists it until somebody looks.
        this.village.world.time(NOW + VillagerHostilityLedger.FORGIVENESS_TICKS);
        final ToolFailure refused = this.refused("Steve");

        assertEquals(ToolFailure.Code.REFUSED, refused.code());
        assertEquals("Steve has no warning or hostility to pardon, so nothing would change.", refused.getMessage());
        assertEquals(3, this.village.hostility.standings().size());
    }

    @Test
    void anotherOffenceInBetweenRefusesThePlan() throws Exception {
        final Map<String, Object> plan = this.village.plan(CHANGE, "player", "Steve");
        this.village.world.time(NOW + 5L);
        this.village.hostility.strike(STEVE, this.birch, 20.0D, true, NOW + 5L);

        final ToolFailure refused = assertThrows(ToolFailure.class, () -> this.village.agree(plan, CHANGE, "player", "Steve"));

        assertEquals(ToolFailure.Code.CHANGED, refused.code());
        assertTrue(this.village.hostility.hostile(STEVE, this.birch, NOW + 5L));
        assertTrue(((String) this.village.plan(CHANGE, "player", "Steve").get("effect")).startsWith("Steve is no longer held hostile by Oakham ("
            + this.oakham + ") and the village " + this.birch + ", so guards there leave them alone. A next offence"));
    }

    @Test
    void theCommandSaysAndDoesTheSame() throws Exception {
        assertTrue(this.village.command("hostility", "list").stream().anyMatch(line -> line.startsWith("- player=Steve village=" + this.oakham)));
        assertEquals(List.of("No player is known by `Nobody`."), this.village.command("hostility", "pardon", "Nobody"));
        assertEquals(List.of("Pardoned Steve in every village."), this.village.command("hostility", "pardon", "Steve"));
        assertEquals(ToolFailure.Code.REFUSED, this.refused("Steve").code());

        this.village.hostility.trespass(STEVE, this.birch, NOW);
        final Map<String, Object> plan = this.village.plan(CHANGE, "player", "Steve");
        assertTrue(((String) plan.get("effect")).startsWith("The warning against Steve by the village " + this.birch + " is dropped."));
        this.village.agree(plan, CHANGE, "player", "Steve");
        assertEquals(List.of("Steve had no warning or hostility to pardon."), this.village.command("hostility", "pardon", "Steve"));
    }

    @Test
    void aPardonThatTheFileDoesNotTakeIsNotReportedAsMade() throws Exception {
        final Map<String, Object> plan = this.village.plan(CHANGE, "player", "Steve");
        assertTrue(this.folder.toFile().setWritable(false));
        try {
            final ToolFailure broken = assertThrows(ToolFailure.class, () -> this.village.agree(plan, CHANGE, "player", "Steve"));
            assertEquals(ToolFailure.Code.FAILED, broken.code());
            assertTrue(broken.getMessage().contains("part of it may be done"), broken.getMessage());
        } finally {
            assertTrue(this.folder.toFile().setWritable(true));
        }
        assertFalse(this.village.hostility.hostile(STEVE, this.oakham, NOW), "pardoned for this run alone");
        assertTrue(this.village.hostilityFile.load().hostile(STEVE, this.oakham, NOW), "and hostile again at the next start");
    }
}
