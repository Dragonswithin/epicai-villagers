package ai.epic.villagers.runtime;
import ai.epic.core.api.*;
import ai.epic.core.api.actor.*;
import ai.epic.core.api.inventory.*;
import ai.epic.core.api.world.*;
import ai.epic.villagers.*;
import ai.epic.villagers.api.*;
import ai.epic.villagers.storage.*;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises actual tree-work intake and cold journal evidence, including fresh validation before replanting, bounded reuse across a village’s original tasks,
 * and completion from the poll’s own verified receipt with an independent reread once its journal entry is replaced.
 * Fresh-refusal cases exercise real SQLite reservation changes and independently controlled native status reads. */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerTreeFellingTest {
    final VillagerCoreApiFixture core=new VillagerCoreApiFixture();final VillagerWorldFixture world=new VillagerWorldFixture();
    final VillagerResidentView view=VillagerResidentViews.view(world,10,"forester",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
    final Instant now=Instant.ofEpochSecond(1000);VillagerTreeFellingIntent intent;VillagerTreeFellingTasks tasks;VillagerTreeFellingEvidence evidence;VillagerTreeFelling work;
    java.util.function.Consumer<ActorId> equipment=id->{ };
    private String cellDetail = "committed";
    void setup(VillagerDatabase db) {
        core.actors.register(view.snapshot());
        intent = intentAt(0);
        wire(db);core.worldActions.trees.admission=r->{status(TreeFellingState.PREPARING);return ApiResult.accepted(r.requestId());};
    }
    private VillagerTreeFellingIntent intentAt(int x) {
        var base=new BlockCoordinate(x,64,0);var root=new VillagerTreeBaseSurvey.Root("minecraft:oak_log",Set.of(base),VillagerTreeBaseSurvey.Shape.SINGLE);
        var topology=new VillagerTreeBaseSurvey.Topology(world.worldId(),view.snapshot().position().orElseThrow().worldKey(),Set.of(base,new BlockCoordinate(x,65,0)),List.of(root),Set.of(),Set.of(),Set.of(),true);
        var choice=new VillagerTreeBasePolicy.Choice(Optional.of(new VillagerTreeBasePolicy.Candidate(topology,root)),Set.of(),Set.of(),"synthetic choice",true);
        return VillagerTreeFellingIntent.plan(UUID.randomUUID(),view,choice,base,VillagerTreeBasePolicy.replant(new VillagerTreeBasePolicy.Key(topology.world(),topology.worldKey(),root),c->true),
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY,view.snapshot().ownerKey(),Set.of(WorldActionKind.BREAK_BLOCK),"tree_felling",now.plusSeconds(60)));
    }
    private final List<String> admissionActivity = new ArrayList<>();
    void wire(VillagerDatabase db){tasks=new VillagerTreeFellingTasks(db);evidence=new VillagerTreeFellingEvidence(tasks);work=new VillagerTreeFelling(tasks,evidence,core.worldActions.trees,core.actors::snapshot,equipment,admissionActivity::add);}
    void status(TreeFellingState state){core.worldActions.trees.statuses.put(intent.request().requestId(),new TreeFellingStatus(intent.request().requestId(),view.actorId(),state,1,OptionalInt.of(2),2,"synthetic_"+state,now));}
    ItemStackSnapshot stack(){return new ItemStackSnapshot(new ItemKey("minecraft:iron_axe"),1,1,OptionalInt.of(3),OptionalInt.of(250),false,Map.of("minecraft:efficiency",2),true,Optional.empty(),Optional.of("Actual axe"),Map.of("test:mark","actual"));}
    TreeFellingReceipt receipt(TreeFellingState state,ActorProviderKey body,boolean complete) {
        var tool=new TreeFellingCellReceipt.Tool("before",1,Optional.of(stack()));var after=new TreeFellingCellReceipt.Tool("after",2,Optional.empty());
        var drops=List.of(new TreeFellingCellReceipt.Drop(UUID.randomUUID(),TreeFellingCellReceipt.Added.ADDED,Optional.of(stack())),new TreeFellingCellReceipt.Drop(UUID.randomUUID(),TreeFellingCellReceipt.Added.REFUSED,Optional.empty()));
        var nativeValue=new TreeFellingCellReceipt.NativeBreak(true,Optional.of(true),drops,true,"native_result");
        var outcome=new TreeFellingCellReceipt.Outcome(TreeFellingCellReceipt.State.COMMITTED,Optional.of("minecraft:air"),tool,Optional.of(after),Optional.of(nativeValue),true,true,cellDetail);
        var cells=List.of(new TreeFellingCellReceipt(0,intent.base(),"minecraft:oak_log[axis=y]",Optional.of(outcome)),
            new TreeFellingCellReceipt(1,new BlockCoordinate(intent.base().x(),65,0),"minecraft:oak_log[axis=y]",state==TreeFellingState.REVIEW_REQUIRED?Optional.empty():Optional.of(outcome)));
        return new TreeFellingReceipt(intent.request(),intent.request().requestId(),body,"a".repeat(64),"b".repeat(64),state,OptionalInt.of(2),cells,complete,now.plusSeconds(1));
    }
    void sql(VillagerDatabase db,String text)throws Exception{db.write(c->{try(var s=c.createStatement()){s.execute(text);}});}
    @Test void freshUnloadedTargetWithConfirmedAbsenceReleasesOnlyItsOriginalReservation(VillagerDatabase db) {
        setup(db);
        var original = intent;
        var request = original.request().requestId();
        core.worldActions.trees.admission = ignored ->
            ApiResult.failure(ApiOutcome.UNAVAILABLE, "target_not_loaded", "base is unloaded");
        core.worldActions.trees.statusRead = ignored ->
            ApiResult.failure(ApiOutcome.NOT_FOUND, "tree_felling_not_found", "exact original absent");
        assertEquals(VillagerTreeFelling.UNLOADED_ROOT_CLOSED, work.start(original, view, now).code());
        assertEquals(1, admissionActivity.size());
        assertTrue(admissionActivity.getFirst().contains("request=" + request.value()));
        assertTrue(admissionActivity.getFirst().contains("actor=" + intent.actor().value()));
        assertTrue(admissionActivity.getFirst().contains("outcome=UNAVAILABLE code=target_not_loaded original=false"));

        wire(db);
        assertEquals(VillagerTreeFellingTasks.State.CLOSED_UNSUBMITTED, tasks.get(original.task()).orElseThrow().state());
        assertTrue(tasks.knownCoreId(original.task()).isEmpty());
        assertTrue(tasks.observations(original.task()).orElseThrow().isEmpty());
        assertEquals("tree_closed_unsubmitted", work.start(original, view, now).code());
        assertEquals(1, core.worldActions.trees.submissions.size());

        core.worldActions.trees.statusRead = null;
        intent = intentAt(0);
        assertTrue(original.conflicts(intent));
        assertFalse(tasks.conflicts(intent));
        assertFalse(tasks.hasUnsettledRoot(view, Set.of()));
        core.worldActions.trees.admission = next -> {
            status(TreeFellingState.PREPARING);
            return ApiResult.accepted(next.requestId());
        };
        assertTrue(work.start(intent, view, now).driving());
        assertEquals(List.of(request, intent.request().requestId()),
            core.worldActions.trees.submissions.stream().map(TreeFellingRequest::requestId).toList());
    }

    @Test void freshBusyActorWaitsForTheOriginalNativeAbsenceBeforeRelease(VillagerDatabase db) {
        setup(db);
        var id = intent.request().requestId();
        core.worldActions.trees.admission = request ->
            ApiResult.failure(ApiOutcome.CONFLICT, "actor_world_action_busy", "ordinary world action is active");
        var reads = new ArrayDeque<>(List.of("tree_evidence_reads_saturated", "tree_evidence_pending"));
        core.worldActions.trees.statusRead = request -> {
            assertEquals(id, request);
            return reads.isEmpty() ? ApiResult.failure(ApiOutcome.NOT_FOUND, "tree_felling_not_found", "absent")
                : ApiResult.failure(ApiOutcome.UNAVAILABLE, reads.removeFirst(), "read pending");
        };
        assertEquals("tree_evidence_reads_saturated", work.start(intent, view, now).code());
        assertTrue(tasks.conflicts(intentAt(0)));
        assertEquals("tree_evidence_pending", work.poll(intent.task(), true).code());
        assertTrue(tasks.conflicts(intentAt(0)));
        assertEquals("tree_closed_unsubmitted", work.poll(intent.task(), true).code());
        assertFalse(tasks.conflicts(intentAt(0)));
        assertTrue(core.worldActions.trees.cancellations.isEmpty());
        assertEquals(1, core.worldActions.trees.submissions.size());
    }

    @Test void presentOrUnreadableNativeEvidenceAfterRefusalKeepsTheOriginalReserved(VillagerDatabase db) {
        setup(db);
        var original = intent;
        core.worldActions.trees.admission = ignored ->
            ApiResult.failure(ApiOutcome.UNAVAILABLE, "actor_unbound", "binding temporarily unavailable");
        status(TreeFellingState.PREPARING);
        assertTrue(work.start(original, view, now).driving());
        core.worldActions.trees.statuses.clear();
        assertTrue(work.poll(original.task(), false).originalAbsent());
        assertTrue(tasks.conflicts(intentAt(0)));

        intent = intentAt(20);
        core.worldActions.trees.statusRead = ignored ->
            ApiResult.failure(ApiOutcome.UNAVAILABLE, "tree_evidence_unavailable", "unreadable original");
        assertEquals("tree_evidence_unavailable", work.start(intent, view, now).code());
        core.worldActions.trees.statusRead = null;
        assertTrue(work.poll(intent.task(), false).originalAbsent());
        assertTrue(tasks.conflicts(intentAt(20)));
        wire(db);
        assertEquals(VillagerTreeFellingTasks.State.REVIEW_REQUIRED, tasks.get(intent.task()).orElseThrow().state());
        assertEquals(VillagerTreeFellingTasks.State.REVIEW_REQUIRED, tasks.get(original.task()).orElseThrow().state());
    }

    @Test void restartDropsUnconfirmedRefusalAndUnrecognizedRepliesNeverRelease(VillagerDatabase db) {
        setup(db);
        var first = intent;
        core.worldActions.trees.admission = request ->
            ApiResult.failure(ApiOutcome.CONFLICT, "actor_tree_busy", "another tree is draining");
        core.worldActions.trees.statusRead = request ->
            ApiResult.failure(ApiOutcome.UNAVAILABLE, "tree_evidence_pending", "still pending");
        assertEquals("tree_evidence_pending", work.start(first, view, now).code());
        wire(db);
        core.worldActions.trees.statusRead = null;
        assertTrue(work.start(first, view, now).originalAbsent());
        assertTrue(tasks.conflicts(intentAt(0)));

        intent = intentAt(20);
        core.worldActions.trees.admission = request ->
            ApiResult.failure(ApiOutcome.UNAVAILABLE, "tree_root_unavailable", "admission uncertainty");
        assertTrue(work.start(intent, view, now).originalAbsent());
        assertTrue(tasks.conflicts(intentAt(20)));
        intent = intentAt(40);
        core.worldActions.trees.admission = request ->
            ApiResult.failure(ApiOutcome.CONFLICT, "tree_submission_conflict", "existing key");
        assertTrue(work.start(intent, view, now).originalAbsent());
        assertTrue(tasks.conflicts(intentAt(40)));
        intent = intentAt(60);
        core.worldActions.trees.admission = request -> ApiResult.accepted(new WorldActionRequestId(UUID.randomUUID()));
        assertTrue(work.start(intent, view, now).originalAbsent());
        assertTrue(tasks.conflicts(intentAt(60)));
        intent = intentAt(80);
        core.worldActions.trees.admission = request ->
            ApiResult.failure(ApiOutcome.UNAVAILABLE, "actor_unbound", "binding is unavailable");
        core.worldActions.trees.statusRead = request ->
            ApiResult.failure(ApiOutcome.NOT_FOUND, "actor_not_found", "different absence");
        assertEquals("actor_not_found", work.start(intent, view, now).code());
        assertTrue(tasks.conflicts(intentAt(80)));
        assertEquals(5, core.worldActions.trees.submissions.size());
    }

    @Test void refusedClosureThatFailsToPersistKeepsTheOriginalReserved(VillagerDatabase db) throws Exception {
        setup(db);
        core.worldActions.trees.admission = ignored ->
            ApiResult.failure(ApiOutcome.UNAVAILABLE, "target_not_loaded", "base is unloaded");
        core.worldActions.trees.statusRead = ignored ->
            ApiResult.failure(ApiOutcome.NOT_FOUND, "tree_felling_not_found", "exact original absent");
        sql(db, "CREATE TRIGGER no_close BEFORE UPDATE ON tree_felling_tasks WHEN NEW.state='CLOSED_UNSUBMITTED' "
            + "BEGIN SELECT RAISE(FAIL,'cannot persist refused disposition'); END");
        assertEquals("tree_refusal_write_unavailable", work.start(intent, view, now).code());
        assertTrue(tasks.conflicts(intentAt(0)));
        wire(db);
        assertEquals(VillagerTreeFellingTasks.State.REVIEW_REQUIRED, tasks.get(intent.task()).orElseThrow().state());
        assertEquals(Optional.of(intent.request().requestId().value()), tasks.knownCoreId(intent.task()));
    }

    @Test void missingOriginalStatusWritesItsReviewOnceAcrossPollsAndReopen(VillagerDatabase db) throws Exception {
        setup(db);
        work.start(intent, view, now);
        final var id = intent.request().requestId();
        core.worldActions.trees.statuses.remove(id);
        sql(db, "CREATE TABLE review_audit(task TEXT, core TEXT)");
        sql(db, "CREATE TRIGGER count_review AFTER UPDATE OF state,core_id ON tree_felling_tasks "
            + "WHEN NEW.state='REVIEW_REQUIRED' BEGIN INSERT INTO review_audit VALUES(NEW.task_id,NEW.core_id); END");
        for (int pass = 0; pass < 4; pass++) {
            assertEquals("tree_not_found", work.poll(intent.task(), false).code());
        }
        wire(db);
        assertEquals("tree_not_found", work.poll(intent.task(), false).code());
        final List<String> updates = db.read(c -> {
            try (var s = c.createStatement(); var r = s.executeQuery("SELECT task,core FROM review_audit")) {
                var rows = new ArrayList<String>();
                while (r.next()) rows.add(r.getString(1) + "/" + r.getString(2));
                return rows;
            }
        });
        assertEquals(List.of(intent.task() + "/" + id.value()), updates, "first real review only");
        status(TreeFellingState.PREPARING);
        assertTrue(work.poll(intent.task(), false).driving(), "a later native status is still read");
        final var terminal = receipt(TreeFellingState.COMPLETED, ActorProviderKey.paperMannequin(intent.body()), true);
        status(TreeFellingState.COMPLETED);
        core.worldActions.trees.receipts.put(id, terminal);
        assertEquals(Optional.of(terminal), work.poll(intent.task(), false).receipt());
        assertEquals(VillagerTreeFellingTasks.State.COMPLETED, tasks.get(intent.task()).orElseThrow().state());
        assertEquals(1, core.worldActions.trees.submissions.size());
    }

    @Test void reviewRetriesMissingIdAndUncertainEvidenceWritesBeforeReusingState(VillagerDatabase db) throws Exception {
        setup(db);
        final var task = intent.task();
        final var coreId = intent.request().requestId().value();
        tasks.prepare(intent, now).orElseThrow();
        assertTrue(tasks.review(task));
        assertTrue(tasks.get(task).orElseThrow().coreId().isEmpty());
        final String refuse = "CREATE TRIGGER fail_review BEFORE UPDATE ON tree_felling_tasks "
            + "WHEN NEW.state='REVIEW_REQUIRED' BEGIN SELECT RAISE(FAIL,'refused review write'); END";
        sql(db, refuse);
        assertFalse(tasks.accepted(task, coreId));
        assertEquals(Optional.of(coreId), tasks.knownCoreId(task), "the first failed binding survives in memory");
        assertTrue(tasks.get(task).orElseThrow().coreId().isEmpty(), "the durable entry still lacks its ID");
        assertFalse(tasks.review(task), "a remembered ID still requires a successful write");
        sql(db, "DROP TRIGGER fail_review");
        assertTrue(tasks.review(task));
        assertEquals(0, tasks.unsavedEvidence());
        assertEquals(Optional.of(coreId), tasks.get(task).orElseThrow().coreId());
        assertFalse(tasks.accepted(task, UUID.randomUUID()), "another original cannot take the binding");

        sql(db, refuse);
        assertFalse(tasks.observe(task, coreId, "opaque-test", new byte[]{3,9}));
        assertEquals(1, tasks.unsavedEvidence());
        assertFalse(tasks.review(task), "an uncertain write cannot certify even equal cached metadata");
        sql(db, "DROP TRIGGER fail_review");
        assertTrue(tasks.review(task));
        assertEquals(1, tasks.unsavedEvidence(), "saving the state never discards outstanding evidence");
        tasks.retryMetadataOnly();
        assertEquals(0, tasks.unsavedEvidence());
        wire(db);
        assertEquals(Optional.of(coreId), tasks.knownCoreId(task));
        assertArrayEquals(new byte[]{3,9}, tasks.observations(task).orElseThrow().getFirst().payload());
        assertTrue(tasks.review(task));
        assertTrue(core.worldActions.trees.submissions.isEmpty());
    }

    @Test void fullIntentAndOfficialIdAreDurableBeforeOneNativeCall(VillagerDatabase db)throws Exception {
        setup(db);core.worldActions.trees.admission=r->{assertEquals(intent.request(),r);assertEquals(VillagerTreeFellingTasks.State.SUBMITTED,tasks.get(intent.task()).orElseThrow().state());
            assertEquals(Optional.of(r.requestId().value()),tasks.knownCoreId(intent.task()));
            assertDoesNotThrow(()->db.read(c->{try(var s=c.createStatement();var rows=s.executeQuery("SELECT core_id FROM tree_felling_tasks")){assertTrue(rows.next());assertEquals(r.requestId().value().toString(),rows.getString(1));}return null;}));status(TreeFellingState.PREPARING);return ApiResult.accepted(r.requestId());};
        assertTrue(work.start(intent,view,now).driving());work.start(intent,view,now);assertEquals(1,core.worldActions.trees.submissions.size());assertTrue(core.worldActions.submissions.isEmpty());
    }
    @Test void typedCompleteRoundTripsEveryEffectButCreditsNoGoods(VillagerDatabase db)throws Exception {
        setup(db);work.start(intent,view,now);var actual=receipt(TreeFellingState.COMPLETED,ActorProviderKey.paperMannequin(intent.body()),true);
        assertEquals(actual,VillagerTreeReceiptCodec.decode(VillagerTreeReceiptCodec.encode(actual)));status(TreeFellingState.COMPLETED);core.worldActions.trees.receipts.put(actual.requestId(),actual);
        var result=work.poll(intent.task(),false);assertEquals(Optional.of(actual),result.receipt());assertFalse(result.driving());assertTrue(evidence.confirmed(intent,actual.requestId().value()));assertEquals(VillagerTreeFellingTasks.State.COMPLETED,tasks.get(intent.task()).orElseThrow().state());
        wire(db);assertTrue(evidence.confirmed(intent,actual.requestId().value()));assertEquals(Optional.of(actual),work.poll(intent.task(),false).receipt());assertEquals(1,core.worldActions.trees.submissions.size());
        assertTrue(core.inventory.pickups.isEmpty());assertTrue(core.inventory.held.isEmpty());assertTrue(core.worldActions.submissions.isEmpty());
    }
    @Test void stateChangesKeepTheOriginalButNewEvidenceReadsStillRejectCorruptBytes(VillagerDatabase db) throws Exception {
        setup(db);
        work.start(intent, view, now);
        var submitted = tasks.get(intent.task()).orElseThrow();
        var receipt = receipt(TreeFellingState.COMPLETED, ActorProviderKey.paperMannequin(intent.body()), true);
        assertEquals(intent.request(), submitted.request());
        assertEquals(receipt.requestId(), submitted.expectedId());
        status(TreeFellingState.COMPLETED);
        core.worldActions.trees.receipts.put(receipt.requestId(), receipt);
        assertEquals(Optional.of(receipt), work.poll(intent.task(), false).receipt());
        var closed = tasks.get(intent.task()).orElseThrow();
        assertSame(submitted.request(), closed.request());
        assertSame(submitted.expectedId(), closed.expectedId());
        assertTrue(evidence.confirmed(intent, closed.expectedId().value()));
        assertEquals(Optional.of(receipt), evidence.receipt(intent.task()));
        sql(db, "UPDATE tree_felling_evidence SET payload=X'00'");
        assertTrue(evidence.receipt(intent.task()).isEmpty());
        assertFalse(evidence.confirmed(intent, closed.expectedId().value()));
        assertFalse(tasks.readable());
        assertEquals(1, core.worldActions.trees.submissions.size());
    }
    @Test void lostReplyAndRestartOnlyReadOriginalDerivedId(VillagerDatabase db) {
        setup(db);core.worldActions.trees.admission=r->{status(TreeFellingState.COMMITTING);throw new IllegalStateException("lost reply after admission");};
        assertEquals("tree_submission_reply_unknown",work.start(intent,view,now).code());wire(db);assertTrue(work.poll(intent.task(),false).driving());assertEquals(1,core.worldActions.trees.submissions.size());
        status(TreeFellingState.REVIEW_REQUIRED);core.worldActions.trees.receipts.put(intent.request().requestId(),receipt(TreeFellingState.REVIEW_REQUIRED,ActorProviderKey.paperMannequin(intent.body()),false));
        assertFalse(work.poll(intent.task(),false).driving());assertFalse(evidence.confirmed(intent,intent.request().requestId().value()));work.start(intent,view,now);assertEquals(1,core.worldActions.trees.submissions.size());
    }
    @Test void recoveredPreparedMissingHistoryNeverCallsFell(VillagerDatabase db) {
        setup(db);assertTrue(tasks.prepare(intent,now).isPresent());wire(db);assertEquals("tree_not_found",work.poll(intent.task(),false).code());work.start(intent,view,now);
        assertTrue(core.worldActions.trees.submissions.isEmpty());assertFalse(evidence.confirmed(intent,intent.request().requestId().value()));
    }
    @Test void completeZeroCellCancellationReleasesOnlyAfterVerifiedEvidenceAndSurvivesRestart(VillagerDatabase db)
        throws Exception {
        setup(db);
        work.start(intent, view, now);
        status(TreeFellingState.CANCELLED);
        var original = intent.request();
        var cancelled = new TreeFellingReceipt(original, original.requestId(),
            ActorProviderKey.paperMannequin(intent.body()), "a".repeat(64), "",
            TreeFellingState.CANCELLED, OptionalInt.empty(), List.of(), true, now);
        core.worldActions.trees.receipts.put(original.requestId(), cancelled);
        var sameGraph = intentAt(0);
        assertTrue(tasks.conflicts(sameGraph));

        assertEquals(Optional.of(cancelled), work.poll(intent.task(), false).receipt());
        assertEquals(VillagerTreeFellingTasks.State.NO_MUTATION, tasks.get(intent.task()).orElseThrow().state());
        assertFalse(tasks.conflicts(sameGraph));
        assertFalse(evidence.confirmed(intent, original.requestId().value()));

        wire(db);
        assertFalse(tasks.conflicts(sameGraph));
        assertEquals(Optional.of(cancelled), evidence.receipt(intent.task()));
        sql(db, "DELETE FROM tree_felling_evidence");
        wire(db);
        assertTrue(tasks.conflicts(sameGraph), "a terminal label alone cannot release the graph");
        assertEquals(1, core.worldActions.trees.submissions.size());
    }

    @Test void partialFailedAndReviewRetainActualDropsWithoutPlantOrRefund(VillagerDatabase db) {
        setup(db);work.start(intent,view,now);status(TreeFellingState.FAILED);var actual=receipt(TreeFellingState.FAILED,ActorProviderKey.paperMannequin(intent.body()),true);core.worldActions.trees.receipts.put(actual.requestId(),actual);
        assertEquals(Optional.of(actual),work.poll(intent.task(),false).receipt());assertFalse(evidence.confirmed(intent,actual.requestId().value()));assertTrue(tasks.get(intent.task()).orElseThrow().state().reservesRoot());
        wire(db);assertEquals(actual,evidence.receipt(intent.task()).orElseThrow());assertEquals(TreeFellingCellReceipt.Added.REFUSED,actual.cells().getFirst().outcome().orElseThrow().nativeBreak().orElseThrow().drops().get(1).added());
    }
    @Test void wrongBodyOrForeignFullPayloadCannotConfirm(VillagerDatabase db) {
        setup(db);work.start(intent,view,now);status(TreeFellingState.COMPLETED);var actual=receipt(TreeFellingState.COMPLETED,ActorProviderKey.paperMannequin(UUID.randomUUID()),true);core.worldActions.trees.receipts.put(actual.requestId(),actual);
        assertEquals("tree_receipt_scope_mismatch",work.poll(intent.task(),false).code());assertFalse(evidence.confirmed(intent,actual.requestId().value()));assertFalse(tasks.observations(intent.task()).orElseThrow().isEmpty());
    }
    @Test void currentBodyReplacementBeforeDispatchMakesNoNativeCall(VillagerDatabase db) {
        setup(db);core.actors.register(VillagerCoreApiFixture.snapshot(view.actorId(),view.snapshot().ownerKey(),view.snapshot().position().orElseThrow(),true,UUID.randomUUID()));
        work.start(intent,view,now);assertTrue(core.worldActions.trees.submissions.isEmpty());
    }
    @Test void sqlIntentClaimAndIdentityFailuresAllPrecedeNativeCall(VillagerDatabase db)throws Exception {
        setup(db);sql(db,"CREATE TRIGGER no_intent BEFORE INSERT ON tree_felling_tasks BEGIN SELECT RAISE(FAIL,'intent'); END");work.start(intent,view,now);assertTrue(core.worldActions.trees.submissions.isEmpty());
        sql(db,"DROP TRIGGER no_intent");sql(db,"CREATE TRIGGER no_claim BEFORE UPDATE ON tree_felling_tasks WHEN NEW.state='DISPATCHING' BEGIN SELECT RAISE(FAIL,'claim'); END");work.start(intent,view,now);assertTrue(core.worldActions.trees.submissions.isEmpty());
        sql(db,"DROP TRIGGER no_claim");assertTrue(tasks.abortBeforeDispatch(intent.task()));
    }
    @Test void idWriteFailureNeverAdmitsThenRetriesOnlyMetadata(VillagerDatabase db)throws Exception {
        setup(db);sql(db,"CREATE TRIGGER no_id BEFORE UPDATE ON tree_felling_tasks WHEN NEW.core_id<>'' BEGIN SELECT RAISE(FAIL,'id'); END");
        assertEquals("tree_read_identity_write_unavailable",work.start(intent,view,now).code());assertTrue(core.worldActions.trees.submissions.isEmpty());
        sql(db,"DROP TRIGGER no_id");tasks.retryMetadataOnly();work.start(intent,view,now);assertTrue(core.worldActions.trees.submissions.isEmpty());
    }
    @Test void receiptSqlFailureKeepsExactPendingBytesAndRetryDoesNotCut(VillagerDatabase db)throws Exception {
        setup(db);work.start(intent,view,now);status(TreeFellingState.COMPLETED);var actual=receipt(TreeFellingState.COMPLETED,ActorProviderKey.paperMannequin(intent.body()),true);core.worldActions.trees.receipts.put(actual.requestId(),actual);
        sql(db,"CREATE TRIGGER no_receipt BEFORE INSERT ON tree_felling_evidence BEGIN SELECT RAISE(FAIL,'receipt'); END");assertEquals("tree_receipt_write_unavailable",work.poll(intent.task(),false).code());assertFalse(evidence.confirmed(intent,actual.requestId().value()));
        sql(db,"DROP TRIGGER no_receipt");assertEquals(Optional.of(actual),work.poll(intent.task(),false).receipt());assertTrue(evidence.confirmed(intent,actual.requestId().value()));assertEquals(1,core.worldActions.trees.submissions.size());
    }
    @Test void cancelDrainsExactRootUntilTypedTerminal(VillagerDatabase db) {
        setup(db);work.start(intent,view,now);status(TreeFellingState.STOPPING);assertTrue(work.poll(intent.task(),true).driving());assertEquals(List.of(intent.request().requestId()),core.worldActions.trees.cancellations);
        status(TreeFellingState.CANCELLED);var actual=receipt(TreeFellingState.CANCELLED,ActorProviderKey.paperMannequin(intent.body()),true);core.worldActions.trees.receipts.put(actual.requestId(),actual);
        assertFalse(work.poll(intent.task(),true).driving());assertFalse(evidence.confirmed(intent,actual.requestId().value()));
    }
    @Test void persistedCompletionLabelWithoutExactReceiptCannotReleaseReservation(VillagerDatabase db)throws Exception {
        setup(db);work.start(intent,view,now);sql(db,"UPDATE tree_felling_tasks SET state='COMPLETED'");wire(db);
        assertFalse(evidence.confirmed(intent,intent.request().requestId().value()));assertEquals(VillagerTreeFellingTasks.State.REVIEW_REQUIRED,tasks.get(intent.task()).orElseThrow().state());
    }
    @Test void repeatedReadsDecodeOneOriginalButMissingAndChangedNativeEffectsAreReadFresh(VillagerDatabase db) throws Exception {
        setup(db);
        work.start(intent, view, now);
        var first = receipt(TreeFellingState.COMPLETED, ActorProviderKey.paperMannequin(intent.body()), true);
        assertTrue(evidence.retain(intent.task(), first));
        int[] decodes = {0};
        var reader = new VillagerTreeFellingEvidence(tasks, bytes -> {
            decodes[0]++;
            return VillagerTreeReceiptCodec.decode(bytes);
        });
        for (int pass = 0; pass < 4; pass++) {
            assertEquals(Optional.of(first), reader.receipt(intent.task()));
            assertTrue(reader.confirmed(intent, first.requestId().value()));
        }
        assertEquals(1, decodes[0], "eight fresh reads of an unchanged original need one decode");
        sql(db, "DELETE FROM tree_felling_evidence");
        assertTrue(reader.receipt(intent.task()).isEmpty(), "a missing row authorizes nothing");
        var changed = receipt(TreeFellingState.COMPLETED, first.originalBody(), true);
        assertTrue(evidence.retain(intent.task(), changed));
        assertEquals(Optional.of(changed), reader.receipt(intent.task()));
        assertEquals(2, decodes[0]);
        assertTrue(evidence.retain(intent.task(), first));
        assertFalse(reader.confirmed(intent, first.requestId().value()), "the differently recorded native drops conflict");
        sql(db, "UPDATE tree_felling_evidence SET payload=X'00'");
        assertTrue(reader.receipt(intent.task()).isEmpty());
        assertFalse(tasks.readable(), "a previous decoded receipt cannot hide a bad on-disk hash");
    }

    @Test void identicalJournalBytesAndTheOriginalRequestShareOnlyTheirSuccessfulComparison(VillagerDatabase db) throws Exception {
        setup(db);
        work.start(intent, view, now);
        var original = receipt(TreeFellingState.COMPLETED, ActorProviderKey.paperMannequin(intent.body()), true);
        assertTrue(evidence.retain(intent.task(), original));
        int[] comparisons = {0};
        var reader = new VillagerTreeFellingEvidence(tasks, VillagerTreeReceiptCodec::decode, (actual, expected) -> {
            comparisons[0]++;
            return actual.equals(expected);
        });
        for (int pass = 0; pass < 4; pass++) {
            assertEquals(Optional.of(original), reader.receipt(intent.task()));
            assertTrue(reader.confirmed(intent, original.requestId().value()));
        }
        assertEquals(1, comparisons[0], "identical journal bytes and original require one structural comparison");
        reader.clear();
        assertTrue(reader.confirmed(intent, original.requestId().value()));
        assertEquals(2, comparisons[0], "disabling the coordinator discards its proof");
        var changed = receipt(TreeFellingState.COMPLETED, original.originalBody(), true);
        assertTrue(evidence.retain(intent.task(), changed));
        assertTrue(reader.receipt(intent.task()).isEmpty(), "fresh contradictory native drops must be detected");
        assertEquals(3, comparisons[0], "changed bytes require their own comparison");
    }

    private UUID recordTree(int x, boolean complete) {
        intent = intentAt(x);
        assertTrue(work.start(intent, view, now).driving());
        var state = complete ? TreeFellingState.COMPLETED : TreeFellingState.REVIEW_REQUIRED;
        var actual = receipt(state, ActorProviderKey.paperMannequin(intent.body()), complete);
        status(state);
        core.worldActions.trees.receipts.put(actual.requestId(), actual);
        assertEquals(Optional.of(actual), work.poll(intent.task(), false).receipt());
        return intent.task();
    }

    @Test void freshJournalBytesReuseOnlyAnExactlyVerifiedOriginalEvenUnderTheSameHash(
            VillagerDatabase db, @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        setup(db);
        var completed = recordTree(7, true);
        var partial = recordTree(12, false);
        var originals = List.of(completed, partial);
        var admittedCuts = List.copyOf(core.worldActions.trees.submissions);
        var expected = originals.stream().map(id -> evidence.receipt(id).orElseThrow()).toList();
        assertEquals(List.of(TreeFellingState.COMPLETED, TreeFellingState.REVIEW_REQUIRED),
            expected.stream().map(TreeFellingReceipt::state).toList());

        long originalHashes = VillagerForestReadCounts.count(directory.resolve("original.jfr"),
            VillagerTreeFellingTasks.class, "digest", () -> {
                for (int pass = 0; pass < 4; pass++) for (var id : originals) {
                    // The uncached journal reader verifies both original calls on every pass.
                    assertEquals(1, tasks.observations(id).orElseThrow().size());
                    assertEquals(1, tasks.observations(id).orElseThrow().size());
                }
            });
        var reader = new VillagerTreeFellingEvidence(tasks);
        long workingHashes = VillagerForestReadCounts.count(directory.resolve("working.jfr"),
            VillagerTreeFellingTasks.class, "digest", () -> {
                for (int pass = 0; pass < 4; pass++) for (int i = 0; i < originals.size(); i++) {
                    var id = originals.get(i);
                    var parent = tasks.get(id).orElseThrow();
                    assertEquals(expected.get(i), reader.receipt(id).orElseThrow());
                    assertEquals(id.equals(completed), reader.confirmed(parent.intent(), parent.expectedId().value()));
                }
            });
        assertEquals(16, originalHashes);
        assertEquals(2, workingHashes);

        byte[] replaced = tasks.observations(completed).orElseThrow().getFirst().payload();
        replaced[replaced.length - 1] ^= 1;
        long rechecks = VillagerForestReadCounts.count(directory.resolve("changed.jfr"),
            VillagerTreeFellingTasks.class, "digest", () -> {
                reader.clear();
                assertEquals(expected.getFirst(), reader.receipt(completed).orElseThrow());
                db.write(c -> {
                    try (var row = c.prepareStatement("UPDATE tree_felling_evidence SET payload=? WHERE task_id=?")) {
                        row.setBytes(1, replaced);
                        row.setString(2, completed.toString());
                        assertEquals(1, row.executeUpdate());
                    }
                });
                assertTrue(reader.receipt(completed).isEmpty());
                assertFalse(tasks.readable());
            });
        assertEquals(2, rechecks, "cold read and same-key same-length altered bytes both required full SHA-256");
        assertEquals(admittedCuts, core.worldActions.trees.submissions);
        System.out.printf("Forest original journal row hashes %d, retained hashes %d, cold and changed hashes %d%n",
            originalHashes, workingHashes, rechecks);
    }

    @Test void repeatedVillagePassesReuseAllFortyNineOriginalsButColdReopenChecksEachAgain(VillagerDatabase db) {
        setup(db);
        List<UUID> originals = new ArrayList<>();
        for (int i = 0; i < 49; i++) originals.add(recordTree(i, i < 32));
        int[] decodes = {0};
        int[] comparisons = {0};
        VillagerTreeFellingEvidence.Decoder decoder = bytes -> {
            decodes[0]++;
            return VillagerTreeReceiptCodec.decode(bytes);
        };
        java.util.function.BiPredicate<TreeFellingRequest, TreeFellingRequest> matches = (actual, expected) -> {
            comparisons[0]++;
            return actual.equals(expected);
        };
        var reader = new VillagerTreeFellingEvidence(tasks, decoder, matches);
        for (int pass = 0; pass < 3; pass++) {
            for (int i = 0; i < originals.size(); i++) {
                var value = reader.receipt(originals.get(i)).orElseThrow();
                assertEquals(i < 32, VillagerTreeFellingEvidence.completed(value));
            }
        }
        assertEquals(49, decodes[0], "the same 49 journal originals survived three ordered passes");
        assertEquals(49, comparisons[0]);
        var reopened = new VillagerTreeFellingEvidence(new VillagerTreeFellingTasks(db), decoder, matches);
        for (var original : originals) assertTrue(reopened.receipt(original).isPresent());
        assertEquals(98, decodes[0]);
        assertEquals(98, comparisons[0]);
    }

    @Test void retainedReceiptCountAndCombinedPayloadBytesEachEvictTheOldestObservation(VillagerDatabase db)
            throws Exception {
        setup(db);
        int[] decodes = {0};
        var reader = new VillagerTreeFellingEvidence(tasks, bytes -> {
            decodes[0]++;
            return VillagerTreeReceiptCodec.decode(bytes);
        });
        UUID first = recordTree(0, true);
        assertTrue(reader.receipt(first).isPresent());
        final int ceiling = VillagerTreeFellingEvidence.MAX_DECODED_OBSERVATIONS;
        for (int i = 1; i <= ceiling; i++) assertTrue(reader.receipt(recordTree(i, true)).isPresent());
        assertEquals(ceiling + 1, decodes[0]);
        assertTrue(reader.receipt(first).isPresent());
        assertEquals(ceiling + 2, decodes[0], "even tiny receipts have an entry ceiling");

        reader.clear();
        cellDetail = "x".repeat(60_000);
        final int large = ceiling + 1;
        UUID oldestLarge = recordTree(large, true);
        int payloadSize = tasks.observations(oldestLarge).orElseThrow().getFirst().payloadSize();
        int fitting = VillagerTreeFellingEvidence.MAX_RETAINED_PAYLOAD_BYTES / payloadSize;
        assertTrue(fitting > 1 && fitting < ceiling);
        int previous = decodes[0];
        assertTrue(reader.receipt(oldestLarge).isPresent());
        var largeRows = new ArrayList<UUID>();
        for (int i = 1; i < fitting; i++) {
            var row = recordTree(large + i, true);
            largeRows.add(row);
            assertTrue(reader.receipt(row).isPresent());
        }
        assertTrue(reader.receipt(oldestLarge).isPresent());
        assertEquals(previous + fitting, decodes[0], "every original within the byte budget stays readable");
        assertTrue(reader.receipt(recordTree(large + fitting, true)).isPresent());
        assertTrue(reader.receipt(oldestLarge).isPresent(), "the recently re-read original survives");
        assertEquals(previous + fitting + 1, decodes[0]);
        assertTrue(reader.receipt(largeRows.getFirst()).isPresent());
        assertEquals(previous + fitting + 2, decodes[0], "one additional payload evicts the least recently read");
    }

    @Test void reopenedChangedOriginalAuthorizationRejectsThePriorReceiptEvenWithTheSameOfficialId(VillagerDatabase db)
            throws Exception {
        setup(db);
        work.start(intent, view, now);
        var original = receipt(TreeFellingState.COMPLETED, ActorProviderKey.paperMannequin(intent.body()), true);
        assertTrue(evidence.retain(intent.task(), original));
        assertTrue(evidence.confirmed(intent, original.requestId().value()));
        var auth = intent.authorization();
        var changedAuth = new WorldActionAuthorization(auth.submitter(), auth.ownerKey(), auth.allowedKinds(),
            auth.purposeCode(), auth.expiresAt().plusSeconds(1));
        var changed = new VillagerTreeFellingIntent(intent.task(), intent.key(), intent.identity(), intent.actor(), intent.body(),
            intent.village(), intent.topology(), intent.selected(), intent.base(), intent.retained(), intent.replant(), changedAuth);
        assertEquals(original.requestId(), changed.request().requestId());
        assertNotEquals(original.request(), changed.request());
        db.write(c -> {
            try (var row = c.prepareStatement("UPDATE tree_felling_tasks SET payload=? WHERE task_id=?")) {
                row.setBytes(1, VillagerTreeFellingCodec.encode(changed));
                row.setString(2, intent.task().toString());
                assertEquals(1, row.executeUpdate());
            }
        });
        wire(db);
        assertTrue(tasks.readable());
        assertTrue(evidence.receipt(intent.task()).isEmpty());
        assertFalse(evidence.confirmed(changed, original.requestId().value()));
        assertEquals(VillagerTreeFellingTasks.State.REVIEW_REQUIRED, tasks.get(intent.task()).orElseThrow().state());
        assertEquals(1, core.worldActions.trees.submissions.size());
    }

    @Test void retainedContradictoryEffectsAndCorruptBytesNeverConfirm(VillagerDatabase db)throws Exception {
        setup(db);work.start(intent,view,now);var first=receipt(TreeFellingState.COMPLETED,ActorProviderKey.paperMannequin(intent.body()),true);
        assertTrue(evidence.retain(intent.task(),first));assertTrue(evidence.confirmed(intent,first.requestId().value()));
        var changed=receipt(TreeFellingState.COMPLETED,first.originalBody(),true);assertTrue(evidence.retain(intent.task(),changed));assertFalse(evidence.confirmed(intent,first.requestId().value()));
        sql(db,"UPDATE tree_felling_evidence SET payload=X'00'");assertFalse(evidence.confirmed(intent,first.requestId().value()));assertFalse(tasks.readable());
    }
    @Test void exactPartialUnknownDropAndToolAbsenceSurviveCodecWithoutInventingCompletion(VillagerDatabase db)throws Exception {
        setup(db);var original=receipt(TreeFellingState.REVIEW_REQUIRED,ActorProviderKey.paperMannequin(intent.body()),false);
        var before=original.cells().getFirst().outcome().orElseThrow().toolBefore();
        var nativeValue=new TreeFellingCellReceipt.NativeBreak(true,Optional.empty(),List.of(new TreeFellingCellReceipt.Drop(UUID.randomUUID(),TreeFellingCellReceipt.Added.UNKNOWN,Optional.empty())),false,"drop_unknown");
        var outcome=new TreeFellingCellReceipt.Outcome(TreeFellingCellReceipt.State.REVIEW_REQUIRED,Optional.empty(),before,Optional.empty(),Optional.of(nativeValue),false,false,"partial_unknown");
        var partial=new TreeFellingReceipt(original.request(),original.requestId(),original.originalBody(),original.intentFingerprint(),original.planFingerprint(),TreeFellingState.REVIEW_REQUIRED,OptionalInt.of(2),List.of(new TreeFellingCellReceipt(0,intent.base(),"minecraft:oak_log[axis=y]",Optional.of(outcome))),false,now);
        assertEquals(partial,VillagerTreeReceiptCodec.decode(VillagerTreeReceiptCodec.encode(partial)));
    }

    @Test void durableFullIntentAndOfficialIdPrecedeAnyToolSelection(VillagerDatabase db) {
        var selected=new java.util.concurrent.atomic.AtomicBoolean();
        equipment=id->{
            assertEquals(Optional.of(intent.request().requestId().value()),tasks.knownCoreId(intent.task()));
            assertEquals(VillagerTreeFellingTasks.State.SUBMITTED,tasks.get(intent.task()).orElseThrow().state());
            selected.set(true);
        };
        setup(db);
        core.worldActions.trees.admission=request->{
            assertTrue(selected.get());
            status(TreeFellingState.PREPARING);
            return ApiResult.accepted(request.requestId());
        };
        assertTrue(work.start(intent,view,now).driving());
    }

    @Test void terminalPollClosesFromItsVerifiedReceiptButAReplacedEntryIsReadAgain(
            VillagerDatabase db, @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        setup(db);
        work.start(intent, view, now);
        final var id = intent.request().requestId();
        final var body = ActorProviderKey.paperMannequin(intent.body());
        final var terminal = receipt(TreeFellingState.COMPLETED, body, true);
        status(TreeFellingState.COMPLETED);
        core.worldActions.trees.receipts.put(id, terminal);
        long terminalReads = VillagerForestReadCounts.count(directory.resolve("terminal.jfr"),
            VillagerTreeFellingTasks.class, "observations",
            () -> assertEquals(Optional.of(terminal), work.poll(intent.task(), false).receipt()));
        assertEquals(2, terminalReads, "one empty read before Core status and one after the receipt write");
        assertEquals(VillagerTreeFellingTasks.State.COMPLETED, tasks.get(intent.task()).orElseThrow().state());
        assertTrue(evidence.confirmed(intent, id.value()));
        assertEquals(1, core.worldActions.trees.submissions.size());

        // A second original whose entry is replaced by a conflicting receipt after its verification.
        intent = intentAt(8);
        status(TreeFellingState.PREPARING);
        work.start(intent, view, now);
        final var second = intent.request().requestId();
        assertTrue(evidence.retain(intent.task(), receipt(TreeFellingState.COMPLETED, body, true)));
        final var verified = evidence.verified(intent.task()).orElseThrow();
        final var failed = new VillagerTreeFellingEvidence.Verified(verified.parent(),
            receipt(TreeFellingState.FAILED, body, true));
        assertFalse(tasks.completed(failed), "only a completed whole-tree receipt closes a task");
        assertTrue(evidence.retain(intent.task(), receipt(TreeFellingState.REVIEW_REQUIRED, body, false)));
        assertNotSame(verified.parent(), tasks.get(intent.task()).orElseThrow());
        long staleReads = VillagerForestReadCounts.count(directory.resolve("stale.jfr"),
            VillagerTreeFellingTasks.class, "observations", () -> assertFalse(tasks.completed(verified)));
        assertEquals(1, staleReads, "a replaced entry repeats the independent journal read");
        assertEquals(VillagerTreeFellingTasks.State.REVIEW_REQUIRED, tasks.get(intent.task()).orElseThrow().state());
        assertFalse(evidence.confirmed(intent, second.value()));
        assertEquals(2, core.worldActions.trees.submissions.size());
    }
}
