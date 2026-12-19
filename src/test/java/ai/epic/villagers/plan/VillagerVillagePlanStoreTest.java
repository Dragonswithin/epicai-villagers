package ai.epic.villagers.plan;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.io.IOException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerVillagePlanStore}: a plan survives a save and load with its pieces,
 * block data, unrecorded cells and untracked reasons; cells run-length code both ways; and an
 * unreadable blob is named and skipped.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerVillagePlanStoreTest {
    @Test
    void keepsAPlanWhole(final VillagerDatabase database) throws IOException {
        final VillagerVillagePlan.Piece house = new VillagerVillagePlan.Piece(0, 64, 0, 1, 64, 1,
            List.of("minecraft:oak_planks", "minecraft:oak_stairs[facing=east,half=bottom,shape=straight,waterlogged=false]"),
            new int[] {0, -1, 1, 0}, true, "");
        final VillagerVillagePlan.Piece path = new VillagerVillagePlan.Piece(5, 63, 5, 5, 63, 5,
            List.of("minecraft:dirt_path"), new int[] {0}, false, "it was removed");
        final VillagerVillagePlan plan = new VillagerVillagePlan("world:1:64:2", UUID.randomUUID(), List.of(house, path));
        final VillagerVillagePlanStore store = new VillagerVillagePlanStore(database);
        store.save(plan);
        database.write(connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("INSERT INTO village_plans VALUES ('broken', x'00')");
            }
        });

        final Map<String, String> failures = new HashMap<>();
        assertEquals(Map.of("world:1:64:2", plan), store.load(failures));
        assertTrue(failures.containsKey("broken"));
        assertArrayEquals(new int[] {-1, -1, 3, 3, 3, 0}, VillagerVillagePlanStore.expand(VillagerVillagePlanStore.runs(
            new int[] {-1, -1, 3, 3, 3, 0})));
    }
}
