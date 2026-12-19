package ai.epic.villagers.service;

import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerWorldReset;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class VillagerVillageJournalTest {
    @TempDir Path folder;
    final UUID world=UUID.randomUUID();
    final String village=world+":1:64:2";
    VillagerDatabase open() throws IOException { return VillagerDatabase.open(folder.resolve("villagers.db")); }

    @Test void streamSourcesPositionsAndFailuresAreIndependent() throws Exception {
        UUID residentSource,villageSource,event=UUID.randomUUID();long last;
        try(var db=open();var residents=new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.RESIDENT);
            var villages=new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.VILLAGE)) {
            residentSource=residents.source();villageSource=villages.source();assertNotEquals(residentSource,villageSource);
            assertEquals(2,residents.append(UUID.randomUUID(),world,UUID.randomUUID().toString(),new byte[]{1}).sequence());
            last=villages.append(event,world,village,new byte[]{2}).sequence();assertEquals(2,last);
            db.write(c->{try(var sql=c.createStatement()){sql.execute("CREATE TRIGGER refuse_village BEFORE INSERT ON village_event_journal BEGIN SELECT RAISE(FAIL,'injected'); END");}});
            assertThrows(IOException.class,()->villages.append(UUID.randomUUID(),world,village,new byte[]{3}));
            assertThrows(IOException.class,()->villages.replay(Optional.empty(),0,256));
            assertEquals(3,residents.append(UUID.randomUUID(),world,UUID.randomUUID().toString(),new byte[]{4}).sequence());
            db.write(c->{try(var sql=c.createStatement()){sql.execute("DROP TRIGGER refuse_village");}});
            villages.recoverGap();
            assertEquals("append_or_commit_outcome_unconfirmed",villages.replay(Optional.of(villageSource),last,256).entries().getFirst().gap());
        }
        try(var db=open();var residents=new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.RESIDENT);
            var villages=new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.VILLAGE)) {
            assertEquals(residentSource,residents.source());assertEquals(villageSource,villages.source());
            final var retained=villages.replay(Optional.of(villageSource),1,256).entries().getFirst();
            assertEquals(event,retained.event());assertEquals(village,retained.subject());assertArrayEquals(new byte[]{2},retained.payload());
        }
    }

    @Test void actualWorldReplacementAdvancesBothSourcesAndClearsOnlyReplacedPayloads() throws Exception {
        UUID rs,vs;long rh,vh;
        try(var db=open()) {
            try(var residents=new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.RESIDENT);
                var villages=new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.VILLAGE)) {
                rs=residents.source();vs=villages.source();
                rh=residents.append(UUID.randomUUID(),world,UUID.randomUUID().toString(),new byte[]{1}).sequence();
                vh=villages.append(UUID.randomUUID(),world,village,new byte[]{2}).sequence();
            }
            assertTrue(VillagerWorldReset.run(db,folder,held->Set.of(world),Logger.getLogger("test")).isPresent());
        }
        try(var db=open();var residents=new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.RESIDENT);
            var villages=new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.VILLAGE)) {
            assertEquals(rs,residents.source());assertEquals(vs,villages.source());
            assertEquals("world_history_replaced",residents.replay(Optional.of(rs),rh,256).entries().getFirst().gap());
            assertEquals("world_history_replaced",villages.replay(Optional.of(vs),vh,256).entries().getFirst().gap());
            assertTrue(villages.replay(Optional.of(vs),0,256).entries().stream().allMatch(VillagerPublicationJournal.Entry::isGap));
        }
    }
}
