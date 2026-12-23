package ai.epic.villagers.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests {@link VillagerVillageForget} on a real SQLite file: recording a scope deletes nothing, the
 * start-time purge deletes one village's saved rows and its characters' rows, a player debt among
 * them, and keeps the resident row, the publication journal, the barred beds and a neighbouring
 * village whose key shares the prefix; a restore lifts the bar.
 */
final class VillagerVillageForgetTest {
    private static final String WORLD="125c0246-455c-493f-afa1-26d2a47908d5";
    private static final String A=WORLD+":1:64:1",AB=WORLD+":900:64:900";
    @TempDir Path directory;

    private VillagerDatabase open() throws IOException { return VillagerDatabase.open(this.directory.resolve("villagers.db")); }

    private static void seed(final VillagerDatabase db) throws IOException {
        db.write(c->{try(var s=c.createStatement()) {
            s.execute("INSERT INTO village_keys VALUES('"+A+"','village-a'),('"+AB+"','village-ab')");
            s.execute("INSERT INTO residents VALUES('"+A+"','char-a','"+WORLD+"',1,64,1,'farmer','female','STANDARD','Ada',1),('"+AB+"','char-b','"+WORLD+"',900,64,900,'farmer','male','STANDARD','Ben',2)");
            s.execute("INSERT INTO farm_plots VALUES('village-a',1,2,63,'SMALL','wheat',0),('village-ab',3,4,63,'SMALL','wheat',0)");
            s.execute("INSERT INTO farm_plot_waits VALUES('village-a|1,2',99,0),('village-ab|3,4',88,0)");
            s.execute("INSERT INTO village_plans VALUES('village-a',X'001122FF'),('village-ab',X'00')");
            s.execute("INSERT INTO quarries VALUES('village-a',5,5,64,0,60,3,0),('village-ab',9,9,64,0,60,3,0)");
            s.execute("INSERT INTO quarry_stairs VALUES('village-a',1,4,7),('village-ab',1,2,3)");
            s.execute("INSERT INTO stumps VALUES('village-a','"+WORLD+"',1,64,1,'oak',5,2,2)");
            s.execute("INSERT INTO plan_damage VALUES('village-a','"+WORLD+"',1,64,1,'minecraft:oak_planks')");
            s.execute("INSERT INTO obligations VALUES('debt-a','char-a','player-a','minecraft:emerald',3,'OWED','','request-a','PRICE','',0,0,0,0),"
                +"('debt-b','char-b','player-a','minecraft:emerald',1,'OWED','','request-b','PRICE','',0,0,0,0)");
            s.execute("INSERT INTO dispositions VALUES('char-a','KINDNESS',0.5,'test'),('char-b','KINDNESS',0.5,'test')");
            s.execute("INSERT INTO trader_trips VALUES('char-a','visit','actor','village-a','village-ab','OUT',NULL,'','',0)");
            s.execute("INSERT INTO village_event_journal VALUES(1,'event-1','"+WORLD+"','village-a',X'00','hash')");
        }});
    }

    private static long count(final VillagerDatabase db,final String table,final String where) throws IOException {
        return db.read(c->{try(var s=c.createStatement();var r=s.executeQuery("SELECT count(*) FROM "+table+" WHERE "+where)){r.next();return r.getLong(1);}});
    }

    private static VillagerVillageForget.Scope scope(final VillagerVillageForget forget) throws IOException {
        return new VillagerVillageForget.Scope("village-a",forget.keptBeds("village-a"),List.of("char-a"));
    }

    @Test void recordingBarsTheBedsAndThePurgeAtStartDeletesOnlyThatVillagesSavedRows() throws Exception {
        try(var db=open()) {
            seed(db);final var forget=new VillagerVillageForget(db);
            assertEquals(List.of(new VillagerVillageForget.Owed("char-a","player-a","minecraft:emerald",3)),forget.owedToPlayers(List.of("char-a")));
            assertEquals(List.of("char-b","char-a"),forget.owedToPlayers(List.of("char-b","nobody","char-a")).stream()
                .map(VillagerVillageForget.Owed::identity).toList(),"in the order asked for");
            forget.record(scope(forget),Instant.parse("2026-11-22T12:00:00Z"));
            forget.recordRemoved("village-a",java.util.UUID.fromString(WORLD),List.of("char-a"));
            assertEquals(1,count(db,"farm_plots","village_key='village-a'"),"recording deletes nothing");
            assertEquals(List.of(A),forget.beds().stream().map(VillagerVillageForget.Bed::bedSlotKey).toList());
            assertEquals(1,forget.beds().getFirst().x());
        }
        try(var db=open()) {
            final var rows=VillagerVillageForget.purge(db);
            for(String table:new String[]{"farm_plots","village_plans","quarries","quarry_stairs","stumps","village_keys","plan_damage"}) {
                assertEquals(0,count(db,table,"village_key='village-a'"),table);
                assertEquals(1,rows.get(table),table);
            }
            assertEquals(0,count(db,"farm_plot_waits","plot_key='village-a|1,2'"));
            assertEquals(0,count(db,"obligations","identity_id='char-a'"),"the removed character's debt to a player goes");
            assertEquals(0,count(db,"dispositions","identity_id='char-a'"));
            assertEquals(0,count(db,"trader_trips","home_village='village-a'"));
            assertEquals(1,count(db,"farm_plots","village_key='village-ab'"),"a key that shares the prefix is another village");
            assertEquals(1,count(db,"farm_plot_waits","plot_key='village-ab|3,4'"));
            assertEquals(1,count(db,"quarry_stairs","village_key='village-ab'"));
            assertEquals(1,count(db,"obligations","identity_id='char-b'"));
            assertEquals(1,count(db,"dispositions","identity_id='char-b'"));
            assertEquals(2,count(db,"residents","1=1"),"the roster removes residents itself, so their removal is published");
            assertEquals(1,count(db,"village_event_journal","1=1"),"a publication journal keeps its rows for its readers");
            assertEquals(1,new VillagerVillageForget(db).beds().size(),"the bar outlives the purge");
            assertTrue(VillagerVillageForget.purge(db).isEmpty(),"nothing is left for a second start");
        }
    }

    @Test void rowsWrittenAgainAfterTheForgetGoAtTheNextStart() throws Exception {
        try(var db=open()) {
            seed(db);final var forget=new VillagerVillageForget(db);
            forget.record(scope(forget),Instant.EPOCH);VillagerVillageForget.purge(db);
            db.write(c->{try(var s=c.createStatement()){s.execute("INSERT INTO village_plans VALUES('village-a',X'11')");}});
            assertEquals(1,VillagerVillageForget.purge(db).get("village_plans"));
            assertEquals(0,count(db,"village_plans","village_key='village-a'"));
        }
    }

    @Test void aRestoreLiftsTheBarAndStopsThePurge() throws Exception {
        try(var db=open()) {
            seed(db);final var forget=new VillagerVillageForget(db);
            forget.record(scope(forget),Instant.EPOCH);
            assertEquals(0,forget.restore("village-ab"));assertEquals(1,forget.restore("village-a"));
            assertTrue(forget.beds().isEmpty());
            assertTrue(VillagerVillageForget.purge(db).isEmpty());
            assertEquals(1,count(db,"farm_plots","village_key='village-a'"));
        }
    }

    @Test void theFingerprintNamesTheVillageItsBedsAndItsCharacters() throws Exception {
        final var bed=VillagerVillageForget.Bed.of(A,"village-a");final var other=VillagerVillageForget.Bed.of(AB,"village-a");
        final var first=new VillagerVillageForget.Scope("village-a",List.of(bed,other),List.of("b","a"));
        assertEquals(first.fingerprint(),new VillagerVillageForget.Scope("village-a",List.of(other,bed),List.of("a","b")).fingerprint());
        assertNotEquals(first.fingerprint(),new VillagerVillageForget.Scope("village-a",List.of(bed),List.of("a","b")).fingerprint());
        assertNotEquals(first.fingerprint(),new VillagerVillageForget.Scope("village-a",List.of(bed,other),List.of("a")).fingerprint());
        assertNotEquals(first.fingerprint(),new VillagerVillageForget.Scope("village-b",List.of(bed,other),List.of("a","b")).fingerprint());
        assertEquals(12,first.fingerprint().length());
        assertThrows(IOException.class,()->VillagerVillageForget.Bed.of("not-a-bed","village-a"));
    }
}
