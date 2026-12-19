package ai.epic.villagers.service;

import static org.junit.jupiter.api.Assertions.*;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class VillagerResidentJournalTest {
    @TempDir Path folder;
    final UUID world=UUID.randomUUID(),identity=UUID.randomUUID();
    final byte[] payload={1,2,3};
    VillagerDatabase open() throws IOException { return VillagerDatabase.open(folder.resolve("villagers.db")); }

    @Test void cleanRestartRetainsExactSourceEventIdentityPayloadAndCursor() throws Exception {
        UUID source,event=UUID.randomUUID();long sequence;
        try(var db=open();var journal=new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.RESIDENT)) {
            final var marker=journal.replay(Optional.empty(),0,256);assertTrue(marker.gap());assertTrue(marker.entries().getFirst().isGap());source=marker.source();
            final var written=journal.append(event,world,identity.toString(),payload);sequence=written.sequence();
            payload[0]=9;assertArrayEquals(new byte[]{1,2,3},written.payload());
            assertEquals(sequence,journal.append(event,world,identity.toString(),new byte[]{1,2,3}).sequence());
        }
        try(var db=open();var journal=new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.RESIDENT)) {
            final var page=journal.replay(Optional.of(source),sequence-1,256);
            assertFalse(page.gap());assertEquals(source,page.source());assertEquals(sequence,page.next());
            assertEquals(event,page.entries().getFirst().event());assertEquals(identity.toString(),page.entries().getFirst().subject());
            assertArrayEquals(new byte[]{1,2,3},page.entries().getFirst().payload());
            assertTrue(journal.replay(Optional.of(source),sequence,256).entries().isEmpty());
        }
    }
    @Test void unclosedWriterAddsAnExplicitGapInsteadOfInventingAnEventOrResettingSequence() throws Exception {
        UUID source;long last;
        try(var db=open()) {
            final var interrupted=new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.RESIDENT);
            source=interrupted.replay(Optional.empty(),0,256).source();last=interrupted.append(UUID.randomUUID(),world,identity.toString(),payload).sequence();
        }
        try(var db=open();var restarted=new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.RESIDENT)) {
            final var page=restarted.replay(Optional.of(source),last,256);
            assertTrue(page.gap());assertEquals(last+1,page.next());assertTrue(page.entries().getFirst().isGap());
            assertEquals("previous_writer_session_unconfirmed",page.entries().getFirst().gap());
            assertEquals(last+2,restarted.append(UUID.randomUUID(),world,identity.toString(),payload).sequence());
        }
    }
    @Test void failedAppendRollsBackWithoutAdvancingThenRecoveryOnlyWritesAGap() throws Exception {
        try(var db=open();var journal=new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.RESIDENT)) {
            final var before=journal.replay(Optional.empty(),0,256);final UUID failed=UUID.randomUUID();
            db.write(c->{try(var sql=c.createStatement()){sql.execute("CREATE TRIGGER refuse_event BEFORE INSERT ON resident_event_journal BEGIN SELECT RAISE(FAIL,'injected'); END");}});
            assertThrows(IOException.class,()->journal.append(failed,world,identity.toString(),payload));
            assertThrows(IOException.class,()->journal.replay(Optional.of(before.source()),before.head(),256));
            db.write(c->{try(var sql=c.createStatement()){sql.execute("DROP TRIGGER refuse_event");}});
            journal.recoverGap();
            final var recovered=journal.replay(Optional.of(before.source()),before.head(),256);
            assertTrue(recovered.gap());assertEquals(before.head()+1,recovered.next());assertTrue(recovered.entries().getFirst().isGap());
            assertTrue(recovered.entries().stream().noneMatch(entry->failed.equals(entry.event())));
            assertEquals(before.head()+2,journal.append(UUID.randomUUID(),world,identity.toString(),payload).sequence());
        }
    }
    @Test void pageBoundAndRetentionExposeLossWithoutDuplicatingConfirmedIds() throws Exception {
        try(var db=open();var journal=new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.RESIDENT)) {
            for(int i=0;i<270;i++) { journal.append(UUID.randomUUID(),world,identity.toString(),payload); }
            var page=journal.replay(Optional.empty(),0,10);assertTrue(page.gap());assertEquals(10,page.entries().size());assertTrue(page.oldest()>1);
            final Set<UUID> seen=new HashSet<>();page.entries().forEach(entry->assertTrue(seen.add(entry.event())));
            long cursor=page.next();
            while(cursor<page.head()) {
                page=journal.replay(Optional.of(page.source()),cursor,10);assertFalse(page.gap());
                page.entries().forEach(entry->assertTrue(seen.add(entry.event())));cursor=page.next();
            }
            assertEquals(256,seen.size());
        }
    }
    @Test void worldResetDeletionExposesAHoleAndCannotReuseTheOldCursor() throws Exception {
        try(var db=open();var journal=new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.RESIDENT)) {
            final var first=journal.append(UUID.randomUUID(),world,identity.toString(),payload);
            final var kept=journal.append(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID().toString(),payload);
            db.write(c->{try(var delete=c.prepareStatement("DELETE FROM resident_event_journal WHERE world_id=?")){delete.setString(1,world.toString());delete.executeUpdate();}});
            final var page=journal.replay(Optional.empty(),first.sequence()-1,256);
            assertTrue(page.gap());assertEquals(kept.sequence(),page.next());assertEquals(kept.event(),page.entries().getFirst().event());
            assertEquals(kept.sequence()+1,journal.append(UUID.randomUUID(),world,identity.toString(),payload).sequence());
        }
    }
    @Test void corruptHeaderIsUnavailableAndDoesNotMintANewSource() throws Exception {
        try(var db=open()) {
            final var writer=new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.RESIDENT);final var source=writer.replay(Optional.empty(),0,256).source();writer.close();
            db.write(c->{try(var sql=c.createStatement()){sql.execute("UPDATE resident_event_journal_state SET source_id='invalid' WHERE id=1");}});
            assertThrows(IOException.class,()->new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.RESIDENT));
            final var held=db.read(c->{try(var query=c.prepareStatement("SELECT source_id FROM resident_event_journal_state WHERE id=1");var row=query.executeQuery()){return row.next()?row.getString(1):null;}});
            assertEquals("invalid",held);assertNotEquals(source.toString(),held);
        }
    }
    @Test void foreignSourceIsAnExplicitGapAndBadCursorDoesNotPoisonHealthyEvidence() throws Exception {
        try(var db=open();var journal=new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.RESIDENT)) {
            final var page=journal.replay(Optional.empty(),0,256);
            assertThrows(IllegalArgumentException.class,()->journal.replay(Optional.of(page.source()),page.head()+1,256));
            assertFalse(journal.replay(Optional.of(page.source()),page.head(),256).gap());
            final var replaced=journal.replay(Optional.of(UUID.randomUUID()),999,256);
            assertTrue(replaced.sourceChanged());assertTrue(replaced.gap());assertEquals(page.source(),replaced.source());
        }
    }
    @Test void existingNormalTransactionCannotPretendToPersistAConfirmedEvent() throws Exception {
        try(var db=open();var journal=new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.RESIDENT)) {
            final var source=journal.replay(Optional.empty(),0,256);final UUID event=UUID.randomUUID();
            assertThrows(IOException.class,()->db.write(c->journal.append(event,world,identity.toString(),payload)));
            journal.recoverGap();
            assertTrue(journal.replay(Optional.of(source.source()),0,256).entries().stream().noneMatch(entry->event.equals(entry.event())));
        }
    }
    @Test void actualWorldResetNotifiesAConsumerAlreadyAtTheOldHighWater() throws Exception {
        UUID source;long high;
        try(var db=open()) {
            final var journal=new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.RESIDENT);source=journal.replay(Optional.empty(),0,256).source();
            high=journal.append(UUID.randomUUID(),world,identity.toString(),payload).sequence();journal.close();
            ai.epic.villagers.storage.VillagerWorldReset.run(db,folder,held->Set.of(world),java.util.logging.Logger.getLogger("test"));
        }
        try(var db=open();var restarted=new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.RESIDENT)) {
            final var page=restarted.replay(Optional.of(source),high,256);
            assertTrue(page.gap());assertEquals(high+1,page.next());assertEquals("world_history_replaced",page.entries().getFirst().gap());
            assertEquals(source,page.source());
        }
    }
    @Test void missingHeaderBesideRetainedHistoryCannotSilentlyCreateAnotherJournal() throws Exception {
        try(var db=open()) {
            final var journal=new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.RESIDENT);journal.close();
            db.write(c->{try(var sql=c.createStatement()){sql.execute("DELETE FROM resident_event_journal_state");}});
            assertThrows(IOException.class,()->new VillagerPublicationJournal(db,VillagerPublicationJournal.Stream.RESIDENT));
            final var count=db.read(c->{try(var sql=c.createStatement();var row=sql.executeQuery("SELECT COUNT(*) FROM resident_event_journal_state")){return row.next()?row.getInt(1):-1;}});
            assertEquals(0,count);
        }
    }
}
