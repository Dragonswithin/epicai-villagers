package ai.epic.villagers.wall;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerWallPlanStore}: a plan keyed by a village key with colons survives a
 * save and a load unchanged, an empty database reads as no plans, a row made under older rules is
 * left out so that village plans again, and a malformed column fails the load.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerWallPlanStoreTest {
    private static final String KEY = "20469983-50c6-46f0-9d4e-ef03d37d64e5:-315:64:-2452";

    @Test
    void savesAndLoadsPlansUnchanged(final VillagerDatabase database) throws Exception {
        final VillagerWallPlanStore store = new VillagerWallPlanStore(database);
        assertTrue(store.load().isEmpty());
        final VillagerWallPlan plan = plan();

        store.save(KEY, plan);

        assertEquals(Map.of(KEY, plan), store.load());
    }

    @Test
    void leavesOutAPlanMadeUnderOlderRules(final VillagerDatabase database) throws Exception {
        final VillagerWallPlanStore store = new VillagerWallPlanStore(database);
        store.save(KEY, plan());
        update(database, "UPDATE walls SET rules_version = " + (VillagerWallPlanStore.RULES_VERSION - 1));

        assertTrue(store.load().isEmpty());
    }

    @Test
    void refusesAMalformedColumn(final VillagerDatabase database) throws Exception {
        final VillagerWallPlanStore store = new VillagerWallPlanStore(database);
        store.save(KEY, plan());
        update(database, "UPDATE walls SET columns = '1,2'");

        try {
            store.load();
            throw new AssertionError("a malformed plan loaded");
        } catch (java.io.IOException expected) {
            assertTrue(expected.getMessage().contains("Malformed"));
        }
    }

    private static VillagerWallPlan plan() {
        return new VillagerWallPlan(VillagerWallShape.TRIANGLE, VillagerWallPalette.SNOWY, List.of(
            new VillagerWallPlan.Column(1, -2, 65, VillagerWallPlan.Kind.WALL, true, 0),
            new VillagerWallPlan.Column(2, -2, 64, VillagerWallPlan.Kind.GATE, false, 1),
            new VillagerWallPlan.Column(3, -2, 40, VillagerWallPlan.Kind.SKIPPED, false, 0)
        ));
    }

    private static void update(final VillagerDatabase database, final String sql) throws java.io.IOException {
        database.write(connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute(sql);
            }
        });
    }
}
