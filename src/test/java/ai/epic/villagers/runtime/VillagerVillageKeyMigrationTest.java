package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link VillagerVillageKeyMigration} and the kept keys of {@link VillagerVillageClusterSupport}, on the
 * new world's first village as the test server read it (2026-11-15, 18:42): what it wrote under its three earlier keys moves
 * to the key it keeps, a second quarry becomes a retired one, pits are renumbered, an older woods read gives way to the
 * kept key's own, and nothing is left behind; a second start moves nothing; two villages that grow into each other
 * keep their own keys, and a new bed takes its nearest kept neighbour's.
 */
final class VillagerVillageKeyMigrationTest {
    private static final UUID WORLD = UUID.fromString("125c0246-0000-4000-8000-000000000001");
    private static final String FIRST = WORLD + ":-384:67:813";
    private static final String SECOND = WORLD + ":-375:64:773";
    private static final String THIRD = WORLD + ":-355:68:830";
    private static final String KEPT = WORLD + ":-318:69:841";

    @TempDir
    Path folder;

    @AfterEach
    void forget() {
        VillagerVillageClusterSupport.keyMemory(VillagerVillageClusterSupport.KeyMemory.NONE);
    }

    private VillagerDatabase open() throws IOException {
        return VillagerDatabase.open(this.folder.resolve(VillagerDatabase.FILE_NAME));
    }

    private static void run(final Connection connection, final String sql, final Object... arguments) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < arguments.length; index++) {
                statement.setObject(index + 1, arguments[index]);
            }
            statement.executeUpdate();
        }
    }

    private static int rows(final VillagerDatabase database, final String table, final String key) throws IOException {
        return database.read(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM " + table + " WHERE village_key = ?")) {
                statement.setString(1, key);
                try (ResultSet result = statement.executeQuery()) {
                    return result.next() ? result.getInt(1) : 0;
                }
            }
        });
    }

    private static void resident(final Connection connection, final int x, final int y, final int z) throws SQLException {
        run(connection, "INSERT INTO residents VALUES (?, ?, ?, ?, ?, ?, 'farmer', 'female', 'STANDARD', 'R', 0)",
            WORLD + ":" + x + ":" + y + ":" + z, UUID.randomUUID().toString(), WORLD.toString(), x, y, z);
    }

    private static void trees(final Connection connection, final String key, final int count) throws SQLException {
        for (int tree = 0; tree < count; tree++) {
            run(connection, "INSERT INTO saved_trees VALUES (?, ?, ?, 64, 0, 'oak', 5, 0, 0)", key, WORLD.toString(), tree);
        }
    }

    /** Village 1 of the new world as read at 18:42: its four beds that were keys, and the rows under each key. */
    private static void village(final VillagerDatabase database) throws IOException {
        database.write(connection -> {
            resident(connection, -384, 67, 813);
            resident(connection, -375, 64, 773);
            resident(connection, -355, 68, 830);
            resident(connection, -318, 69, 841);
            resident(connection, -340, 70, 860);
            for (String key : List.of(FIRST, SECOND, THIRD)) {
                run(connection, "INSERT INTO dirt_pits VALUES (?, 1, ?, -400, 800, 66, 0, 0, 0)", key, WORLD.toString());
                run(connection, "INSERT INTO farm_water_places VALUES (?, 'NONE', 0, 0, 0, '', 0, 0)", key);
            }
            trees(connection, FIRST, 44);
            trees(connection, SECOND, 49);
            trees(connection, THIRD, 49);
            run(connection, "INSERT INTO walls VALUES (?, 1, 'ring', 'b', 't', 'g', 'l', 'p', 'c')", FIRST);
            run(connection, "INSERT INTO quarries VALUES (?, -330, 900, 64, 1, 16, 40, 0)", THIRD);
            run(connection, "INSERT INTO quarry_stairs VALUES (?, 1, 2, 1)", THIRD);
            run(connection, "INSERT INTO village_plans VALUES (?, ?)", KEPT, new byte[] {1});
            run(connection, "INSERT INTO farm_plots VALUES (?, -376, 904, 62, 'INLET_EAST', 'wheat', 0)", KEPT);
            run(connection, "INSERT INTO quarries VALUES (?, -300, 870, 70, 0, 16, 10, 0)", KEPT);
            run(connection, "INSERT INTO farm_water_places VALUES (?, 'NONE', 0, 0, 0, '', 0, 0)", KEPT);
            trees(connection, KEPT, 50);
        });
    }

    @Test
    void whatTheVillageWroteUnderItsEarlierKeysMovesToTheKeyItKeepsOnce() throws IOException {
        try (VillagerDatabase database = this.open()) {
            village(database);
            VillagerVillageClusterSupport.keyMemory(VillagerVillageKeys.load(database, Logger.getLogger("test")));
            final VillagerVillageKeyMigration.Report report = VillagerVillageKeyMigration.run(database, Logger.getLogger("test")).orElseThrow();

            assertEquals(1, report.villages());
            for (String earlier : List.of(FIRST, SECOND, THIRD)) {
                for (String table : List.of("dirt_pits", "farm_water_places", "saved_trees", "walls", "quarries", "quarry_stairs")) {
                    assertEquals(0, rows(database, table, earlier), table + " left under " + earlier);
                }
            }
            assertEquals(1, rows(database, "walls", KEPT), "the wall written under the first key is the village's");
            assertEquals(3, rows(database, "dirt_pits", KEPT), "its three pits, renumbered");
            assertEquals(List.of(1, 2, 3), database.read(connection -> {
                try (PreparedStatement statement = connection.prepareStatement("SELECT number FROM dirt_pits WHERE village_key = ? ORDER BY number")) {
                    statement.setString(1, KEPT);
                    try (ResultSet result = statement.executeQuery()) {
                        final java.util.List<Integer> numbers = new java.util.ArrayList<>();
                        while (result.next()) {
                            numbers.add(result.getInt(1));
                        }
                        return numbers;
                    }
                }
            }));
            assertEquals(1, rows(database, "farm_water_places", KEPT), "the kept key's own water place stands");
            assertEquals(50, rows(database, "saved_trees", KEPT), "the kept key's own woods read stands for the same trees");
            assertEquals(1, rows(database, "quarries", KEPT), "one quarry");
            assertEquals(1, rows(database, "retired_quarries", KEPT), "and the other, dug in the world, kept as retired");
            assertEquals(1, rows(database, "village_plans", KEPT));
            assertEquals(1, rows(database, "farm_plots", KEPT));

            assertTrue(VillagerVillageKeyMigration.run(database, Logger.getLogger("test")).isEmpty(), "a second start moves nothing");
        }
    }

    @Test
    void aBedWithASmallerKeyJoinsTheVillageWithoutReKeyingIt() throws IOException {
        try (VillagerDatabase database = this.open()) {
            VillagerVillageClusterSupport.keyMemory(VillagerVillageKeys.load(database, Logger.getLogger("test")));
            final VillageBedOwnerKey kept = new VillageBedOwnerKey(WORLD, -318, 69, 841, "farmer", "male");
            VillagerVillageClusterSupport.recordClusterKeys(List.of(kept));
            // A player's house to the east: its bed's key sorts before the village's.
            final VillageBedOwnerKey built = new VillageBedOwnerKey(WORLD, -250, 64, 841, "baker", "male");
            assertTrue(built.bedSlotKey().compareTo(kept.bedSlotKey()) < 0);
            assertEquals(kept.bedSlotKey(), VillagerVillageClusterSupport.recordClusterKeys(List.of(kept, built)).get(built.bedSlotKey()));
        }
    }

    @Test
    void twoVillagesThatGrowIntoEachOtherKeepTheirOwnKeys() throws IOException {
        try (VillagerDatabase database = this.open()) {
            VillagerVillageClusterSupport.keyMemory(VillagerVillageKeys.load(database, Logger.getLogger("test")));
            final VillageBedOwnerKey west = new VillageBedOwnerKey(WORLD, 0, 64, 0, "farmer", "male");
            final VillageBedOwnerKey east = new VillageBedOwnerKey(WORLD, 150, 64, 0, "baker", "male");
            final Map<String, String> apart = VillagerVillageClusterSupport.recordClusterKeys(List.of(west, east));
            assertTrue(!apart.get(west.bedSlotKey()).equals(apart.get(east.bedSlotKey())), "two villages, 150 blocks apart");
            // A bed between them chains the two together; it goes with the nearer.
            final VillageBedOwnerKey between = new VillageBedOwnerKey(WORLD, 70, 64, 0, "mason", "male");
            final Map<String, String> joined = VillagerVillageClusterSupport.recordClusterKeys(List.of(west, east, between));
            assertEquals(apart.get(west.bedSlotKey()), joined.get(west.bedSlotKey()));
            assertEquals(apart.get(east.bedSlotKey()), joined.get(east.bedSlotKey()), "each keeps its own key");
            assertEquals(apart.get(west.bedSlotKey()), joined.get(between.bedSlotKey()), "the new bed takes its nearest kept neighbour's");
        }
    }

    @Test
    void aKeptVillageSplitInTwoKeepsItsKeyInItsLargerHalfAndTheOtherHalfIsANewVillage() throws IOException {
        // villagers-review on 58c5d3f: both halves of a split village would carry its kept key.
        try (VillagerDatabase database = this.open()) {
            VillagerVillageClusterSupport.keyMemory(VillagerVillageKeys.load(database, Logger.getLogger("test")));
            final VillageBedOwnerKey a = new VillageBedOwnerKey(WORLD, 0, 64, 0, "farmer", "male");
            final VillageBedOwnerKey b = new VillageBedOwnerKey(WORLD, 20, 64, 0, "farmer", "male");
            final VillageBedOwnerKey middle = new VillageBedOwnerKey(WORLD, 70, 64, 0, "mason", "male");
            final VillageBedOwnerKey c = new VillageBedOwnerKey(WORLD, 140, 64, 0, "baker", "male");
            final String key = VillagerVillageClusterSupport.recordClusterKeys(List.of(a, b, middle, c)).get(c.bedSlotKey());
            assertEquals(a.bedSlotKey(), key, "one village of four beds");
            // The bed in the middle is broken: two groups, 120 blocks apart.
            final Map<String, String> split = VillagerVillageClusterSupport.recordClusterKeys(List.of(a, b, c));
            assertEquals(key, split.get(a.bedSlotKey()));
            assertEquals(key, split.get(b.bedSlotKey()), "the larger half keeps the key");
            assertEquals(c.bedSlotKey(), split.get(c.bedSlotKey()), "the other half is a new village, keyed by its own bed");
            assertEquals(c.bedSlotKey(), VillagerVillageClusterSupport.clusterKeys(List.of(a, b, c)).get(c.bedSlotKey()), "and kept so");
        }
    }

    @Test
    void rowsUnderAKeyNoPresentBedHasAreLeftAloneWithAWarning() throws IOException {
        final java.util.List<String> warned = new java.util.ArrayList<>();
        final Logger logger = Logger.getLogger("migration-warn-test");
        logger.setUseParentHandlers(false);
        logger.addHandler(new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                if (record.getLevel() == java.util.logging.Level.WARNING) {
                    warned.add(record.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        try (VillagerDatabase database = this.open()) {
            village(database);
            database.write(connection -> run(connection, "INSERT INTO walls VALUES (?, 1, 'ring', 'b', 't', 'g', 'l', 'p', 'c')",
                WORLD + ":900:64:900"));
            VillagerVillageClusterSupport.keyMemory(VillagerVillageKeys.load(database, logger));
            VillagerVillageKeyMigration.run(database, logger);
            assertEquals(1, rows(database, "walls", WORLD + ":900:64:900"), "left where it is");
            assertEquals(1, warned.size());
            assertTrue(warned.getFirst().contains(WORLD + ":900:64:900=1"), warned.getFirst());
        }
    }

    @Test
    void anOrphanPitTopNeverStopsTheMoveAndTheKeptKeysWallPlanSurvivesEveryEarlierOne() throws IOException {
        // villagers-review on ec8f67e: an orphan top could roll the move back at every start; village 2 held a wall plan under
        // each of its eight keys.
        try (VillagerDatabase database = this.open()) {
            village(database);
            database.write(connection -> {
                run(connection, "INSERT INTO walls VALUES (?, 1, 'second', 'b', 't', 'g', 'l', 'p', 'c')", SECOND);
                run(connection, "INSERT INTO walls VALUES (?, 1, 'kept', 'b', 't', 'g', 'l', 'p', 'c')", KEPT);
                // A top at the number the moved pits would take, with no pit of its own, under the kept key; and one under an
                // earlier key with no pit.
                run(connection, "INSERT INTO dirt_pit_tops VALUES (?, 1, 'minecraft:sand')", KEPT);
                run(connection, "INSERT INTO dirt_pit_tops VALUES (?, 9, 'minecraft:sand')", SECOND);
                run(connection, "INSERT INTO dirt_pit_tops VALUES (?, 1, 'minecraft:sand')", FIRST);
            });
            VillagerVillageClusterSupport.keyMemory(VillagerVillageKeys.load(database, Logger.getLogger("test")));
            VillagerVillageKeyMigration.run(database, Logger.getLogger("test")).orElseThrow();
            assertEquals(3, rows(database, "dirt_pits", KEPT), "the move went through");
            assertEquals(0, rows(database, "dirt_pit_tops", SECOND), "the orphan top under an earlier key is gone");
            assertEquals("kept", database.read(connection -> {
                try (PreparedStatement statement = connection.prepareStatement("SELECT shape FROM walls WHERE village_key = ?")) {
                    statement.setString(1, KEPT);
                    try (ResultSet result = statement.executeQuery()) {
                        return result.next() ? result.getString(1) : "";
                    }
                }
            }), "the plan drawn round every bed the village has");
        }
    }
}
