package ai.epic.villagers.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.runtime.VillagerActivityLogger;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for the change {@code set_activity_log} ({@link ActivityLogChange}): the plan says what will be different, what
 * it replaces and how to go back, and touches nothing; applied, the lines are switched now and at the next start, exactly as
 * {@code /epicaivillagers activity-log} switches them; what is so already is refused, a choice made in between refuses the
 * plan, and a choice that the database does not take is never reported as kept.
 */
@ExtendWith(VillagerTestDatabase.class)
final class ActivityLogChangeTest {
    private static final String CHANGE = "set_activity_log";
    private static final String NOT_CHOSEN = "as logging.activity in config.yml says";

    private VillageToolsFixture village;

    @BeforeEach
    void linesThatAreOffAndNobodyHasChosen(final VillagerDatabase database, @TempDir final Path folder) throws Exception {
        this.village = new VillageToolsFixture(database, folder);
    }

    private static Map<String, Object> state(final boolean on, final String atNextStart) {
        return Map.of("activityLog", Map.of("on", on, "atNextStart", atNextStart));
    }

    /** @return whether the lines are written after a restart with this value in {@code config.yml} */
    private boolean afterARestart(final boolean configured) throws IOException {
        final VillagerActivityLogger restarted = new VillagerActivityLogger(Logger.getAnonymousLogger(), configured);
        restarted.keepChoiceIn(this.village.database);
        return restarted.enabled();
    }

    private Map<String, Object> set(final boolean on) throws Exception {
        return this.village.apply(this.village.plan(CHANGE, "on", on), CHANGE, "on", on);
    }

    @Test
    void thePlanSaysWhatWillBeDifferentAndTouchesNothing() throws Exception {
        final Map<String, Object> plan = this.village.plan(CHANGE, "on", true);

        assertEquals("The server log also shows what each resident starts, finishes, waits for or is refused, which can be many lines a minute. "
            + "This also holds after restarts, and logging.activity in config.yml no longer decides.", plan.get("effect"));
        assertEquals(state(false, NOT_CHOSEN), plan.get("before"));
        assertEquals("Call set_activity_log with on: false, or type /epicaivillagers activity-log off. A kept choice can be changed but not "
            + "taken away, so logging.activity in config.yml does not decide again.", plan.get("undo"));
        assertEquals(false, plan.get("permanent"));
        assertFalse(this.village.activityLog.enabled());
        assertEquals(Optional.empty(), this.village.activityLog.keptChoice());
    }

    @Test
    void appliedItSwitchesTheLinesNowAndForTheNextStartsAndBackAgain() throws Exception {
        final Map<String, Object> on = this.set(true);

        assertEquals(state(false, NOT_CHOSEN), on.get("before"));
        assertEquals(state(true, "on"), on.get("after"));
        assertTrue(this.village.activityLog.isLoggable(Level.INFO));
        assertTrue(this.afterARestart(false), "over the configured value");

        final Map<String, Object> back = this.village.plan(CHANGE, "on", false);
        assertEquals("The server log no longer shows what each resident starts, finishes, waits for or is refused. Warnings still appear. "
            + "This also holds after restarts.", back.get("effect"));
        assertEquals("Call set_activity_log with on: true, or type /epicaivillagers activity-log on.", back.get("undo"));
        assertEquals(state(false, "off"), this.village.apply(back, CHANGE, "on", false).get("after"));
        assertFalse(this.village.activityLog.isLoggable(Level.INFO));
        assertTrue(this.village.activityLog.isLoggable(Level.WARNING), "warnings always appear");
        assertFalse(this.afterARestart(true));
    }

    @Test
    void refusesWhatIsSoAlready() throws Exception {
        this.set(true);

        final ToolFailure refused = assertThrows(ToolFailure.class, () -> this.village.plan(CHANGE, "on", true));

        assertEquals(ToolFailure.Code.REFUSED, refused.code());
        assertEquals("The residents' activity lines are on already and stay so at the next server starts, so nothing would change.",
            refused.getMessage());
    }

    @Test
    void keepsAChoiceThatChangesOnlyTheNextStartsAsTheCommandDoes() throws Exception {
        // Off by config.yml alone: the command keeps "off" as well, and a later edit of the file no longer counts.
        final Map<String, Object> plan = this.village.plan(CHANGE, "on", false);

        assertEquals("The residents' activity lines stay off. This also holds after restarts, and logging.activity in config.yml no longer "
            + "decides.", plan.get("effect"));
        assertTrue(((String) plan.get("undo")).startsWith("The lines themselves stay as they are"), plan::toString);
        assertEquals(state(false, "off"), this.village.apply(plan, CHANGE, "on", false).get("after"));
        assertFalse(this.afterARestart(true));
    }

    @Test
    void aChoiceMadeInBetweenRefusesThePlan() throws Exception {
        final Map<String, Object> plan = this.village.plan(CHANGE, "on", true);
        this.village.command("activity-log", "off");

        final ToolFailure refused = assertThrows(ToolFailure.class, () -> this.village.apply(plan, CHANGE, "on", true));

        assertEquals(ToolFailure.Code.CHANGED, refused.code());
        assertFalse(this.village.activityLog.enabled());
        assertEquals(Optional.of(false), this.village.activityLog.keptChoice(), "the operator's choice stands");
    }

    @Test
    void theCommandSaysAndDoesTheSame() throws Exception {
        this.set(true);
        assertTrue(this.village.command("activity-log").getFirst().startsWith("Residents' activity log: on "));

        this.village.command("activity-log", "off");
        assertEquals(state(false, "off"), this.village.plan(CHANGE, "on", true).get("before"));
        this.village.command("activity-log", "on");
        assertEquals(ToolFailure.Code.REFUSED, assertThrows(ToolFailure.class, () -> this.village.plan(CHANGE, "on", true)).code());
        assertTrue(this.afterARestart(false));
    }

    @Test
    void aChoiceThatTheDatabaseDoesNotTakeIsNotReportedAsKept() throws Exception {
        final Map<String, Object> plan = this.village.plan(CHANGE, "on", true);
        this.village.database.write(connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE TRIGGER no_room BEFORE INSERT ON meta BEGIN SELECT RAISE(ABORT, 'no room'); END");
            }
        });

        final ToolFailure broken = assertThrows(ToolFailure.class, () -> this.village.apply(plan, CHANGE, "on", true));

        assertEquals(ToolFailure.Code.FAILED, broken.code());
        assertTrue(broken.getMessage().contains("part of it may be done"), broken.getMessage());
        assertEquals(state(true, NOT_CHOSEN), this.village.plan(CHANGE, "on", false).get("before"), "switched for this run alone");
        assertFalse(this.afterARestart(false));
    }

    @Test
    void aDatabaseThatCannotBeReadFailsThePlan() {
        this.village.database.close();
        assertThrows(IOException.class, () -> this.village.plan(CHANGE, "on", true));
        assertFalse(this.village.activityLog.enabled());
    }
}
