package ai.epic.villagers.runtime;

import ai.epic.core.api.world.*;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.*;
import ai.epic.villagers.storage.*;
import ai.epic.villagers.subject.VillagerOwnership;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises durable felling obligations, exact owner identity, immutable polling snapshots, and the
 * durable mark that closes a record's collection without touching its row, state or evidence. */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerTreeFellingTasksTest {
    final VillagerWorldFixture world=new VillagerWorldFixture();
    final VillagerResidentView view=VillagerResidentViews.view(world,10,"forester",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
    final Instant now=Instant.ofEpochSecond(1000);
    VillagerTreeFellingIntent intent(int offset){
        var cells=Set.of(new BlockCoordinate(offset,64,0),new BlockCoordinate(offset+1,64,0),new BlockCoordinate(offset,64,1),new BlockCoordinate(offset+1,64,1));
        var root=new VillagerTreeBaseSurvey.Root("minecraft:dark_oak_log",cells,VillagerTreeBaseSurvey.Shape.TWO_BY_TWO);
        var other=new VillagerTreeBaseSurvey.Root("minecraft:oak_log",Set.of(new BlockCoordinate(offset+4,64,0)),VillagerTreeBaseSurvey.Shape.SINGLE);
        var topology=new VillagerTreeBaseSurvey.Topology(world.worldId(),view.snapshot().position().orElseThrow().worldKey(),cells,List.of(root,other),Set.of(),Set.of(new BlockCoordinate(offset+5,70,0)),Set.of(),true);
        var candidate=new VillagerTreeBasePolicy.Candidate(topology,root);
        var key=new VillagerTreeBasePolicy.Key(topology.world(),topology.worldKey(),root);
        var choice=new VillagerTreeBasePolicy.Choice(Optional.of(candidate),Set.of(new VillagerTreeBasePolicy.Key(topology.world(),topology.worldKey(),other)),Set.of(),"owner planning",true);
        var auth=new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY,view.snapshot().ownerKey(),Set.of(WorldActionKind.BREAK_BLOCK,WorldActionKind.PLACE_BLOCK),"villagers_tree_felling",now.plusSeconds(60));
        return VillagerTreeFellingIntent.plan(UUID.randomUUID(),view,choice,root.first(),VillagerTreeBasePolicy.replant(key,c->true),auth);
    }
    @Test void admissionUsesCurrentCommittedOwnerWhileAnEarlierPollKeepsItsSnapshot(VillagerDatabase db) {
        var journal = new VillagerTreeFellingTasks(db);
        var original = intent(0);
        var entry = journal.prepare(original, now).orElseThrow().entry();
        var before = journal.all();
        assertTrue(journal.hasUnsettledRoot(view, Set.of()));
        assertFalse(journal.hasUnsettledRoot(view, Set.of(original.task())));

        var replacement = VillagerResidentViews.view(world, 10, "forester", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        assertEquals(view.actorId(), replacement.actorId());
        assertFalse(journal.hasUnsettledRoot(replacement, Set.of()));

        assertTrue(journal.abortBeforeDispatch(original.task()));
        assertFalse(journal.hasUnsettledRoot(view, Set.of()));
        assertEquals(List.of(entry), before);
        assertEquals(VillagerTreeFellingTasks.State.CLOSED_UNSUBMITTED, journal.all().getFirst().state());

        var second = intent(20);
        journal.prepare(second, now).orElseThrow();
        assertTrue(journal.hasUnsettledRoot(view, Set.of(original.task())));
        var reopened = new VillagerTreeFellingTasks(db);
        assertTrue(reopened.hasUnsettledRoot(view, Set.of()));
        assertFalse(reopened.hasUnsettledRoot(replacement, Set.of()));
        assertEquals(VillagerTreeFellingTasks.State.REVIEW_REQUIRED, reopened.get(second.task()).orElseThrow().state());
    }

    void sql(VillagerDatabase db,String statement)throws Exception {db.write(c->{try(var s=c.createStatement()){s.execute(statement);}});}
    String state(VillagerDatabase db,UUID id)throws Exception{return db.read(c->{try(var s=c.prepareStatement("SELECT state FROM tree_felling_tasks WHERE task_id=?")){s.setString(1,id.toString());try(var r=s.executeQuery()){return r.next()?r.getString(1):"absent";}}});}
    @Test void fullLogicalContextRoundTripsAndFirstCallClaimCommitsBeforeAnyExternalWork(VillagerDatabase db)throws Exception {
        var journal=new VillagerTreeFellingTasks(db);var original=intent(0);var prepared=journal.prepare(original,now).orElseThrow();assertTrue(prepared.newlyPersisted());
        assertEquals(original,VillagerTreeFellingCodec.decode(VillagerTreeFellingCodec.encode(original)));
        byte[] encoded=VillagerTreeFellingCodec.encode(original);
        assertThrows(java.io.IOException.class,()->VillagerTreeFellingCodec.decode(Arrays.copyOf(encoded,encoded.length-1)));
        assertEquals(4,prepared.entry().intent().replant().positions().size());assertEquals(1,prepared.entry().intent().retained().size());
        assertEquals("PREPARED",state(db,original.task()));assertEquals(original,journal.claim(original.task(),view,now).orElseThrow());
        assertEquals("DISPATCHING",state(db,original.task()));assertTrue(journal.claim(original.task(),view,now).isEmpty());
        assertEquals(original.key(),journal.get(original.task()).orElseThrow().intent().key());
    }
    @Test void failedIntentOrClaimWriteAllowsZeroFirstCallsUntilDurable(VillagerDatabase db)throws Exception {
        var journal=new VillagerTreeFellingTasks(db);var original=intent(0);
        sql(db,"CREATE TRIGGER no_tree BEFORE INSERT ON tree_felling_tasks BEGIN SELECT RAISE(FAIL,'injected intent failure'); END");
        assertTrue(journal.prepare(original,now).isEmpty());assertTrue(journal.all().isEmpty());assertTrue(journal.claim(original.task(),view,now).isEmpty());
        sql(db,"DROP TRIGGER no_tree");journal.prepare(original,now).orElseThrow();
        sql(db,"CREATE TRIGGER no_dispatch BEFORE UPDATE ON tree_felling_tasks WHEN NEW.state='DISPATCHING' BEGIN SELECT RAISE(FAIL,'injected claim failure'); END");
        assertTrue(journal.claim(original.task(),view,now).isEmpty());assertEquals("PREPARED",state(db,original.task()));
        sql(db,"DROP TRIGGER no_dispatch");assertTrue(journal.claim(original.task(),view,now).isPresent());assertTrue(journal.claim(original.task(),view,now).isEmpty());
    }
    @Test void actualReopenMakesEvenPreparedOriginalIntentReviewNotARecoveredFirstCall(@TempDir Path folder)throws Exception {
        var original=intent(0);var file=folder.resolve(VillagerDatabase.FILE_NAME);
        try(var db=VillagerDatabase.open(file)){var journal=new VillagerTreeFellingTasks(db);journal.prepare(original,now).orElseThrow();}
        try(var db=VillagerDatabase.open(file)){
            var recovered=new VillagerTreeFellingTasks(db);assertTrue(recovered.readable());assertEquals(VillagerTreeFellingTasks.State.REVIEW_REQUIRED,recovered.get(original.task()).orElseThrow().state());
            assertEquals(original,recovered.get(original.task()).orElseThrow().intent());assertFalse(recovered.prepare(original,now).orElseThrow().newlyPersisted());
            assertTrue(recovered.claim(original.task(),view,now).isEmpty());assertTrue(recovered.knownCoreId(original.task()).isEmpty());assertFalse(recovered.abortBeforeDispatch(original.task()));
            assertTrue(recovered.prepare(intent(0),now).isEmpty(),"a fresh UUID cannot escape the original uncertain root graph");
            assertTrue(recovered.prepare(intent(40),now).isPresent(),"nonconflicting work remains possible without holding the actor");
        }
    }
    @Test void knownCoreIdSurvivesFailedMetadataInRamAndRetriesOnlyMetadata(VillagerDatabase db)throws Exception {
        var journal=new VillagerTreeFellingTasks(db);var original=intent(0);journal.prepare(original,now);assertTrue(journal.claim(original.task(),view,now).isPresent());
        var core=UUID.randomUUID();sql(db,"CREATE TRIGGER no_id BEFORE UPDATE ON tree_felling_tasks WHEN NEW.core_id<>'' BEGIN SELECT RAISE(FAIL,'injected id failure'); END");
        assertFalse(journal.accepted(original.task(),core));assertEquals(Optional.of(core),journal.knownCoreId(original.task()));assertEquals("DISPATCHING",state(db,original.task()));
        assertFalse(journal.accepted(original.task(),UUID.randomUUID()));assertTrue(journal.claim(original.task(),view,now).isEmpty());
        sql(db,"DROP TRIGGER no_id");journal.retryMetadataOnly();assertEquals("SUBMITTED",state(db,original.task()));assertEquals(0,journal.unsavedEvidence());
        assertEquals(Optional.of(core),journal.get(original.task()).orElseThrow().coreId());assertTrue(journal.claim(original.task(),view,now).isEmpty());
    }
    @Test void partialBytesRollbackWithStateThenRetryDedupAndReloadExactly(VillagerDatabase db)throws Exception {
        var journal=new VillagerTreeFellingTasks(db);var original=intent(0);journal.prepare(original,now);journal.claim(original.task(),view,now);var core=UUID.randomUUID();assertTrue(journal.accepted(original.task(),core));
        byte[] bytes={1,2,3,4};sql(db,"CREATE TRIGGER no_observed BEFORE UPDATE ON tree_felling_tasks WHEN NEW.state='REVIEW_REQUIRED' BEGIN SELECT RAISE(FAIL,'injected post-evidence failure'); END");
        assertFalse(journal.observe(original.task(),core,"synthetic-test-payload",bytes));bytes[0]=99;
        assertEquals("SUBMITTED",state(db,original.task()));assertTrue(journal.observations(original.task()).orElseThrow().isEmpty());assertEquals(1,journal.unsavedEvidence());
        sql(db,"DROP TRIGGER no_observed");journal.retryMetadataOnly();assertEquals(0,journal.unsavedEvidence());assertEquals("REVIEW_REQUIRED",state(db,original.task()));
        assertTrue(journal.observe(original.task(),core,"synthetic-test-payload",new byte[]{1,2,3,4}));assertEquals(1,journal.observations(original.task()).orElseThrow().size());
        var reloaded=new VillagerTreeFellingTasks(db);var kept=reloaded.observations(original.task()).orElseThrow().getFirst();assertArrayEquals(new byte[]{1,2,3,4},kept.payload());
        kept.payload()[0]=77;assertArrayEquals(new byte[]{1,2,3,4},reloaded.observations(original.task()).orElseThrow().getFirst().payload());
        assertEquals(original,reloaded.get(original.task()).orElseThrow().intent());assertFalse(reloaded.abortBeforeDispatch(original.task()));assertTrue(reloaded.claim(original.task(),view,now).isEmpty());
    }
    @Test void wrongNativeIdAndChangedOriginalPayloadCannotBeAdopted(VillagerDatabase db)throws Exception {
        var journal=new VillagerTreeFellingTasks(db);var original=intent(0);journal.prepare(original,now);journal.claim(original.task(),view,now);var core=UUID.randomUUID();journal.accepted(original.task(),core);
        assertFalse(journal.observe(original.task(),UUID.randomUUID(),"synthetic-test",new byte[]{1}));assertTrue(journal.observations(original.task()).orElseThrow().isEmpty());
        var changed=new VillagerTreeFellingIntent(original.task(),original.key(),original.identity(),original.actor(),original.body(),original.village(),original.topology(),original.selected(),original.base(),
            original.retained(),original.replant(),new WorldActionAuthorization(original.authorization().submitter(),original.authorization().ownerKey(),original.authorization().allowedKinds(),original.authorization().purposeCode(),now.plusSeconds(120)));
        assertTrue(journal.prepare(changed,now).isEmpty());assertEquals(original,journal.get(original.task()).orElseThrow().intent());
    }
    @Test void changedIncarnationOrExpiredPurposeCannotClaimPreparedIntent(VillagerDatabase db)throws Exception {
        var journal=new VillagerTreeFellingTasks(db);var original=intent(0);journal.prepare(original,now);
        var replacement=new ai.epic.villagers.population.VillagerResident(view.resident().owner(),UUID.randomUUID(),"Replacement",view.resident().scheduleKind(),2);
        var next=new VillagerResidentView(replacement,view.snapshot(),view.world(),view.position(),view.phase(),false,view.villageKey(),view.villageCenter());
        assertTrue(journal.claim(original.task(),next,now).isEmpty());assertTrue(journal.claim(original.task(),view,now.plusSeconds(60)).isEmpty());
        assertTrue(journal.abortBeforeDispatch(original.task()));assertFalse(journal.conflicts(intent(0)));assertTrue(journal.claim(original.task(),view,now).isEmpty());
    }
    @Test void omittingOtherRootsOrMovingTheReplantBillCannotBecomeAStoredLogicalTask(){
        var original=intent(0);
        assertThrows(IllegalArgumentException.class,()->new VillagerTreeFellingIntent(original.task(),original.key(),original.identity(),original.actor(),original.body(),original.village(),
            original.topology(),original.selected(),original.base(),Set.of(),original.replant(),original.authorization()));
        var moved=new VillagerTreeBasePolicy.Replant(original.replant().reason(),original.replant().item(),Set.of(new BlockCoordinate(99,64,99)));
        assertThrows(IllegalArgumentException.class,()->new VillagerTreeFellingIntent(original.task(),original.key(),original.identity(),original.actor(),original.body(),original.village(),
            original.topology(),original.selected(),original.base(),original.retained(),moved,original.authorization()));
        var shortBill=new VillagerTreeBasePolicy.Replant(original.replant().reason(),original.replant().item(),Set.of(original.base()));
        assertThrows(IllegalArgumentException.class,()->new VillagerTreeFellingIntent(original.task(),original.key(),original.identity(),original.actor(),original.body(),original.village(),
            original.topology(),original.selected(),original.base(),original.retained(),shortBill,original.authorization()));
    }
    @Test void corruptedPayloadMetadataOrProviderBytesFailClosed(VillagerDatabase db)throws Exception {
        var journal=new VillagerTreeFellingTasks(db);var original=intent(0);journal.prepare(original,now);journal.claim(original.task(),view,now);var core=UUID.randomUUID();journal.accepted(original.task(),core);journal.observe(original.task(),core,"synthetic-test",new byte[]{1,2});
        sql(db,"UPDATE tree_felling_evidence SET payload=X'00'");assertTrue(journal.observations(original.task()).isEmpty());assertFalse(journal.readable());assertTrue(journal.prepare(intent(40),now).isEmpty());
        sql(db,"UPDATE tree_felling_tasks SET body_id='00000000-0000-0000-0000-000000000000'");assertFalse(new VillagerTreeFellingTasks(db).readable());
    }
    @Test void closedCollectionIsDurableAndLeavesTheRowItsStateAndEvidenceAlone(VillagerDatabase db)throws Exception {
        var journal=new VillagerTreeFellingTasks(db);var original=intent(0);journal.prepare(original,now);journal.claim(original.task(),view,now);
        var core=UUID.randomUUID();assertTrue(journal.accepted(original.task(),core));assertTrue(journal.observe(original.task(),core,"synthetic-test",new byte[]{1}));
        assertFalse(journal.collectionClosed(original.task()));
        assertFalse(journal.closeCollection(UUID.randomUUID()),"an unknown felling has nothing to close");
        assertTrue(journal.closeCollection(original.task()));assertTrue(journal.collectionClosed(original.task()));
        assertTrue(journal.closeCollection(original.task()),"closing again is the same state");
        assertEquals("REVIEW_REQUIRED",state(db,original.task()));

        var reopened=new VillagerTreeFellingTasks(db);
        assertTrue(reopened.collectionClosed(original.task()),"a later start reads the mark back");
        assertEquals(original,reopened.get(original.task()).orElseThrow().intent());
        assertEquals(Optional.of(core),reopened.get(original.task()).orElseThrow().coreId());
        assertEquals(1,reopened.observations(original.task()).orElseThrow().size());
        var other=intent(40);reopened.prepare(other,now).orElseThrow();
        assertFalse(reopened.collectionClosed(other.task()),"a new record starts open");
    }
    @Test void aFailedCloseWriteInstallsNoMark(VillagerDatabase db)throws Exception {
        var journal=new VillagerTreeFellingTasks(db);var original=intent(0);journal.prepare(original,now).orElseThrow();
        sql(db,"CREATE TRIGGER no_close_mark BEFORE UPDATE OF collection_closed ON tree_felling_tasks BEGIN SELECT RAISE(FAIL,'injected mark failure'); END");
        assertFalse(journal.closeCollection(original.task()));assertFalse(journal.collectionClosed(original.task()));
        assertFalse(new VillagerTreeFellingTasks(db).collectionClosed(original.task()));
        sql(db,"DROP TRIGGER no_close_mark");
        assertTrue(journal.closeCollection(original.task()));assertTrue(new VillagerTreeFellingTasks(db).collectionClosed(original.task()));
    }
    @Test void aFileFromBeforeTheCollectionMarkOpensWithEveryRecordStillOpen(@TempDir Path folder)throws Exception {
        var original=intent(0);var file=folder.resolve(VillagerDatabase.FILE_NAME);
        try(var db=VillagerDatabase.open(file)){
            new VillagerTreeFellingTasks(db).prepare(original,now).orElseThrow();
            sql(db,"ALTER TABLE tree_felling_tasks DROP COLUMN collection_closed");
        }
        try(var db=VillagerDatabase.open(file)){
            var recovered=new VillagerTreeFellingTasks(db);assertTrue(recovered.readable());
            assertEquals(original,recovered.get(original.task()).orElseThrow().intent());
            assertFalse(recovered.collectionClosed(original.task()));assertTrue(recovered.closeCollection(original.task()));
        }
        try(var db=VillagerDatabase.open(file)){assertTrue(new VillagerTreeFellingTasks(db).collectionClosed(original.task()));}
    }
    @Test void realWorldResetClearsOriginalIntentAndEvidenceTogether(VillagerDatabase db,@TempDir Path folder)throws Exception {
        var journal=new VillagerTreeFellingTasks(db);var original=intent(0);journal.prepare(original,now);journal.claim(original.task(),view,now);var core=UUID.randomUUID();journal.accepted(original.task(),core);journal.observe(original.task(),core,"synthetic-test",new byte[]{1});
        assertTrue(VillagerWorldReset.run(db,folder,held->Set.of(world.worldId()),java.util.logging.Logger.getLogger("test")).isPresent());
        assertTrue(new VillagerTreeFellingTasks(db).all().isEmpty());
        int remaining=db.read(c->{try(var s=c.createStatement();var r=s.executeQuery("SELECT count(*) FROM tree_felling_evidence")){r.next();return r.getInt(1);}});
        assertEquals(0,remaining);
    }
}
