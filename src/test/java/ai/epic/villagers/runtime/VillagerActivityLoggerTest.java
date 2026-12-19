package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.nio.file.Path;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests {@link VillagerActivityLogger}: info lines reach the plugin's logger only while activity
 * logging is on, warnings always do, the switch takes effect at once, and an operator's choice outlives a restart.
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
            first.setEnabled(true);

            final VillagerActivityLogger restarted = new VillagerActivityLogger(this.plugin, false);
            restarted.keepChoiceIn(database);
            assertTrue(restarted.enabled(), "the operator's choice, over the config's");
            restarted.setEnabled(false);
            final VillagerActivityLogger again = new VillagerActivityLogger(this.plugin, true);
            again.keepChoiceIn(database);
            assertFalse(again.enabled());
        }
    }
}
