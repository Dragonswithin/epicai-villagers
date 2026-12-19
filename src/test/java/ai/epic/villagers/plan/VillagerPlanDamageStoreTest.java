package ai.epic.villagers.plan;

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
 * Unit tests for {@link VillagerPlanDamageStore}: a village's damaged plan cells survive a save and a load in the
 * order kept, a cell kept twice takes the newer block data, a removal touches only its village's cell, and a row whose
 * world is no id fails the load.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerPlanDamageStoreTest {
    private static final String DOOR = "minecraft:oak_door[facing=east,half=lower,hinge=left,open=false,powered=false]";

    @Test
    void keepsReplacesAndRemovesCellsByVillage(final VillagerDatabase database) throws IOException {
        final VillagerPlanDamageStore store = new VillagerPlanDamageStore(database);
        assertTrue(store.load().isEmpty());
        final UUID world = UUID.randomUUID();
        final var door = new VillagerPlanDamageStore.Cell(world, 1, 64, -3, DOOR);
        final var planks = new VillagerPlanDamageStore.Cell(world, 2, 64, -3, "minecraft:oak_planks");
        store.add("village-a", List.of(door, new VillagerPlanDamageStore.Cell(world, 2, 64, -3, "minecraft:dirt_path")));
        store.add("village-a", List.of(planks));
        store.add("village-b", List.of(door));
        store.add("village-b", List.of());

        assertEquals(Map.of("village-a", List.of(door, planks), "village-b", List.of(door)), store.load());
        store.remove("village-b", 1, 64, -3);
        store.remove("village-a", 9, 64, 9);
        assertEquals(Map.of("village-a", List.of(door, planks)), store.load());
    }

    @Test
    void refusesARowWhoseWorldIsNoId(final VillagerDatabase database) throws IOException {
        database.write(connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute("INSERT INTO plan_damage VALUES ('village-a', 'no-world', 1, 64, 1, 'minecraft:oak_planks')");
            }
        });
        assertThrows(IOException.class, () -> new VillagerPlanDamageStore(database).load());
    }
}
