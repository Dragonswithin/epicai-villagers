package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.storage.VillagerDatabase;
import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link VillagerPlayerSaplings}: a tree grown within one block of a player's sapling
 * is the player's, one farther off or in another world is not, and the record survives a restart.
 */
final class VillagerPlayerSaplingsTest {
    private static final UUID WORLD = UUID.randomUUID();

    @Test
    void aTreeOnAPlayersSaplingIsThePlayersAfterARestartToo(@TempDir final Path directory) throws Exception {
        final Path file = directory.resolve(VillagerDatabase.FILE_NAME);
        try (VillagerDatabase database = VillagerDatabase.open(file)) {
            final VillagerPlayerSaplings saplings = new VillagerPlayerSaplings(database, Logger.getLogger("test"));
            saplings.record(WORLD, 10, 64, 10);

            assertTrue(saplings.planted(WORLD, tree(WORLD, 10, 10)));
            assertTrue(saplings.planted(WORLD, tree(WORLD, 11, 9)), "a 2x2 trunk's other corner");
            assertFalse(saplings.planted(WORLD, tree(WORLD, 13, 10)));
            assertFalse(saplings.planted(UUID.randomUUID(), tree(WORLD, 10, 10)));
        }
        try (VillagerDatabase reopened = VillagerDatabase.open(file)) {
            assertTrue(new VillagerPlayerSaplings(reopened, Logger.getLogger("test")).planted(WORLD, tree(WORLD, 10, 10)));
        }
    }

    private static VillagerTree tree(final UUID world, final int x, final int z) {
        return new VillagerTree(world, x, 64, z, VillagerTreeKind.OAK, 5, x + 1, z);
    }
}
