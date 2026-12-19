package ai.epic.villagers.storage;

import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Real committed WAL snapshot, exact scoping/opaque values, bounded all-or-refused artifacts. */
final class VillagerVillageDumpTest {
    @TempDir Path directory;
    @Test void dumpsOnlyExactVillageAndCurrentMembersWithAllValuesUnchanged()throws Exception {
        try(var db=VillagerDatabase.open(directory.resolve("villagers.db"))) {
            db.write(c->{try(var s=c.createStatement()) {
                s.execute("INSERT INTO village_keys VALUES('bed-a','village-a'),('bed-b','village-ab')");
                s.execute("INSERT INTO residents VALUES('bed-a','char-a','world',1,64,1,'farmer','female','STANDARD','Ada',12),('bed-b','char-b','world',2,64,1,'farmer','male','STANDARD','Bob',13)");
                s.execute("INSERT INTO farm_frame_waits(village_key,frame) VALUES('village-a','minecraft:dirt'),('village-ab','other-village-marker')");
                s.execute("INSERT INTO relations VALUES('char-a','opaque-owner-friend','none','operator'),('char-b','other-member-marker','none','operator')");
                s.execute("INSERT INTO farm_plot_waits VALUES('village-a|10,20',123,0),('village-ab|10,20',999,0)");
                s.execute("INSERT INTO village_plans VALUES('village-a',X'00FF1122')");
            }});
            Path output=directory.resolve("dumps");var dump=new VillagerVillageDump(db,output).capture("village-a");
            String text=Files.readString(dump.file());assertTrue(text.contains("opaque-owner-friend"));assertTrue(text.contains("minecraft:dirt"));
            assertTrue(text.contains("village-a|10,20"));assertTrue(text.contains("AP8RIg=="));assertFalse(text.contains("other-village-marker"));assertFalse(text.contains("other-member-marker"));
            assertTrue(dump.unscoped().contains("player_item_authorizations"),"opaque world-only authority is not falsely reconstructed from current roster");
            assertTrue(text.contains("not_village_addressable"));assertEquals(dump.bytes(),Files.size(dump.file()));
            assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(dump.file()))),dump.sha256());
            assertEquals("other-village-marker",db.read(c->{try(var s=c.createStatement();var r=s.executeQuery("SELECT frame FROM farm_frame_waits WHERE village_key='village-ab'")){r.next();return r.getString(1);}}));
        }
    }
    @Test void readOnlySnapshotSeesCommittedWalAndNeverCommitsOrChangesRuntimeWriter()throws Exception {
        try(var db=VillagerDatabase.open(directory.resolve("villagers.db"))) {
            db.write(c->{try(var s=c.createStatement()){s.execute("INSERT INTO farm_frame_waits(village_key,frame) VALUES('village-a','committed')");}});
            db.write(c->{try(var s=c.createStatement()){s.execute("UPDATE farm_frame_waits SET frame='uncommitted'");}
                String read=db.snapshot(snapshot->{try(var s=snapshot.createStatement();var r=s.executeQuery("SELECT frame FROM farm_frame_waits")){r.next();return r.getString(1);}});
                assertEquals("committed",read);
            });
            assertEquals("uncommitted",db.read(c->{try(var s=c.createStatement();var r=s.executeQuery("SELECT frame FROM farm_frame_waits")){r.next();return r.getString(1);}}));
            assertThrows(IOException.class,()->db.snapshot(c->{try(var s=c.createStatement()){s.execute("DELETE FROM farm_frame_waits");}return null;}));
        }
    }
    @Test void oversizedOrUnknownVillageNeverPublishesAPartialDumpOrAllowsSqlInjection()throws Exception {
        try(var db=VillagerDatabase.open(directory.resolve("villagers.db"))) {
            Path output=directory.resolve("dumps");var dump=new VillagerVillageDump(db,output);
            assertThrows(IOException.class,()->dump.capture("' OR 1=1 --"));assertFalse(Files.exists(output));
            db.write(c->{try(var s=c.prepareStatement("INSERT INTO village_plans VALUES(?,?)")){s.setString(1,"village-a");s.setBytes(2,new byte[VillagerVillageDump.MAX_BYTES+1]);s.executeUpdate();}});
            assertThrows(IOException.class,()->dump.capture("village-a"));assertFalse(Files.exists(output));
            long kept=db.read(c->{try(var s=c.createStatement();var r=s.executeQuery("SELECT count(*) FROM village_plans")){r.next();return r.getLong(1);}});
            assertEquals(1L,kept);
        }
    }
    @Test void textEscapingAndSavedOrphanVillageNeedNoCurrentLiveBodyOrNativeReads()throws Exception {
        try(var db=VillagerDatabase.open(directory.resolve("villagers.db"))) {
            String opaque="line\"\\\n\tvalue";
            db.write(c->{try(var s=c.prepareStatement("INSERT INTO village_names VALUES(?,?,?)")){s.setString(1,"orphan-key");s.setString(2,opaque);s.setString(3,"operator");s.executeUpdate();}});
            var dump=new VillagerVillageDump(db,directory.resolve("dumps")).capture("orphan-key");
            String text=Files.readString(dump.file(),StandardCharsets.UTF_8);assertTrue(text.contains("line\\\"\\\\\\n\\tvalue"));assertTrue(text.contains("current_recorded_beds_only"));
            assertEquals(1,dump.rows());
        }
    }
}
