package ai.epic.villagers.population;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link VillagerLabelPreferences}: a missing file means nobody hid the labels,
 * changes survive a reload, and an unparsable file, an unknown schema version, or a malformed
 * player UUID fails the load instead of showing labels to players who hid them.
 */
final class VillagerLabelPreferencesTest {
    @Test
    void keepsHiddenPlayersAcrossReloads(@TempDir final Path directory) throws IOException {
        final Path file = directory.resolve("nested").resolve(VillagerLabelPreferences.FILE_NAME);
        final VillagerLabelPreferences preferences = VillagerLabelPreferences.load(file);
        final UUID player = UUID.randomUUID();

        assertTrue(preferences.hidden().isEmpty());
        assertTrue(preferences.setVisible(player, false));
        assertFalse(preferences.setVisible(player, false));
        assertEquals(Set.of(player), VillagerLabelPreferences.load(file).hidden());
        assertTrue(preferences.setVisible(player, true));
        assertTrue(VillagerLabelPreferences.load(file).hidden().isEmpty());
    }

    @Test
    void refusesAFileItCannotTrust(@TempDir final Path directory) throws IOException {
        final Path file = directory.resolve(VillagerLabelPreferences.FILE_NAME);

        Files.writeString(file, "hidden: [unclosed\n");
        assertThrows(IOException.class, () -> VillagerLabelPreferences.load(file));
        Files.writeString(file, "schema-version: 2\nhidden: []\n");
        assertThrows(IOException.class, () -> VillagerLabelPreferences.load(file));
        Files.writeString(file, "schema-version: 1\nhidden:\n- not-a-uuid\n");
        assertThrows(IOException.class, () -> VillagerLabelPreferences.load(file));
    }
}
