package ai.epic.villagers.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link VillagerWorldReset}: a world a new one replaced loses every row Villagers kept of it, its
 * characters' rows and the obligations they owed players with it, in one warning block, while another world's rows stay
 * and the file stores with them; a reset of the only world held removes the file stores and keeps the configuration; an
 * unchanged world and a first start change nothing. Repair claims and player-edit protections belong to the world that
 * supplied them even when it has no resident rows.
 */
final class VillagerWorldResetTest {
    private static final UUID OLD = UUID.fromString("20469983-50c6-46f0-9d4e-ef03d37d64e5");
    private static final UUID OTHER = UUID.fromString("7a1f0000-0000-4000-8000-000000000001");

    @TempDir
    Path folder;

    private final List<String> warned = new ArrayList<>();
    private final Logger logger = Logger.getLogger("world-reset-test");

    VillagerWorldResetTest() {
        this.logger.setUseParentHandlers(false);
        this.logger.addHandler(new Handler() {
            @Override
            public void publish(final LogRecord record) {
                VillagerWorldResetTest.this.warned.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
    }

    private VillagerDatabase open() throws IOException {
        return VillagerDatabase.open(this.folder.resolve(VillagerDatabase.FILE_NAME));
    }

    private void stores() throws IOException {
        Files.writeString(this.folder.resolve("config.yml"), "kept: true\n");
        Files.writeString(this.folder.resolve("config.yml.bak"), "kept: true\n");
        Files.writeString(this.folder.resolve("hostility.yml"), "schema-version: 1\n");
        Files.writeString(this.folder.resolve("label-preferences.yml"), "schema-version: 1\nhidden: []\n");
        Files.writeString(this.folder.resolve("residents.yml"), "old: true\n");
        Files.writeString(this.folder.resolve("parking.yml"), "parked: []\n");
        Files.createDirectories(this.folder.resolve("plans"));
        Files.writeString(this.folder.resolve("plans").resolve("old.yml"), "x: 1\n");
    }

    private static void village(final VillagerDatabase database, final UUID world, final String identity) throws IOException {
        final String key = world + ":10:64:20";
        database.write(connection -> {
            run(connection, "INSERT INTO residents VALUES (?, ?, ?, 10, 64, 20, 'farmer', 'female', 'STANDARD', 'Alma', 0)",
                key, identity, world.toString());
            run(connection, "INSERT INTO farm_plots VALUES (?, 0, 0, 64, 'SMALL', 'wheat', 1)", key);
            run(connection, "INSERT INTO farm_plot_waits VALUES (?, 5, 0)", key + "|0,0");
            run(connection, "INSERT INTO village_names VALUES (?, 'Stonewatch', 'minds')", key);
            run(connection, "INSERT INTO dispositions VALUES (?, 'generosity', 0.5, 'minds')", identity);
            run(connection, "INSERT INTO relation_standing VALUES (?, 'liked_player', ?)", identity, UUID.randomUUID().toString());
            run(connection,"INSERT INTO relation_met_players VALUES (?, ?)",identity,UUID.randomUUID().toString());
            run(connection,"INSERT INTO resident_player_contacts VALUES (?, ?)",identity,UUID.randomUUID().toString());
            run(connection,"INSERT INTO mount_attempts VALUES (?, ?, ?, ?, ?, '', 1, 0)",UUID.randomUUID().toString(),identity,
                world.toString(),UUID.randomUUID().toString(),UUID.randomUUID().toString());
            run(connection,"INSERT INTO resident_event_journal VALUES (?, ?, ?, ?, X'0102', 'fixture')",OLD.equals(world)?"1":"2",UUID.randomUUID().toString(),world.toString(),identity);
            run(connection, "INSERT INTO player_item_authorizations VALUES (?, ?, X'01', 'fixture', 'OPEN', NULL)",
                UUID.randomUUID().toString(),world.toString());
            run(connection, "INSERT INTO player_handover_reservations VALUES (?, ?, ?, 'merchant_result', 'minecraft:emerald', 1, 1, 'fixture', ?)",
                UUID.randomUUID().toString(),UUID.randomUUID().toString(),world.toString(),UUID.randomUUID().toString());
            run(connection, "INSERT INTO growth_owed VALUES (?, 1, 64, 1, 100)", world.toString());
            run(connection, "INSERT INTO guest_beds VALUES (?, ?, 1, 64, 2, 'EAST', '', 1)", identity, world.toString());
            run(connection, "INSERT INTO guest_bed_crafts VALUES (?, ?, ?, ?, NULL, 'minecraft:straw_bed', 1, 'UNKNOWN', NULL, '', 'uncertain')",
                identity, world.toString(), UUID.randomUUID().toString(), UUID.randomUUID().toString());
            run(connection, "INSERT INTO craft_tasks VALUES (?, ?, ?, ?, 'player', ?, 'original full task', X'01', 'REVIEW_REQUIRED', 'unknown commit')",
                UUID.randomUUID().toString(), world.toString(), identity, UUID.randomUUID().toString(), UUID.randomUUID().toString());
            run(connection, "INSERT INTO craft_uses VALUES (?, ?, ?, ?, 'exact observed receipt')",
                UUID.randomUUID().toString(), world.toString(), identity, UUID.randomUUID().toString());
            run(connection, "INSERT INTO animal_pens VALUES (?, ?, ?, 'minecraft:sheep', 30, 64, 40, 'minecraft:oak_fence', 'minecraft:oak_fence_gate', 0, '', '', '', 0)",
                UUID.randomUUID().toString(), key, world.toString());
            run(connection, "INSERT INTO obligation_returns VALUES (?, ?, ?, ?, 'minecraft:cobblestone', 16, ?, NULL, ?, '', 'MOVED', 'audited', 1)",
                UUID.randomUUID().toString(), identity, world.toString(), UUID.randomUUID().toString(),
                UUID.randomUUID().toString(), UUID.randomUUID().toString());
            run(connection, "INSERT INTO obligations VALUES (?, ?, ?, 'minecraft:bread', 3, 'OWED', '', '', 'hire', '', 0, 0, 0, 0)",
                UUID.randomUUID().toString(), identity, UUID.randomUUID().toString());
            run(connection, "INSERT INTO obligations VALUES (?, ?, '', 'minecraft:wheat', 2, 'OWED', '', '', 'store', '', 0, 0, 0, 0)",
                UUID.randomUUID().toString(), identity);
        });
    }

    private static void run(final Connection connection, final String sql, final String... arguments) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int index = 0; index < arguments.length; index++) {
                statement.setString(index + 1, arguments[index]);
            }
            statement.executeUpdate();
        }
    }

    private static int rows(final VillagerDatabase database, final String table) throws IOException {
        return database.read(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM " + table);
                ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getInt(1) : 0;
            }
        });
    }

    @Test
    void aReplacedWorldLosesEverythingKeptOfItAndAnotherWorldKeepsItsRowsAndTheStores() throws IOException {
        this.stores();
        try (VillagerDatabase database = this.open()) {
            village(database, OLD, "identity-old");
            village(database, OTHER, "identity-other");
            final Optional<VillagerWorldReset.Report> report = VillagerWorldReset.run(database, this.folder,
                held -> held.contains(OLD) ? Set.of(OLD) : Set.of(), this.logger);

            assertTrue(report.isPresent());
            assertEquals(1, report.orElseThrow().residents());
            assertEquals(1, report.orElseThrow().owedToPlayers(), "the obligation to a player, not the store's");
            for (String table : List.of("residents", "farm_plots", "farm_plot_waits", "village_names", "dispositions", "relation_standing", "relation_met_players", "resident_player_contacts",
                "player_handover_reservations", "player_item_authorizations", "growth_owed", "obligation_returns", "guest_beds", "guest_bed_crafts", "animal_pens", "craft_tasks", "craft_uses", "mount_attempts", "resident_event_journal")) {
                assertEquals(1, rows(database, table), table + ": the other world's row stays");
            }
            assertEquals(2, rows(database, "obligations"), "the other world's two");
            assertTrue(report.orElseThrow().storesKept());
            assertTrue(Files.exists(this.folder.resolve("hostility.yml")), "not kept by world, so kept while another world is held");
            assertEquals(1, this.warned.size(), "one warning block");
            assertTrue(this.warned.getFirst().contains("obligations owed to players dropped: 1"), this.warned.getFirst());
        }
    }

    @Test
    void theOnlyWorldReplacedRemovesTheStoresAndKeepsTheConfiguration() throws IOException {
        this.stores();
        try (VillagerDatabase database = this.open()) {
            village(database, OLD, "identity-old");
            // A character that died and was replaced long ago: in no resident, debt or trip, its rows still held.
            database.write(connection -> {
                run(connection, "INSERT INTO dispositions VALUES ('identity-dead', 'generosity', 0.5, 'minds')");
                run(connection, "INSERT INTO obligations VALUES ('dead-owed', 'identity-dead', ?, 'minecraft:bread', 1, 'OWED', '', '', 'hire', '',"
                    + " 0, 0, 0, 0)", UUID.randomUUID().toString());
            });
            final VillagerWorldReset.Report report = VillagerWorldReset.run(database, this.folder, held -> held, this.logger).orElseThrow();
            assertEquals(0, rows(database, "residents"));
            assertEquals(0, rows(database, "obligations"));
            assertEquals(0, rows(database, "obligation_returns"));
            assertEquals(0, rows(database, "player_item_authorizations"));
            assertEquals(0, rows(database, "player_handover_reservations"));
            assertEquals(0, rows(database, "guest_beds"));
            assertEquals(0, rows(database, "guest_bed_crafts"));
            assertEquals(0, rows(database, "craft_tasks"));
            assertEquals(0, rows(database, "craft_uses"));
            assertEquals(0, rows(database, "dispositions"), "a long-dead character's rows go too, no world of Villagers' being left");
            assertEquals(0, rows(database,"relation_met_players"));
            assertEquals(0, rows(database,"resident_player_contacts"));
            assertEquals(0, rows(database,"mount_attempts"));
            assertEquals(0, rows(database,"resident_event_journal"));
            assertEquals(2, report.owedToPlayers(), "the living one's and the dead one's");
            assertEquals(List.of("hostility.yml", "parking.yml", "residents.yml", "plans"), report.stores(),
                "the world's stores and the old files no build reads");
            assertTrue(Files.exists(this.folder.resolve("label-preferences.yml")), "a player's label setting survives a reset");
            assertFalse(Files.exists(this.folder.resolve("plans")));
            assertTrue(Files.exists(this.folder.resolve("config.yml")) && Files.exists(this.folder.resolve("config.yml.bak")));
            assertTrue(Files.exists(this.folder.resolve(VillagerDatabase.FILE_NAME)), "the database stays, its meta with it");
        }
    }

    @Test
    void anUnchangedWorldAndAFirstStartChangeNothing() throws IOException {
        this.stores();
        try (VillagerDatabase database = this.open()) {
            final boolean[] asked = {false};
            assertTrue(VillagerWorldReset.run(database, this.folder, held -> {
                asked[0] = true;
                return held;
            }, this.logger).isEmpty(), "a first start: nothing held");
            assertFalse(asked[0], "and Core is not asked");

            village(database, OLD, "identity-old");
            assertTrue(VillagerWorldReset.run(database, this.folder, held -> Set.of(), this.logger).isEmpty(), "unchanged");
            assertEquals(1, rows(database, "residents"));
            assertTrue(Files.exists(this.folder.resolve("hostility.yml")));
            assertTrue(this.warned.isEmpty());
        }
    }

    @Test
    void coresRecordNamesTheHeldIdsAReplacementTookAndAnUnansweredCallClearsNothing() throws IOException {
        final ai.epic.core.api.world.WorldReplacement swap = new ai.epic.core.api.world.WorldReplacement("minecraft:overworld", OLD,
            Optional.empty(), 2L, java.time.Instant.EPOCH);
        final ai.epic.core.api.world.WorldReplacement elsewhere = new ai.epic.core.api.world.WorldReplacement("example:fixture",
            UUID.randomUUID(), Optional.empty(), 2L, java.time.Instant.EPOCH);
        assertEquals(Set.of(OLD), VillagerWorldReset.fromCore(() -> ai.epic.core.api.ApiResult.success(List.of(swap, elsewhere)))
            .replaced(Set.of(OLD, OTHER)), "only an id it holds, whatever else Core saw replaced");
        assertTrue(VillagerWorldReset.fromCore(() -> ai.epic.core.api.ApiResult.success(List.of())).replaced(Set.of(OLD)).isEmpty(),
            "a first start or an unchanged world: no replacement");
        this.stores();
        try (VillagerDatabase database = this.open()) {
            village(database, OLD, "identity-old");
            final VillagerWorldReset.Replacements unanswered = VillagerWorldReset.fromCore(
                () -> ai.epic.core.api.ApiResult.failure(ai.epic.core.api.ApiOutcome.UNAVAILABLE, "core_unavailable", "down"));
            org.junit.jupiter.api.Assertions.assertThrows(IOException.class,
                () -> VillagerWorldReset.run(database, this.folder, unanswered, this.logger));
            assertEquals(1, rows(database, "residents"), "nothing cleared");
        }
    }

    @Test
    void repairClaimsAndPlayerEditsSurviveOnlyInTheirOriginalWorld() throws IOException {
        try (VillagerDatabase database = this.open()) {
            for (UUID world : List.of(OLD, OTHER)) {
                database.write(connection -> {
                    run(connection, "INSERT INTO mob_ground_damage(village_key,world_id,x,y,z,original_block_data,cause) VALUES (?, ?, 10, 64, 20, 'minecraft:dirt', 'CREEPER')",
                        world + ":10:64:20", world.toString());
                    run(connection, "INSERT INTO player_ground_edits VALUES (?, 11, 64, 20)", world.toString());
                    run(connection, "INSERT INTO plan_damage VALUES (?, ?, 12, 64, 20, 'minecraft:oak_planks')",
                        world + ":10:64:20", world.toString());
                });
            }
            VillagerWorldReset.run(database, this.folder, held -> {
                assertEquals(Set.of(OLD, OTHER), held);
                return Set.of(OLD);
            }, this.logger).orElseThrow();
            for (String table : List.of("mob_ground_damage", "player_ground_edits", "plan_damage")) {
                final List<String> retained = database.read(connection -> {
                    try (PreparedStatement query = connection.prepareStatement("SELECT world_id FROM " + table);
                        ResultSet result = query.executeQuery()) {
                        final List<String> ids = new ArrayList<>();
                        while (result.next()) {
                            ids.add(result.getString(1));
                        }
                        return ids;
                    }
                });
                assertEquals(List.of(OTHER.toString()), retained, table);
            }
        }
    }

    @Test
    void everyTableKeyedByAWorldAVillageAPlotOrACharacterIsInTheResetsLists() throws IOException {
        // villagers-review on 1acd5f76: a table added later with such a column, and left out of the lists, would survive a
        // new world with the old one's rows.
        try (VillagerDatabase database = this.open()) {
            final List<String> missed = database.read(connection -> {
                final List<String> tables = new ArrayList<>();
                try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'");
                    ResultSet names = statement.executeQuery()) {
                    while (names.next()) {
                        tables.add(names.getString(1));
                    }
                }
                final List<String> left = new ArrayList<>();
                for (String table : tables) {
                    try (PreparedStatement statement = connection.prepareStatement("PRAGMA table_info(" + table + ")");
                        ResultSet columns = statement.executeQuery()) {
                        while (columns.next()) {
                            final String column = columns.getString("name");
                            final boolean listed = switch (column) {
                                case "world_id" -> VillagerWorldReset.WORLD_TABLES.contains(table);
                                case "village_key" -> VillagerWorldReset.VILLAGE_TABLES.contains(table);
                                case "plot_key" -> VillagerWorldReset.PLOT_TABLES.contains(table);
                                // The residents table holds the characters and goes by its world id.
                                case "identity_id" -> VillagerWorldReset.IDENTITY_TABLES.contains(table) || "residents".equals(table);
                                case "home_village", "host_village" -> "trader_trips".equals(table);
                                default -> true;
                            };
                            if (!listed) {
                                left.add(table + "." + column);
                            }
                        }
                    }
                }
                return left;
            });
            assertTrue(missed.isEmpty(), "tables keyed by a world, village, plot or character the reset leaves alone: " + missed);
        }
    }
}
