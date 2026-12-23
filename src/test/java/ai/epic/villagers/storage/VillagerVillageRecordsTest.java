package ai.epic.villagers.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link VillagerVillageRecords} over a real database: it counts the rows the dump writes and names the same
 * tables as unscoped, reads one table a page at a time in the order written, gives a binary value by its size and a long
 * text by its start, and says of a key nothing is saved under that it is not known. A read writes no file and no row.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerVillageRecordsTest {
    private static final Pattern COUNT = Pattern.compile("\\{\"table\":\"([a-z0-9_]+)\",\"scope\":\"[a-z_]+\",\"rows\":(\\d+)}");

    @TempDir
    Path folder;

    private VillagerDatabase database;
    private VillagerVillageRecords records;

    @BeforeEach
    void twoVillages(final VillagerDatabase testDatabase) throws IOException {
        this.database = testDatabase;
        this.records = new VillagerVillageRecords(testDatabase);
        testDatabase.write(connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("INSERT INTO village_keys VALUES('bed-a','village-a'),('bed-c','village-a'),('bed-b','village-ab')");
                statement.execute("INSERT INTO residents VALUES"
                    + "('bed-a','char-a','world',1,64,1,'farmer','female','STANDARD','Ada',12),"
                    + "('bed-c','char-c','world',5,64,1,'guard','female','DAY_GUARD','Cleo',14),"
                    + "('bed-b','char-b','world',2,64,1,'farmer','male','STANDARD','Bob',13)");
                statement.execute("INSERT INTO farm_frame_waits(village_key,frame) VALUES('village-a','minecraft:dirt'),('village-ab','other-village')");
                statement.execute("INSERT INTO relations VALUES('char-a','friend','none','operator'),('char-b','other-member','none','operator')");
                statement.execute("INSERT INTO farm_plot_waits VALUES('village-a|10,20',123,0),('village-ab|10,20',999,0)");
                statement.execute("INSERT INTO village_plans VALUES('village-a',X'00FF1122')");
            }
        });
    }

    private VillagerVillageRecords.Records read(final String village, final String table, final int offset, final int limit) throws IOException {
        return this.records.read(village, Optional.ofNullable(table), offset, limit);
    }

    @Test
    void countsTheRowsTheDumpWritesAndNamesTheSameTablesAsUnscoped() throws IOException {
        final VillagerVillageRecords.Records counted = this.read("village-a", null, 0, 25);

        final VillagerVillageDump.Report dump = new VillagerVillageDump(this.database, this.folder).capture("village-a");
        final Map<String, Integer> dumped = new TreeMap<>();
        for (final Matcher line = COUNT.matcher(Files.readString(dump.file())); line.find();) {
            dumped.put(line.group(1), Integer.parseInt(line.group(2)));
        }
        assertEquals(dumped, counted.counts());
        assertEquals(dump.unscoped(), counted.unscoped());
        assertEquals(dump.rows(), counted.counts().values().stream().mapToInt(Integer::intValue).sum());
        assertEquals(2, counted.counts().get("residents"));
        assertEquals(1, counted.counts().get("relations"), "a member's own row, by its character");
        assertEquals(1, counted.counts().get("farm_plot_waits"), "not the village whose key begins the same");
        assertTrue(counted.known());
        assertTrue(counted.rows().isEmpty(), "no table was asked for");
    }

    @Test
    void readsOneTableAPageAtATimeInTheOrderWritten() throws IOException {
        final List<Map<String, Object>> first = this.read("village-a", "residents", 0, 1).rows();
        final List<Map<String, Object>> second = this.read("village-a", "residents", 1, 1).rows();

        assertEquals("Ada", first.getFirst().get("identity_name"));
        assertEquals(1, first.size());
        assertEquals("Cleo", second.getFirst().get("identity_name"));
        assertTrue(this.read("village-a", "residents", 2, 1).rows().isEmpty());
        assertTrue(this.read("village-a", "player_item_authorizations", 0, 25).rows().isEmpty(), "its rows do not say which village they are of");
    }

    @Test
    void aBinaryValueIsGivenByItsSizeAndALongTextByItsStart() throws IOException {
        this.database.write(connection -> {
            try (var statement = connection.prepareStatement("INSERT INTO village_names VALUES('village-a', ?, 'operator')")) {
                statement.setString(1, "x".repeat(VillagerVillageRecords.MAX_TEXT + 1));
                statement.executeUpdate();
            }
        });

        assertTrue(this.read("village-a", "village_plans", 0, 25).rows().getFirst().containsValue(new VillagerVillageRecords.Binary(4)));
        assertTrue(this.read("village-a", "village_names", 0, 25).rows().getFirst().containsValue(
            new VillagerVillageRecords.LongText("x".repeat(VillagerVillageRecords.MAX_TEXT), VillagerVillageRecords.MAX_TEXT + 1)));
    }

    @Test
    void aKeyNothingIsSavedUnderIsNotKnownAndIsNeverReadAsSql() throws IOException {
        assertFalse(this.read("village-z", null, 0, 25).known());
        assertFalse(this.read("' OR 1=1 --", "residents", 0, 25).known());
        assertTrue(this.read("' OR 1=1 --", "residents", 0, 25).rows().isEmpty());
        for (final String impossible : new String[] {null, " ", "v".repeat(257)}) {
            assertThrows(IOException.class, () -> this.records.read(impossible, Optional.empty(), 0, 25));
        }
    }

    @Test
    void aReadLeavesNoTrace() throws IOException {
        final Path file = this.database.file();
        final List<Path> before;
        try (var beside = Files.list(file.getParent())) {
            before = beside.sorted().toList();
        }
        final int version = this.dataVersion();

        this.read("village-a", "residents", 0, 25);

        try (var beside = Files.list(file.getParent())) {
            assertEquals(before, beside.sorted().toList(), "no file is written beside the database");
        }
        assertEquals(version, this.dataVersion(), "no other connection changed the database");
    }

    /** SQLite counts here what connections other than the writer changed. */
    private int dataVersion() throws IOException {
        return this.database.read(connection -> {
            try (var statement = connection.createStatement(); var row = statement.executeQuery("PRAGMA data_version")) {
                return row.next() ? row.getInt(1) : -1;
            }
        });
    }
}
