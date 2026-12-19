package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.io.IOException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerStumpStore}: felled trees keyed by a village key with colons survive
 * a save and a load, an empty save clears that village, an empty database reads as none, a row of
 * an unknown kind fails the load, and the keep-nothing store reads nothing.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerStumpStoreTest {
    @Test
    void savesAndLoadsStumpsUnchanged(final VillagerDatabase database) throws Exception {
        final VillagerStumpStore store = new VillagerStumpStore(database);
        assertTrue(store.load().isEmpty());
        final String key = "20469983-50c6-46f0-9d4e-ef03d37d64e5:-315:64:-2452";
        final List<VillagerTree> felled = List.of(
            new VillagerTree(UUID.fromString("20469983-50c6-46f0-9d4e-ef03d37d64e5"), -356, 63, -2530, VillagerTreeKind.SPRUCE, 6,
                -355, -2530));

        store.save(key, felled);
        store.save("other", felled);
        store.save("other", List.of());

        assertEquals(Map.of(key, felled), store.load());
        assertTrue(VillagerStumpStore.none().load().isEmpty());
    }

    @Test
    void refusesARowItCannotRead(final VillagerDatabase database) throws Exception {
        database.write(connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("INSERT INTO stumps VALUES ('a', '20469983-50c6-46f0-9d4e-ef03d37d64e5', 0, 64, 0, 'MAPLE', 5, 1, 0)");
            }
        });

        assertThrows(IOException.class, () -> new VillagerStumpStore(database).load());
    }
}
