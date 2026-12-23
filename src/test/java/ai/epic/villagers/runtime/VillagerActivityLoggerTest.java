package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.nio.file.Path;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests {@link VillagerActivityLogger}: info lines reach the plugin's logger only while activity
 * logging is on, warnings always do, the switch takes effect at once, an operator's choice outlives a restart, and one that
 * the database does not take is said and not read back as kept.
 */
final class VillagerActivityLoggerTest {
    private final List<String> written = new ArrayList<>();
    private final Logger plugin = Logger.getAnonymousLogger();

    {
        this.plugin.setUseParentHandlers(false);
        this.plugin.addHandler(new Handler() {
            @Override
            public void publish(final LogRecord record) {
                VillagerActivityLoggerTest.this.written.add(record.getLevel() + " " + record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
    }

    @Test
    void offPassesOnlyWarnings() {
        final VillagerActivityLogger activity = new VillagerActivityLogger(this.plugin, false);
        activity.info("Miner Ida digs nothing: it is not awake.");
        activity.warning("Village visit submission remains pending.");
        assertEquals(List.of("WARNING Village visit submission remains pending."), this.written);
    }

    @Test
    void onPassesInfoAndTheSwitchTakesEffectAtOnce() {
        final VillagerActivityLogger activity = new VillagerActivityLogger(this.plugin, false);
        activity.setEnabled(true);
        activity.info("Farmer Opal walks to the farm plot.");
        activity.fine("below the plugin's level");
        activity.setEnabled(false);
        activity.info("dropped");
        assertEquals(List.of("INFO Farmer Opal walks to the farm plot."), this.written);
    }

    @Test
    void severeAlwaysPasses() {
        new VillagerActivityLogger(this.plugin, false).log(Level.SEVERE, "pass failed");
        assertEquals(List.of("SEVERE pass failed"), this.written);
    }

    @TempDir
    Path folder;

    @Test
    void anOperatorsChoiceOfActivityLinesOutlivesARestart() throws IOException {
        // Live 2026-11-15: after a restart on the test server the lines were off until switched on by hand.
        try (VillagerDatabase database = VillagerDatabase.open(this.folder.resolve(VillagerDatabase.FILE_NAME))) {
            final VillagerActivityLogger first = new VillagerActivityLogger(this.plugin, false);
            first.keepChoiceIn(database);
            assertFalse(first.enabled(), "no choice yet: the config's value");
            assertEquals(Optional.empty(), first.keptChoice());
            first.setEnabled(true);
            assertEquals(Optional.of(true), first.keptChoice());

            final VillagerActivityLogger restarted = new VillagerActivityLogger(this.plugin, false);
            restarted.keepChoiceIn(database);
            assertTrue(restarted.enabled(), "the operator's choice, over the config's");
            restarted.setEnabled(false);
            final VillagerActivityLogger again = new VillagerActivityLogger(this.plugin, true);
            again.keepChoiceIn(database);
            assertFalse(again.enabled());
        }
    }

    @Test
    void aChoiceThatCannotBeKeptIsSaidAndNotReadBackAsKept() throws IOException {
        final VillagerActivityLogger alone = new VillagerActivityLogger(this.plugin, false);
        alone.setEnabled(true);
        assertEquals(Optional.empty(), alone.keptChoice(), "no database holds it");
        assertTrue(this.written.isEmpty());

        try (VillagerDatabase database = VillagerDatabase.open(this.folder.resolve(VillagerDatabase.FILE_NAME))) {
            final VillagerActivityLogger activity = new VillagerActivityLogger(this.plugin, false);
            activity.keepChoiceIn(database);
            database.write(connection -> {
                try (var statement = connection.createStatement()) {
                    statement.execute("CREATE TRIGGER no_room BEFORE INSERT ON meta BEGIN SELECT RAISE(ABORT, 'no room'); END");
                }
            });

            activity.setEnabled(true);

            assertTrue(activity.enabled(), "for this run");
            assertEquals(Optional.empty(), activity.keptChoice());
            assertEquals(1, this.written.size());
            assertTrue(this.written.getFirst().startsWith("WARNING The activity lines' switch could not be kept for the next start"),
                this.written::toString);
        }
    }
}
