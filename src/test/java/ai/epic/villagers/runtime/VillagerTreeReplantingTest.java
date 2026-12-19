package ai.epic.villagers.runtime;

import ai.epic.core.api.*;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.*;
import ai.epic.villagers.*;
import ai.epic.villagers.api.*;
import ai.epic.villagers.storage.*;
import ai.epic.villagers.subject.VillagerOwnership;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises original per-seed recovery, durable planting restrictions and physical revalidation. */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerTreeReplantingTest {
    final VillagerCoreApiFixture core=new VillagerCoreApiFixture();final VillagerWorldFixture world=new VillagerWorldFixture();
    final VillagerResidentView view=VillagerResidentViews.view(world,10,"forester",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
    final Instant[] now={Instant.ofEpochSecond(1000)};final boolean[] confirmed={true},allowed={true};
    final VillagerTreeReplantPolicy.Decision[] scope={VillagerTreeReplantPolicy.Decision.ALLOW};
    final Set<ai.epic.core.api.actor.ActorId> edge=new HashSet<>();final Set<String> alarms=new HashSet<>();
    final Map<BlockCoordinate,BlockKeyFact> facts=new HashMap<>();
    VillagerTreeFellingIntent intent;VillagerTreeFellingTasks parents;VillagerTreeReplantSteps steps;VillagerTreeReplanting work;UUID fellingCore;
    void setup(VillagerDatabase db,boolean giant){
        core.actors.register(view.snapshot());
        var base=new BlockCoordinate(0,64,0);var cells=giant?Set.of(base,new BlockCoordinate(1,64,0),new BlockCoordinate(0,64,1),new BlockCoordinate(1,64,1)):Set.of(base);
        var root=new VillagerTreeBaseSurvey.Root(giant?"minecraft:dark_oak_log":"minecraft:oak_log",cells,giant?VillagerTreeBaseSurvey.Shape.TWO_BY_TWO:VillagerTreeBaseSurvey.Shape.SINGLE);
        var topology=new VillagerTreeBaseSurvey.Topology(world.worldId(),view.snapshot().position().orElseThrow().worldKey(),cells,List.of(root),Set.of(),Set.of(),Set.of(),true);
        var candidate=new VillagerTreeBasePolicy.Candidate(topology,root);var choice=new VillagerTreeBasePolicy.Choice(Optional.of(candidate),Set.of(),Set.of(),"synthetic owner policy input",true);
        intent=VillagerTreeFellingIntent.plan(UUID.randomUUID(),view,choice,base,VillagerTreeBasePolicy.replant(candidate.key(),c->true),
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY,view.snapshot().ownerKey(),Set.of(WorldActionKind.BREAK_BLOCK),"tree_felling",now[0].plusSeconds(60)));
        parents=new VillagerTreeFellingTasks(db);parents.prepare(intent,now[0]);parents.claim(intent.task(),view,now[0]);fellingCore=UUID.randomUUID();parents.accepted(intent.task(),fellingCore);
        for(var c:cells){put(c,"minecraft:air");put(VillagerTreeBaseSurvey.offset(c,0,-1,0),"minecraft:grass_block");}
        core.inventory.carry(view.actorId(),seed().value(),cells.size());steps=new VillagerTreeReplantSteps(db,parents);wire(core.actors::snapshot);
    }
    ItemKey seed(){return intent.replant().item().orElseThrow();}
    int confirmationReads;
    int scopeReads;
    void wire(Function<ai.epic.core.api.actor.ActorId,ApiResult<ActorSnapshot>> snapshots){work=new VillagerTreeReplanting(parents,steps,core.worldActions,core.inventory,
        (original,id)->{ confirmationReads++; return confirmed[0]&&original.equals(intent)&&id.equals(fellingCore); },v->allowed[0],()->now[0],snapshots,original->{ scopeReads++; return scope[0]; });}
    void put(BlockCoordinate c,String key){facts.put(c,new BlockKeyFact(c,GroundReadSource.LIVE,Optional.of(key)));}
    VillagerTreeReplanting.Progress tick(){return work.tick(intent.task(),view,new VillagerTreeReplanting.Cells(world.worldId(),intent.topology().worldKey(),facts),new VillagerTreeReplanting.Admission(true,edge,alarms));}
    WorldActionReceipt receipt(WorldActionRequest request){return new WorldActionReceipt(request.requestId(),view.actorId(),WorldActionKind.PLACE_BLOCK,request.target(),request.expectedBlockKey(),seed().value(),Map.of(seed(),-1),view.actorId().value().toString(),now[0].plusSeconds(1));}
    void complete(){var request=core.worldActions.last();core.worldActions.statuses.put(request.requestId(),new WorldActionStatus(request.requestId(),view.actorId(),WorldActionState.COMPLETED,1,"committed",now[0]));
        core.worldActions.receipts.put(request.requestId(),receipt(request));put(VillagerTreeReplantSteps.cell(request.target()),seed().value());
        core.inventory.carry(view.actorId(),seed().value(),core.inventory.snapshot(view.actorId()).value().orElseThrow().aggregateCounts().getOrDefault(seed(),0)-1);}
    void sql(VillagerDatabase db,String sql)throws Exception{db.write(c->{try(var s=c.createStatement()){s.execute(sql);}});}
    @Test void giantBillPersistsFourExactRequestsBeforeFirstClaimAndUsesActualReceipts(VillagerDatabase db)throws Exception{
        setup(db,true);core.worldActions.decide=request->{
            assertEquals(4,steps.steps(intent.task()).size());assertEquals(VillagerTreeReplantSteps.State.DISPATCHING,steps.get(request.requestId()).orElseThrow().state());
            assertEquals(Optional.of(BlockSide.DOWN),request.placedAgainst());assertEquals(MutationConstraints.strictSingleBlock(),request.constraints());return null;};
        assertEquals("native_plant_submitted",tick().code());
        for(int n=1;n<=4;n++){complete();tick();assertEquals(n,steps.steps(intent.task()).stream().filter(s->s.state()==VillagerTreeReplantSteps.State.COMPLETED).count());}
        assertEquals("all_plant_receipts_committed",tick().code());assertEquals(4,core.worldActions.submissions.size());
        assertEquals(4,core.worldActions.submissions.stream().map(WorldActionRequest::requestId).distinct().count());assertEquals(0,core.inventory.snapshot(view.actorId()).value().orElseThrow().aggregateCounts().getOrDefault(seed(),0));
        var loaded=new VillagerTreeReplantSteps(db,new VillagerTreeFellingTasks(db));assertTrue(loaded.readable());assertTrue(loaded.steps(intent.task()).stream().allMatch(s->s.receipt().isPresent()));
    }
    @Test
    void aSavedDenialWhoseFellingIsNoLongerOnRecordIsPassedOverAndTheRestAreRead(VillagerDatabase db) throws Exception {
        setup(db, false);
        // Live 2026-11-30 on the test server: 14 of 21 saved denials named fellings no longer on record; reading them threw, the
        // records read as unreadable, and both foresters said "the replanting records cannot be read" for every tree.
        final UUID gone = UUID.randomUUID();
        db.writeDurable(c -> {
            try (var s = c.prepareStatement("INSERT INTO tree_replant_denials(parent_task,world_id,identity_id,reason,policy,recorded_at) VALUES(?,?,?,?,?,?)")) {
                s.setString(1, gone.toString()); s.setString(2, intent.topology().world().toString());
                s.setString(3, intent.identity().toString()); s.setString(4, VillagerTreeReplantPolicy.Decision.INSIDE_VILLAGE.name());
                s.setString(5, VillagerTreeReplantPolicy.REVISION); s.setString(6, java.time.Instant.EPOCH.toString());
                s.executeUpdate();
            }
        });
        final var loaded = new VillagerTreeReplantSteps(db, new VillagerTreeFellingTasks(db));
        assertTrue(loaded.readable(), "an orphan denial does not make the other records unreadable");
        assertEquals(1, loaded.orphans());
        assertTrue(!loaded.denied(gone) && !loaded.denied(intent.task()));
    }
    @Test
    void olderWorldGrowthMigratesOnlyActiveCoordinatesWithVerifiedPlacementReceipts(@TempDir Path folder) throws Exception {
        final Path file = folder.resolve(VillagerDatabase.FILE_NAME);
        WorldActionReceipt first;
        try (var db = VillagerDatabase.open(file)) {
            setup(db, true);
            tick();
            for (int i = 0; i < 4; i++) {
                complete();
                tick();
            }
            first = steps.steps(intent.task()).getFirst().receipt().orElseThrow();
            final var pos = VillagerTreeReplantSteps.cell(first.target());
            // This position remained active in the older build; the other three had already been retired.
            sql(db, "INSERT INTO planted_saplings VALUES ('"+view.villageKey()+"','"+world.worldId()+"',"
                + pos.x()+","+pos.y()+","+pos.z()+")");
            sql(db, "INSERT INTO planted_saplings VALUES ('"+view.villageKey()+"','"+world.worldId()+"',99,64,99)");
            sql(db, "DROP TABLE sapling_growth_sources");
        }
        try (var db = VillagerDatabase.open(file)) {
            final var oldSteps = new VillagerTreeReplantSteps(db, new VillagerTreeFellingTasks(db));
            final var store = new VillagerGrowthStore(db);
            final var growth = new VillagerUnattendedGrowth(core.worldActions, village -> List.of(), village -> List.of(), (cell, foresterSeed) -> true,
                w -> Optional.of(3), mean -> 1, store, java.util.logging.Logger.getLogger("test"), true);
            assertTrue(growth.saplings().isEmpty(), "untyped legacy coordinates cannot authorize arbitrary block growth");
            for (var step : oldSteps.steps(intent.task())) {
                assertTrue(growth.planted(view.villageKey(), step.receipt().orElseThrow()));
            }
            assertEquals(1, store.loadSaplings().size());
            assertEquals(first.requestId().value(), store.loadSaplings().values().iterator().next().request());
            assertEquals(first.afterBlockKey(), store.loadSaplings().values().iterator().next().block());
        }
    }

    @Test void opaqueOrAbsentFellingEvidenceCannotPrepareOrPlant(VillagerDatabase db)throws Exception{
        setup(db,false);confirmed[0]=false;parents.observe(intent.task(),fellingCore,"synthetic-unclassified",new byte[]{1,2});
        assertEquals("waiting_for_typed_felling_confirmation",tick().code());assertTrue(steps.steps(intent.task()).isEmpty());assertTrue(core.worldActions.submissions.isEmpty());assertTrue(core.inventory.held.isEmpty());
    }
    @Test void incompleteUsableSeedBillUnreadSoilOccupiedTargetAndPolicyVetoCauseZeroCalls(VillagerDatabase db)throws Exception{
        setup(db,true);core.inventory.carry(view.actorId(),seed().value(),3);assertEquals("waiting_for_all_real_usable_seeds",tick().code());assertTrue(steps.steps(intent.task()).isEmpty());
        core.inventory.carry(view.actorId(),seed().value(),4);var c=intent.base();facts.put(c,new BlockKeyFact(c,GroundReadSource.DISK,Optional.of("minecraft:air")));
        assertEquals("waiting_for_actual_empty_targets_and_soil",tick().code());put(c,"minecraft:oak_planks");tick();assertTrue(steps.steps(intent.task()).isEmpty());
        put(c,"minecraft:air");allowed[0]=false;tick();assertTrue(core.worldActions.submissions.isEmpty());
    }
    @Test void currentHungerAlarmAndReplacementBodyStopBeforeAnyPlant(VillagerDatabase db)throws Exception{
        setup(db,false);edge.add(view.actorId());tick();edge.clear();alarms.add(view.villageKey());tick();alarms.clear();
        var replacement=new ai.epic.villagers.population.VillagerResident(view.resident().owner(),UUID.randomUUID(),"Replacement",view.resident().scheduleKind(),2);
        var next=new VillagerResidentView(replacement,view.snapshot(),view.world(),view.position(),view.phase(),false,view.villageKey(),view.villageCenter());
        work.tick(intent.task(),next,new VillagerTreeReplanting.Cells(world.worldId(),intent.topology().worldKey(),facts),new VillagerTreeReplanting.Admission(true,Set.of(),Set.of()));
        var other=VillagerCoreApiFixture.snapshot(view.actorId(),view.snapshot().ownerKey(),view.snapshot().position().orElseThrow(),true,UUID.randomUUID());core.actors.register(other);tick();
        assertTrue(steps.steps(intent.task()).isEmpty());assertTrue(core.worldActions.submissions.isEmpty());
    }
    @Test void freshBodyIsCheckedAgainAfterSeedSelection(VillagerDatabase db)throws Exception{
        setup(db,false);var count=new java.util.concurrent.atomic.AtomicInteger();var other=VillagerCoreApiFixture.snapshot(view.actorId(),view.snapshot().ownerKey(),view.snapshot().position().orElseThrow(),true,UUID.randomUUID());
        wire(actor->ApiResult.success(count.incrementAndGet()==1?view.snapshot():other));assertEquals("body_or_root_stance_changed_before_native_plant",tick().code());assertTrue(core.worldActions.submissions.isEmpty());
        assertEquals(VillagerTreeReplantSteps.State.REVIEW_REQUIRED,steps.steps(intent.task()).getFirst().state());
    }
    @Test void soilAndEmptyCellAreRecheckedBetweenEverySeed(VillagerDatabase db)throws Exception{
        setup(db,true);tick();complete();var second=steps.steps(intent.task()).get(1);put(VillagerTreeReplantSteps.cell(second.request().target()),"minecraft:stone");
        assertEquals("replant_current_cell_changed_or_unknown",tick().code());assertEquals(1,core.worldActions.submissions.size());
    }
    @Test void freshActualStanceAfterSeedSelectionCannotUseAnOldOffRootCapture(VillagerDatabase db)throws Exception{
        setup(db,false);var calls=new java.util.concurrent.atomic.AtomicInteger();
        var moved=VillagerCoreApiFixture.snapshot(view.actorId(),view.snapshot().ownerKey(),new WorldPosition(world.worldId(),intent.topology().worldKey(),0.5,64,0.5,0,0),true,
            ai.epic.villagers.population.VillagerResidentDirectory.providerEntityId(view.snapshot()).orElseThrow());
        wire(actor->ApiResult.success(calls.incrementAndGet()==1?view.snapshot():moved));
        assertEquals("body_or_root_stance_changed_before_native_plant",tick().code());assertTrue(core.worldActions.submissions.isEmpty());
    }
    @Test void actorOnRootCellCannotPlantUnderItsFeet(VillagerDatabase db)throws Exception{
        setup(db,false);var standing=new VillagerResidentView(view.resident(),view.snapshot(),view.world(),world.location(0.5,64,0.5),view.phase(),false,view.villageKey(),view.villageCenter());
        var result=work.tick(intent.task(),standing,new VillagerTreeReplanting.Cells(world.worldId(),intent.topology().worldKey(),facts),new VillagerTreeReplanting.Admission(true,Set.of(),Set.of()));
        assertEquals("waiting_for_actor_off_all_root_cells",result.code());assertTrue(core.worldActions.submissions.isEmpty());
    }
    @Test void originalLiveBodyOnFourRootFootprintReportsDepartureBeforePlanting(VillagerDatabase db)throws Exception {
        setup(db,true);
        var root = intent.replant().positions().iterator().next();
        var position = new WorldPosition(world.worldId(), intent.topology().worldKey(),
            root.x()+.5, root.y(), root.z()+.5, 0, 0);
        var snapshot = VillagerCoreApiFixture.snapshot(view.actorId(), view.snapshot().ownerKey(), position, true,
            ai.epic.villagers.population.VillagerResidentDirectory.providerEntityId(view.snapshot()).orElseThrow());
        var standing = new VillagerResidentView(view.resident(), snapshot, view.world(),
            world.location(position.x(), position.y(), position.z()), view.phase(), false, view.villageKey(), view.villageCenter());
        core.actors.register(snapshot);
        var cells = new VillagerTreeReplanting.Cells(world.worldId(), intent.topology().worldKey(), facts);
        var result = work.tick(intent.task(), standing, () -> cells,
            new VillagerTreeReplanting.Admission(true, Set.of(), Set.of()), VillagerTreeReplantPolicy.Decision.ALLOW);
        assertEquals("waiting_for_actor_off_all_root_cells", result.code());
        assertTrue(steps.steps(intent.task()).isEmpty());
        assertTrue(core.worldActions.submissions.isEmpty());
    }

    @Test void originalActorCanSearchForMissingSeedWhileStandingOnARoot(VillagerDatabase db)throws Exception {
        setup(db,true);
        var root = intent.replant().positions().iterator().next();
        var position = new WorldPosition(world.worldId(), intent.topology().worldKey(),
            root.x()+.5, root.y(), root.z()+.5, 0, 0);
        var snapshot = VillagerCoreApiFixture.snapshot(view.actorId(), view.snapshot().ownerKey(), position, true,
            ai.epic.villagers.population.VillagerResidentDirectory.providerEntityId(view.snapshot()).orElseThrow());
        var standing = new VillagerResidentView(view.resident(), snapshot, view.world(),
            world.location(position.x(), position.y(), position.z()), view.phase(), false, view.villageKey(), view.villageCenter());
        core.actors.register(snapshot);
        core.inventory.carry(view.actorId(), seed().value(), 0);
        var cells = new VillagerTreeReplanting.Cells(world.worldId(), intent.topology().worldKey(), facts);
        var result = work.tick(intent.task(), standing, cells,
            new VillagerTreeReplanting.Admission(true, Set.of(), Set.of()));
        assertEquals("waiting_for_all_real_usable_seeds", result.code());
        assertTrue(steps.steps(intent.task()).isEmpty());
        assertTrue(core.worldActions.submissions.isEmpty());
    }

    @Test void lostReplyAndReloadReconcileExactSingleReceiptWithoutResubmission(VillagerDatabase db)throws Exception{
        setup(db,false);core.worldActions.decide=request->{throw new IllegalStateException("lost reply after native admission");};tick();assertEquals(1,core.worldActions.submissions.size());
        complete();parents=new VillagerTreeFellingTasks(db);steps=new VillagerTreeReplantSteps(db,parents);wire(core.actors::snapshot);
        assertEquals("all_plant_receipts_committed",tick().code());assertEquals(1,core.worldActions.submissions.size());assertEquals(1,steps.steps(intent.task()).size());
    }
    @Test void completedStatusWithoutReceiptAndCurrentSaplingNeverProvesAPlant(VillagerDatabase db)throws Exception{
        setup(db,false);tick();complete();core.worldActions.receipts.clear();assertEquals("replant_step_review_or_failed",tick().code());
        for(int n=0;n<3;n++){tick();}assertEquals(1,core.worldActions.submissions.size());assertEquals(0,tick().confirmedPlantReceipts());
    }
    @Test void receiptWriteFailureRetainsExactEvidenceAndRetriesOnlyMetadata(VillagerDatabase db)throws Exception{
        setup(db,false);tick();var request=core.worldActions.last();complete();
        sql(db,"CREATE TRIGGER no_receipt BEFORE UPDATE ON tree_replant_steps WHEN NEW.receipt IS NOT NULL BEGIN SELECT RAISE(FAIL,'injected receipt failure'); END");
        var first=tick();assertFalse(first.driving());assertEquals(1,steps.unsavedEvidence());assertEquals(VillagerTreeReplantSteps.State.SUBMITTED,steps.steps(intent.task()).getFirst().state());
        sql(db,"DROP TRIGGER no_receipt");assertEquals("all_plant_receipts_committed",tick().code());assertEquals(0,steps.unsavedEvidence());assertEquals(1,core.worldActions.submissions.size());
        assertEquals(receipt(request),steps.steps(intent.task()).getFirst().receipt().orElseThrow());
    }
    @Test void batchIntentAndClaimFailuresCannotSubmitAndDoNotReplaceTheSavedId(VillagerDatabase db)throws Exception{
        setup(db,true);sql(db,"CREATE TRIGGER no_batch BEFORE INSERT ON tree_replant_steps WHEN NEW.ordinal=2 BEGIN SELECT RAISE(FAIL,'injected batch failure'); END");
        assertEquals("replant_intent_write_unavailable",tick().code());assertTrue(steps.steps(intent.task()).isEmpty());assertTrue(core.worldActions.submissions.isEmpty());
        sql(db,"DROP TRIGGER no_batch");sql(db,"CREATE TRIGGER no_claim BEFORE UPDATE ON tree_replant_steps WHEN NEW.state='DISPATCHING' BEGIN SELECT RAISE(FAIL,'injected claim failure'); END");
        assertEquals("replant_claim_unavailable",tick().code());var original=steps.steps(intent.task()).getFirst().request();assertTrue(core.worldActions.submissions.isEmpty());
        sql(db,"DROP TRIGGER no_claim");tick();assertEquals(original,core.worldActions.last());assertEquals(1,core.worldActions.submissions.size());
    }
    @Test void nativeProtectionFailureAndPendingHungerCancelNeverRefillOrContinueTheBill(VillagerDatabase db)throws Exception{
        setup(db,true);tick();var request=core.worldActions.last();core.worldActions.cancelDecision=id->ApiResult.success(new WorldActionStatus(id,view.actorId(),WorldActionState.FAILED,0,"cancelled",now[0]));
        edge.add(view.actorId());tick();assertEquals(List.of(request.requestId()),core.worldActions.cancelled);edge.clear();tick();assertEquals(1,core.worldActions.submissions.size());assertEquals(4,core.inventory.snapshot(view.actorId()).value().orElseThrow().aggregateCounts().getOrDefault(seed(),0));
    }
    @Test void acceptedMetadataFailurePollsOnlyTheAlreadyKnownIdAndCommittingCancelStaysDriven(VillagerDatabase db)throws Exception{
        setup(db,false);sql(db,"CREATE TRIGGER no_submitted BEFORE UPDATE ON tree_replant_steps WHEN NEW.state='SUBMITTED' BEGIN SELECT RAISE(FAIL,'injected acceptance failure'); END");
        core.worldActions.decide=request->{core.worldActions.statuses.put(request.requestId(),new WorldActionStatus(request.requestId(),view.actorId(),WorldActionState.COMMITTING,0.5,"committing",now[0]));return null;};
        assertEquals("plant_acceptance_write_unavailable",tick().code());var request=core.worldActions.last();
        core.worldActions.cancelDecision=id->ApiResult.success(core.worldActions.statuses.get(id));edge.add(view.actorId());
        assertTrue(tick().driving());assertEquals(1,core.worldActions.submissions.size());assertEquals(List.of(request.requestId()),core.worldActions.cancelled);
        sql(db,"DROP TRIGGER no_submitted");complete();tick();assertEquals(1,steps.steps(intent.task()).stream().filter(s->s.state()==VillagerTreeReplantSteps.State.COMPLETED).count());
        assertEquals(1,core.worldActions.submissions.size());
    }
    @Test void nativeProtectionRefusalIsNeverResubmittedOrTreatedAsPlanted(VillagerDatabase db)throws Exception{
        setup(db,false);core.worldActions.refusal=ApiResult.failure(ApiOutcome.CONFLICT,"protection_denied","fixture");
        assertEquals("plant_submission_unknown_or_refused",tick().code());for(int n=0;n<3;n++){tick();}
        assertEquals(1,core.worldActions.submissions.size());assertEquals(0,tick().confirmedPlantReceipts());assertEquals(1,core.inventory.snapshot(view.actorId()).value().orElseThrow().aggregateCounts().getOrDefault(seed(),0));
    }
    @Test void missingOnePersistedGiantStepCannotBecomeAThreeSeedCompletion(VillagerDatabase db)throws Exception{
        setup(db,true);tick();sql(db,"DELETE FROM tree_replant_steps WHERE ordinal=3");
        var loaded=new VillagerTreeReplantSteps(db,parents);assertFalse(loaded.readable());assertTrue(loaded.steps(intent.task()).isEmpty());
    }
    @Test void newForbiddenPolicySuppressesOldBillsAndSurvivesReloadWithoutRewritingFellingIntent(VillagerDatabase db)throws Exception{
        setup(db,true);tick();var request=core.worldActions.last();var original=intent;
        scope[0]=VillagerTreeReplantPolicy.Decision.INSIDE_VILLAGE;
        assertEquals("replant_bill_durably_forbidden",tick().code());assertEquals(List.of(request.requestId()),core.worldActions.cancelled);
        assertTrue(steps.effectiveBill(intent.task()).orElseThrow().positions().isEmpty());assertEquals(4,parents.get(intent.task()).orElseThrow().intent().replant().positions().size());
        parents=new VillagerTreeFellingTasks(db);steps=new VillagerTreeReplantSteps(db,parents);wire(core.actors::snapshot);scope[0]=VillagerTreeReplantPolicy.Decision.ALLOW;
        assertEquals("replant_bill_durably_forbidden",tick().code());assertTrue(steps.denialDurable(intent.task()));assertEquals(original,parents.get(intent.task()).orElseThrow().intent());
        assertEquals(1,core.worldActions.submissions.size());
    }
    @Test void durableDenialSkipsAreaAndCellReadsButDrainsItsOriginalCommittingPlantAfterRestart(VillagerDatabase db) {
        setup(db, false);
        assertEquals("native_plant_submitted", tick().code());
        var request = core.worldActions.last();
        var committing = new WorldActionStatus(request.requestId(), view.actorId(), WorldActionState.COMMITTING,
            0.5, "committing", now[0]);
        core.worldActions.statuses.put(request.requestId(), committing);
        core.worldActions.cancelDecision = id -> ApiResult.success(core.worldActions.statuses.get(id));
        scope[0] = VillagerTreeReplantPolicy.Decision.GROWTH_BLOCKS_USE;
        assertTrue(tick().driving());
        assertTrue(steps.denialDurable(intent.task()));

        parents = new VillagerTreeFellingTasks(db);
        steps = new VillagerTreeReplantSteps(db, parents);
        wire(core.actors::snapshot);
        assertTrue(steps.denialDurable(intent.task()));
        scope[0] = VillagerTreeReplantPolicy.Decision.ALLOW;
        int before = scopeReads;
        int[] cellReads = {0};
        var admission = new VillagerTreeReplanting.Admission(true, edge, alarms);
        java.util.function.Supplier<VillagerTreeReplanting.Cells> liveCells = () -> {
            cellReads[0]++;
            return new VillagerTreeReplanting.Cells(world.worldId(), intent.topology().worldKey(), facts);
        };
        var pending = work.tick(intent.task(), view, liveCells, admission);
        assertEquals("replant_bill_durably_forbidden", pending.code());
        assertTrue(pending.driving());
        complete();
        var ended = work.tick(intent.task(), view, liveCells, admission);
        assertFalse(ended.driving());
        assertEquals(1, ended.confirmedPlantReceipts());
        assertEquals("replant_bill_durably_forbidden", ended.code());
        assertEquals(List.of(request.requestId(), request.requestId(), request.requestId()), core.worldActions.cancelled);
        assertEquals(1, core.worldActions.submissions.size());
        assertEquals(0, scopeReads - before, "no protection-area survey after a durable denial");
        assertEquals(0, cellReads[0], "no native cell read after a durable denial");
    }

    @Test void waitingForClearanceDoesNotRereadReceiptAndAnAdmittedPlantChecksAfterCellRead(VillagerDatabase db) {
        setup(db,false);
        scope[0] = VillagerTreeReplantPolicy.Decision.UNKNOWN;
        assertEquals("waiting_for_known_area_and_grown_clearance", tick().code());
        assertEquals(0, confirmationReads);
        scope[0] = VillagerTreeReplantPolicy.Decision.ALLOW;
        var result = work.tick(intent.task(), view, () -> {
            confirmed[0] = false;
            return new VillagerTreeReplanting.Cells(world.worldId(), intent.topology().worldKey(), facts);
        }, new VillagerTreeReplanting.Admission(true,edge,alarms));
        assertEquals(1, confirmationReads);
        assertEquals("waiting_for_typed_felling_confirmation", result.code());
        assertTrue(core.worldActions.submissions.isEmpty());
    }

    @Test void unknownGrowthWaitsWithoutDiscardingOutsideBillButKnownDenialNeverReopens(VillagerDatabase db)throws Exception{
        setup(db,false);scope[0]=VillagerTreeReplantPolicy.Decision.UNKNOWN;
        assertEquals("waiting_for_known_area_and_grown_clearance",tick().code());assertTrue(steps.steps(intent.task()).isEmpty());assertFalse(steps.denied(intent.task()));
        scope[0]=VillagerTreeReplantPolicy.Decision.GROWTH_BLOCKS_USE;assertEquals("replant_bill_durably_forbidden",tick().code());
        scope[0]=VillagerTreeReplantPolicy.Decision.ALLOW;tick();assertTrue(core.worldActions.submissions.isEmpty());assertTrue(steps.effectiveBill(intent.task()).orElseThrow().item().isEmpty());
    }

    @Test void preparedClearOnlyDischargesIdleWorkAndReadyOrPendingPlantingChecksCurrentProtection(VillagerDatabase db) {
        setup(db,false);
        var admission = new VillagerTreeReplanting.Admission(true, edge, alarms);
        int[] liveCells = {0};
        java.util.function.Supplier<VillagerTreeReplanting.Cells> cells = () -> {
            liveCells[0]++;
            return new VillagerTreeReplanting.Cells(world.worldId(), intent.topology().worldKey(), facts);
        };
        var clear = VillagerTreeReplantPolicy.Decision.ALLOW;
        allowed[0] = false;
        assertEquals("waiting_for_current_owner_policy", work.tick(intent.task(), view, cells, admission, clear).code());
        allowed[0] = true;
        core.inventory.carry(view.actorId(), seed().value(), 0);
        assertEquals("waiting_for_all_real_usable_seeds", work.tick(intent.task(), view, cells, admission, clear).code());
        assertEquals(0, scopeReads);
        assertEquals(0, liveCells[0]);
        assertTrue(steps.steps(intent.task()).isEmpty());
        assertTrue(core.worldActions.submissions.isEmpty());

        core.inventory.carry(view.actorId(), seed().value(), 1);
        scope[0] = VillagerTreeReplantPolicy.Decision.UNKNOWN;
        assertEquals("waiting_for_known_area_and_grown_clearance", work.tick(intent.task(), view, cells, admission, clear).code());
        assertEquals(1, scopeReads);
        assertTrue(steps.steps(intent.task()).isEmpty());
        scope[0] = clear;
        assertEquals("native_plant_submitted", work.tick(intent.task(), view, cells, admission, clear).code());
        assertEquals(3, scopeReads, "fresh original clearance before preparing and after selecting the seed");
        assertEquals(1, liveCells[0]);
        var request = core.worldActions.last();
        scope[0] = VillagerTreeReplantPolicy.Decision.INSIDE_VILLAGE;
        assertEquals("replant_bill_durably_forbidden", work.tick(intent.task(), view, cells, admission, clear).code());
        assertEquals(List.of(request.requestId()), core.worldActions.cancelled);
        assertTrue(steps.denialDurable(intent.task()));
        assertEquals(1, core.worldActions.submissions.size());
    }
    @Test void denialWriteFailureStillBlocksSeedsAndRetriesOnlyItsRestrictionMetadata(VillagerDatabase db)throws Exception{
        setup(db,false);scope[0]=VillagerTreeReplantPolicy.Decision.INSIDE_VILLAGE;
        sql(db,"CREATE TRIGGER no_denial BEFORE INSERT ON tree_replant_denials BEGIN SELECT RAISE(FAIL,'injected policy failure'); END");
        assertEquals("replant_bill_forbidden_pending_save",tick().code());assertTrue(core.worldActions.submissions.isEmpty());assertFalse(steps.denialDurable(intent.task()));
        sql(db,"DROP TRIGGER no_denial");scope[0]=VillagerTreeReplantPolicy.Decision.ALLOW;assertEquals("replant_bill_durably_forbidden",tick().code());assertTrue(steps.denialDurable(intent.task()));
        assertTrue(core.worldActions.submissions.isEmpty());
    }
    @Test void malformedReceiptAndCorruptOrIncompleteDurableBillStayUnknown(VillagerDatabase db)throws Exception{
        setup(db,false);tick();complete();var request=core.worldActions.last();var actual=receipt(request);
        core.worldActions.receipts.put(request.requestId(),new WorldActionReceipt(actual.requestId(),actual.actorId(),actual.kind(),actual.target(),actual.beforeBlockKey(),actual.afterBlockKey(),Map.of(seed(),-2),actual.attributionId(),actual.committedAt()));
        assertEquals("replant_step_review_or_failed",tick().code());assertEquals(0,tick().confirmedPlantReceipts());assertEquals(1,core.worldActions.submissions.size());
        sql(db,"UPDATE tree_replant_steps SET receipt=X'00'");assertFalse(new VillagerTreeReplantSteps(db,parents).readable());
    }
    @Test void realWorldResetClearsPerCellRequestsAndReceipts(VillagerDatabase db,@TempDir Path folder)throws Exception{
        setup(db,false);tick();complete();tick();scope[0]=VillagerTreeReplantPolicy.Decision.INSIDE_VILLAGE;tick();assertTrue(VillagerWorldReset.run(db,folder,held->Set.of(world.worldId()),java.util.logging.Logger.getLogger("test")).isPresent());
        var reset=new VillagerTreeReplantSteps(db,new VillagerTreeFellingTasks(db));assertTrue(reset.readable());assertTrue(reset.steps(intent.task()).isEmpty());
    }
    @Test void freshUnknownDuringSeedSelectionNeverClaimsOrPlacesAndCanReadAgain(VillagerDatabase db) {
        setup(db,false);core.inventory.afterHeldSelection=actor->scope[0]=VillagerTreeReplantPolicy.Decision.UNKNOWN;
        assertEquals("waiting_for_known_area_and_grown_clearance",tick().code());
        assertTrue(core.worldActions.submissions.isEmpty());assertEquals(VillagerTreeReplantSteps.State.PREPARED,steps.steps(intent.task()).getFirst().state());
        core.inventory.afterHeldSelection=actor->{ };scope[0]=VillagerTreeReplantPolicy.Decision.ALLOW;
        assertTrue(tick().driving());assertEquals(1,core.worldActions.submissions.size());
    }
    @Test void newProtectedUseDuringSeedSelectionDurablySuppressesBeforeNativeClaim(VillagerDatabase db) {
        setup(db,false);core.inventory.afterHeldSelection=actor->scope[0]=VillagerTreeReplantPolicy.Decision.GROWTH_BLOCKS_USE;
        assertEquals("replant_bill_durably_forbidden",tick().code());assertTrue(steps.denialDurable(intent.task()));
        assertTrue(core.worldActions.submissions.isEmpty());assertEquals(1,core.inventory.count(view.actorId(),seed().value()));
        core.inventory.afterHeldSelection=actor->{ };scope[0]=VillagerTreeReplantPolicy.Decision.ALLOW;tick();assertTrue(core.worldActions.submissions.isEmpty());
    }

}
