package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.control.ControlState;
import ai.epic.core.api.control.ControlStatus;
import ai.epic.core.api.control.EntityInteractionReceipt;
import ai.epic.core.api.control.EntityLeashSnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.inventory.PickupState;
import ai.epic.core.api.inventory.PickupStatus;
import ai.epic.core.api.world.WorldActionReceipt;
import ai.epic.core.api.world.WorldActionState;
import ai.epic.core.api.world.WorldActionStatus;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Exercises durable stocking transitions with fake Core services and a real test journal. */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerPenStockingRunTest {
    private final VillagerCoreApiFixture core=new VillagerCoreApiFixture();
    private final VillagerWorldFixture world=new VillagerWorldFixture();
    private final UUID body=UUID.randomUUID(),animal=UUID.randomUUID();
    private final VillagerResidentView original=VillagerResidentViews.view(this.world,0,"farmer",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
    private final VillagerResidentView worker=new VillagerResidentView(this.original.resident(),
        VillagerCoreApiFixture.snapshot(this.original.actorId(),this.original.resident().owner().ownerKey(),VillagerCoreApiFixture.position(0.5,64,0.5),true,this.body),
        this.world.world(),this.original.position(),this.original.phase(),false,this.original.villageKey(),this.original.villageCenter());
    private final Instant now=Instant.parse("2026-11-17T03:00:00Z");
    private VillagerDatabase database;
    private VillagerAnimalPenStore.Plan pen;
    private VillagerPenStockingStore store;
    private VillagerPenStockingRun run;
    private boolean open;

    @BeforeEach void prepare(final VillagerDatabase database) throws IOException {
        this.database=database;
        this.pen=new VillagerAnimalPenStore.Plan(UUID.randomUUID(),"village-a",this.world.worldId(),"minecraft:sheep",
            new VillagerAnimalPenLayout.Site(10,64,10),"minecraft:oak_fence","minecraft:oak_fence_gate",true,Optional.empty());
        new VillagerAnimalPenStore(database).save(this.pen);
        this.store=new VillagerPenStockingStore(database);
        final var session=new VillagerPenStockingStore.Session(this.pen.id(),this.pen.world(),this.pen.village(),this.worker.actorId().value(),
            this.worker.resident().identityId(),this.animal,VillagerPenStockingStore.Stage.ATTACH,Optional.empty(),false,this.now.toEpochMilli());
        this.store.insert(session);
        this.run=this.runner(session,this.core.api());
        this.core.inventory.carry(this.worker.actorId(),"minecraft:lead",1);
        this.leash(EntityLeashSnapshot.State.UNLEASHED,false);
    }
    private VillagerPenStockingRun runner(final VillagerPenStockingStore.Session session,final ai.epic.core.api.EpicAiCoreApi api) {
        return new VillagerPenStockingRun(session,this.store,api.control(),api.navigation(),api.worldActions(),api.inventory(),
            (world,x,y,z)->Optional.of("minecraft:oak_fence_gate[open="+this.open+"]"),Logger.getLogger("test"));
    }
    private void tick() { this.run.advance(this.pen,this.worker,true,this.now); }
    private void leash(final EntityLeashSnapshot.State state,final boolean inside) {
        this.core.control.leashes.put(this.animal,new EntityLeashSnapshot(this.animal,VillagerCoreApiFixture.position(inside ? 13.5 : 0.5,64,inside ? 14.5 : 0.5),
            state,state==EntityLeashSnapshot.State.ATTACHED ? Optional.of(this.body) : Optional.empty(),20L));
    }
    private void interaction(final String effect) {
        final var id=this.core.control.lastInteractionId();
        final var request=this.core.control.interactions.getLast();
        this.core.control.interactionStatuses.put(id,new ControlStatus(id,this.worker.actorId(),ControlState.COMPLETED,effect,this.now));
        this.core.control.interactionReceipts.put(id,new EntityInteractionReceipt(id,this.worker.actorId(),request.action(),request.target(),effect,2L,this.now));
    }
    private void gate(final boolean open) {
        this.open=open;
        final var request=this.core.worldActions.last();
        this.core.worldActions.statuses.put(request.requestId(),new WorldActionStatus(request.requestId(),this.worker.actorId(),WorldActionState.COMPLETED,1.0,"committed",this.now));
        this.core.worldActions.receipts.put(request.requestId(),new WorldActionReceipt(request.requestId(),this.worker.actorId(),request.kind(),request.target(),
            this.pen.gate(),this.pen.gate(),Map.of(),this.worker.actorId().value().toString(),this.now));
    }

    @Test
    void aDefiniteReachFailureRetriesOnlyTheSameDetachedSheep() throws IOException {
        this.tick();
        final var first = this.core.control.lastInteractionId();
        this.core.control.interactionStatuses.put(first, new ControlStatus(first, this.worker.actorId(),
            ControlState.FAILED, "target_out_of_reach", this.now));
        this.tick();
        assertEquals(2, this.core.control.interactions.size());
        assertEquals(Optional.of(this.animal), this.core.control.interactions.getLast().target());
        assertEquals(this.core.control.interactions.getFirst(), this.core.control.interactions.getLast());
        assertTrue(this.store.load().contains(this.run.state()));
        assertEquals(this.now.toEpochMilli(), this.run.state().startedMillis());

        final var retry = this.core.control.lastInteractionId();
        this.core.control.leashes.put(this.animal, new EntityLeashSnapshot(this.animal,
            VillagerCoreApiFixture.position(0.5, 64, 0.5), EntityLeashSnapshot.State.ATTACHED,
            Optional.of(UUID.randomUUID()), 21L));
        this.core.control.interactionStatuses.put(retry, new ControlStatus(retry, this.worker.actorId(),
            ControlState.FAILED, "target_out_of_reach", this.now));
        this.tick();
        assertEquals(2, this.core.control.interactions.size(), "a foreign leash never admits another attempt");
    }

    @Test void eachWideGateHasItsOwnPersistedTargetBeforeTheAnimalIsLedThrough() throws IOException {
        this.store.delete(this.run.state()); // The setup's original detached/closed test intent owns no physical work.
        this.pen=new VillagerAnimalPenStore.Plan(UUID.randomUUID(),"village-a",this.world.worldId(),"minecraft:camel",
            new VillagerAnimalPenLayout.Site(20,64,20),"minecraft:oak_fence","minecraft:oak_fence_gate",true,Optional.empty());
        new VillagerAnimalPenStore(this.database).save(this.pen);
        final var state=new VillagerPenStockingStore.Session(this.pen.id(),this.pen.world(),this.pen.village(),this.worker.actorId().value(),
            this.worker.resident().identityId(),this.animal,VillagerPenStockingStore.Stage.OPEN_GATE,Optional.empty(),false,this.now.toEpochMilli());
        this.store.insert(state);this.leash(EntityLeashSnapshot.State.ATTACHED,false);
        final boolean[] gates={false,false};
        this.run=new VillagerPenStockingRun(state,this.store,this.core.control,this.core.navigation,this.core.worldActions,this.core.inventory,
            (world,x,y,z)->Optional.of("minecraft:oak_fence_gate[open="+gates[x==24 ? 1 : 0]+"]"),Logger.getLogger("test"));
        this.tick();assertEquals(23.5,this.core.worldActions.last().target().x());
        gates[0]=true;this.gate(true);this.tick();
        assertEquals(24.5,this.core.worldActions.last().target().x());
        assertEquals(VillagerPenStockingStore.Family.WORLD_SECOND_GATE,this.run.state().pending().orElseThrow().family());
        assertTrue(this.store.load().contains(this.run.state()),"east gate intent is durable before any subsequent route");
        assertTrue(this.core.navigation.requestsFor(this.worker.actorId()).isEmpty());
        gates[1]=true;this.gate(true);this.tick();this.tick();
        assertFalse(this.core.navigation.requestsFor(this.worker.actorId()).isEmpty(),"both gates actually open before approach");
    }

    @Test void oneClosedGateCannotEndCleanupWhileTheOtherGateRemainsOpen() throws IOException {
        this.store.delete(this.run.state());
        this.pen=new VillagerAnimalPenStore.Plan(UUID.randomUUID(),"village-a",this.world.worldId(),"minecraft:horse",
            new VillagerAnimalPenLayout.Site(20,64,20),"minecraft:oak_fence","minecraft:oak_fence_gate",true,Optional.empty());
        new VillagerAnimalPenStore(this.database).save(this.pen);
        final var state=new VillagerPenStockingStore.Session(this.pen.id(),this.pen.world(),this.pen.village(),this.worker.actorId().value(),
            this.worker.resident().identityId(),this.animal,VillagerPenStockingStore.Stage.CLOSE_GATE,Optional.empty(),true,this.now.toEpochMilli());
        this.store.insert(state);final boolean[] gates={false,true};
        this.run=new VillagerPenStockingRun(state,this.store,this.core.control,this.core.navigation,this.core.worldActions,this.core.inventory,
            (world,x,y,z)->Optional.of("minecraft:oak_fence_gate[open="+gates[x==24 ? 1 : 0]+"]"),Logger.getLogger("test"));
        this.tick();assertFalse(this.run.finished());assertEquals(24.5,this.core.worldActions.last().target().x());
        assertFalse(this.core.worldActions.last().desiredState().orElseThrow());
        gates[1]=false;this.gate(false);this.tick();assertTrue(this.run.finished());
    }

    @Test
    void stockingKeyCannotInheritAnUnconfirmedCarriedPermissionFromAnotherTask() {
        this.tick();this.leash(EntityLeashSnapshot.State.ATTACHED,false);this.interaction("leashed");
        this.tick();this.gate(true);
        var actor=this.worker.actorId();
        var oldGrant=new ai.epic.core.api.navigation.VehicleTravelGrant(VillagerBoatTravel.BOATS.kinds(),
            Optional.of(new ai.epic.core.api.navigation.CarriedBoatPermission("other-go-to",this.now.plusSeconds(60))));
        this.core.navigation.vehicleGrants.put(actor,oldGrant);
        this.core.navigation.vehicleGrantAnswers.put(actor,ai.epic.core.api.ApiResult.failure(ai.epic.core.api.ApiOutcome.UNAVAILABLE,"grant_unknown","unknown"));
        this.tick();
        assertEquals("carried_permission_withdrawal_unconfirmed",this.run.reason());
        assertTrue(this.core.navigation.submissions.isEmpty());assertTrue(this.run.state().pending().isEmpty());
        assertEquals(oldGrant,this.core.navigation.vehicleGrants.get(actor),"refused replacement does not prove revocation");
        this.core.navigation.vehicleGrantAnswers.clear();this.tick();
        assertEquals(VillagerBoatTravel.BOATS,this.core.navigation.vehicleGrants.get(actor));
        assertEquals(1,this.core.navigation.submissions.size());
        assertTrue(this.core.navigation.submissions.getFirst().submissionKey().orElseThrow().value().startsWith("pen-stock/"));
    }

    @Test
    void leavesNativeStoppingMarginWithoutRelaxingActualInside() {
        final var pending=new VillagerPenStockingStore.Pending(VillagerPenStockingStore.Family.NAVIGATION,UUID.randomUUID(),Optional.empty(),this.now.toEpochMilli());
        final var state=this.run.state().progress(VillagerPenStockingStore.Stage.ENTER,Optional.of(pending),false);
        final var request=VillagerPenStockingRequests.enter(state,this.pen,this.worker);
        // the test server sheep stopped1.244098 blocks past the gate,0.255902 short of strictinside1.5.
        final var observedShort=VillagerCoreApiFixture.position(this.pen.site().minX()+3.5,64,this.pen.site().minZ()+1.244098412098);
        assertFalse(VillagerPenStockingTruth.inside(this.pen,observedShort),"observed native shortfall stays outside");
        assertTrue(VillagerPenStockingTruth.inside(this.pen,request.target()),"new goal stays inside actual pen");
        assertTrue(request.target().z()>=this.pen.site().minZ()+5.0,"far interior leaves native two-block standoff plus path-node/arrival margin");
        assertTrue(request.target().z()<=this.pen.site().minZ()+5.5,"never move beyond safe interior/far fence");
        assertEquals(this.pen.site().minX()+3.5,request.target().x(),0.0001);
    }

    @Test
    void gateAuthorizationUsesActualIsolatedOwnerWithoutPopulationBed() {
        final var owner=new ai.epic.core.api.actor.OwnerKey("epicai-villagers","pen-proof/"+UUID.randomUUID());
        assertTrue(ai.epic.villagers.subject.VillageBedOwnerKey.parse(owner).isEmpty());
        final var snapshot=VillagerCoreApiFixture.snapshot(this.worker.actorId(),owner,
            this.worker.snapshot().position().orElseThrow(),true,this.body);
        final var fixture=new VillagerResidentView(this.worker.resident(),snapshot,this.worker.world(),this.worker.position(),
            this.worker.phase(),false,this.worker.villageKey(),this.worker.villageCenter());
        final var pending=new VillagerPenStockingStore.Pending(VillagerPenStockingStore.Family.WORLD,UUID.randomUUID(),Optional.empty(),this.now.toEpochMilli());
        final var state=this.run.state().progress(VillagerPenStockingStore.Stage.OPEN_GATE,Optional.of(pending),false);
        final var request=VillagerPenStockingRequests.gate(state,this.pen,fixture,true,this.now);
        assertEquals(owner,request.authorization().ownerKey());
        assertNotEquals(fixture.resident().owner().ownerKey(),owner,"fixture owns no population slot");
    }

    @Test
    void farmerArrivalDoesNotReleaseAnOutsideAnimalAndNativeDropNeverRefundsInventory() throws IOException {
        this.tick();
        assertEquals(1,this.core.control.interactions.size());
        assertEquals(this.run.state(),this.store.load().getFirst(),"Core id persisted before progress");
        this.core.inventory.carry(this.worker.actorId(),"minecraft:lead",0);
        this.leash(EntityLeashSnapshot.State.ATTACHED,false); this.interaction("leashed");
        this.tick(); // actual attach -> opening gate
        assertTrue(this.core.worldActions.last().desiredState().orElseThrow());
        this.gate(true); this.tick();
        final var approach = this.core.navigation.requestsFor(this.worker.actorId()).getLast();
        assertEquals(this.pen.site().minZ() - 3.5, this.core.navigation.requests.get(approach).target().z());
        this.core.navigation.arrive(approach); this.tick();
        assertEquals("waiting_for_native_animal_at_gate_exterior", this.run.reason());
        final var lateral = new ai.epic.core.api.WorldPosition(this.pen.world(), "minecraft:overworld",
            this.pen.site().minX() + 5.9, this.pen.site().feetY(), this.pen.site().minZ() - 2.5, 0, 0);
        this.core.control.leashes.put(this.animal,
            new EntityLeashSnapshot(this.animal, lateral, EntityLeashSnapshot.State.ATTACHED, Optional.of(this.body), 81L));
        this.tick(); this.tick();
        final var correction = this.core.navigation.requestsFor(this.worker.actorId()).getLast();
        assertNotEquals(approach, correction);
        assertEquals(this.pen.site().minX() + 0.5, this.core.navigation.requests.get(correction).target().x());
        assertEquals(this.run.state(), this.store.load().getFirst(), "correction request belongs to the saved intent");
        this.core.navigation.arrive(correction); this.tick();
        assertEquals(correction, this.core.navigation.requestsFor(this.worker.actorId()).getLast(),
            "the farmer must wait at the correction stance for the original animal");
        final var outside = new ai.epic.core.api.WorldPosition(this.pen.world(), "minecraft:overworld",
            this.pen.site().minX() + 3.5, this.pen.site().feetY(), this.pen.site().minZ() - 2.5, 0, 0);
        this.core.control.leashes.put(this.animal,
            new EntityLeashSnapshot(this.animal, outside, EntityLeashSnapshot.State.ATTACHED, Optional.of(this.body), 82L));
        this.tick(); this.tick();
        final var route=this.core.navigation.requestsFor(this.worker.actorId()).getLast();
        assertNotEquals(approach, route);
        this.core.navigation.arrive(route); this.tick();
        assertEquals("owner_arrived_animal_not_inside",this.run.reason());
        assertEquals(1,this.core.control.interactions.size(),"no release just because farmer arrived");
        this.leash(EntityLeashSnapshot.State.ATTACHED,true); this.tick(); this.tick();
        assertFalse(this.core.worldActions.last().desiredState().orElseThrow());
        assertEquals(1,this.core.control.interactions.size(),"hold the sheep until the original gate is closed");
        this.gate(false); this.tick();
        assertEquals(ai.epic.core.api.control.EntityAction.RELEASE_LEAD,this.core.control.interactions.getLast().action());
        this.leash(EntityLeashSnapshot.State.UNLEASHED,true); this.interaction("unleashed_without_drop"); this.tick();
        assertTrue(this.run.finished()); assertTrue(this.store.load().isEmpty());
        assertEquals(0,this.core.inventory.count(this.worker.actorId(),"minecraft:lead"),"even native no-drop outcome never becomes a refund");
    }

    @Test
    void unknownPendingAcrossRestartDoesNotAttachAgainOrHoldAFreeBody() throws IOException {
        this.tick(); this.core.control.interactionStatuses.clear();
        this.run=this.runner(this.store.load().getFirst(),this.core.api());
        this.tick(); this.tick();
        assertEquals("interaction_status_unknown",this.run.reason());
        assertFalse(this.run.active());
        assertEquals(1,this.core.control.interactions.size());
    }

    @Test
    void forgottenAttachAdvancesOnlyWhenTheOriginalFarmerHoldsTheAnimal() throws IOException {
        this.tick();
        this.core.control.interactionStatuses.clear();
        final var pending=this.store.load().getFirst();
        this.run=this.runner(pending,this.core.api());
        var at=this.core.control.leashes.get(this.animal).position();
        this.core.control.leashes.put(this.animal,new EntityLeashSnapshot(this.animal,at,
            EntityLeashSnapshot.State.ATTACHED,Optional.of(UUID.randomUUID()),20L));
        this.tick();
        assertEquals(pending,this.run.state());
        assertTrue(this.core.worldActions.submissions.isEmpty());

        this.leash(EntityLeashSnapshot.State.ATTACHED,false);
        this.tick();
        assertEquals(VillagerPenStockingStore.Stage.OPEN_GATE,this.run.state().stage());
        assertTrue(this.core.worldActions.last().desiredState().orElseThrow());
        assertEquals(1,this.core.control.interactions.size());
    }

    @Test
    void forgottenEntryWaitsForBothOriginalPartiesToBeInside() throws IOException {
        final var initial=this.run.state();
        final var pending=new VillagerPenStockingStore.Pending(VillagerPenStockingStore.Family.NAVIGATION,
            UUID.randomUUID(),Optional.of(UUID.randomUUID()),this.now.toEpochMilli());
        final var saved=initial.progress(VillagerPenStockingStore.Stage.ENTER,Optional.of(pending),false);
        this.store.save(initial,saved);
        this.run=this.runner(this.store.load().getFirst(),this.core.api());
        this.open=true;
        this.leash(EntityLeashSnapshot.State.ATTACHED,true);
        this.tick();
        assertEquals(saved,this.run.state());

        final var inside=new VillagerResidentView(this.worker.resident(),this.worker.snapshot(),this.worker.world(),
            new org.bukkit.Location(this.worker.world(),13.5,64,14.5),this.worker.phase(),false,
            this.worker.villageKey(),this.worker.villageCenter());
        this.leash(EntityLeashSnapshot.State.ATTACHED,false);
        this.run.advance(this.pen,inside,true,this.now);
        assertEquals(saved,this.run.state());

        this.leash(EntityLeashSnapshot.State.ATTACHED,true);
        this.run.advance(this.pen,inside,true,this.now);
        assertEquals(VillagerPenStockingStore.Stage.RELEASE,this.run.state().stage());
        assertTrue(this.run.state().pending().isEmpty());
        assertTrue(this.core.navigation.requestsFor(this.worker.actorId()).isEmpty());
    }

    @Test
    void reachFailureKeepsTheOriginalReleasedLeadAndClearsOnlyTheFailedRequest() throws IOException {
        final var lead=UUID.randomUUID();
        final var request=new PickupRequestId(UUID.randomUUID());
        final var initial=this.run.state();
        final var pending=new VillagerPenStockingStore.Pending(VillagerPenStockingStore.Family.PICKUP,
            UUID.randomUUID(),Optional.of(request.value()),this.now.toEpochMilli());
        final var saved=initial.progress(VillagerPenStockingStore.Stage.CLOSE_GATE,Optional.of(pending),false)
            .withReleasedLead(Optional.of(lead));
        this.store.save(initial,saved);
        this.run=this.runner(this.store.load().getFirst(),this.core.api());
        this.core.inventory.pickupDiagnostics.put(request,new PickupStatus(request,this.worker.actorId(),
            PickupState.FAILED,Optional.of(lead),0,"item_out_of_reach",this.now));

        this.tick();

        final var retained=this.store.load().getFirst();
        assertEquals(Optional.of(lead),retained.releasedLead());
        assertTrue(retained.pending().isEmpty());
        assertEquals(saved.startedMillis(),retained.startedMillis());
        assertEquals("retry_original_released_lead",this.run.reason());
        assertTrue(this.core.inventory.pickups.isEmpty());
    }

    @Test
    void forgottenReleaseSettlesOnlyAfterTheOriginalAnimalIsDetached() throws IOException {
        final var initial=this.run.state();
        final var pending=new VillagerPenStockingStore.Pending(VillagerPenStockingStore.Family.CONTROL,
            UUID.randomUUID(),Optional.of(UUID.randomUUID()),this.now.toEpochMilli());
        final var saved=initial.progress(VillagerPenStockingStore.Stage.RELEASE,Optional.of(pending),false);
        this.store.save(initial,saved);
        this.run=this.runner(this.store.load().getFirst(),this.core.api());
        this.leash(EntityLeashSnapshot.State.ATTACHED,true);
        this.tick();
        assertEquals(saved,this.run.state());
        assertFalse(this.run.finished());

        this.leash(EntityLeashSnapshot.State.UNLEASHED,true);
        this.open=true;
        this.tick();
        assertFalse(this.core.worldActions.last().desiredState().orElseThrow());
        assertTrue(this.run.state().releasedLead().isEmpty());
        assertTrue(this.core.control.interactions.isEmpty());
        assertEquals(1,this.core.inventory.count(this.worker.actorId(),"minecraft:lead"));
        this.gate(false);
        this.tick();
        assertTrue(this.run.finished());
        assertTrue(this.store.load().isEmpty());
    }

    @Test
    void metadataFailureAfterAcceptanceRetriesOnlyTheKnownId(final VillagerDatabase database) throws IOException {
        database.write(connection->{try(var sql=connection.createStatement()) {
            sql.execute("CREATE TRIGGER fail_accepted BEFORE UPDATE ON pen_stocking WHEN NEW.pending_family='CONTROL' AND OLD.pending_request='' AND NEW.pending_request<>'' BEGIN SELECT RAISE(ABORT,'fixture'); END");
        }});
        this.tick(); this.tick();
        assertEquals(1,this.core.control.interactions.size());
        assertTrue(this.run.state().pending().orElseThrow().request().isPresent(),"accepted id retained in memory");
        assertTrue(this.store.load().getFirst().pending().orElseThrow().request().isEmpty(),"durable unknown is not failure proof");
        database.write(connection->{try(var sql=connection.createStatement()) { sql.execute("DROP TRIGGER fail_accepted"); }});
        this.tick();
        assertEquals(this.run.state(),this.store.load().getFirst());
        assertEquals(1,this.core.control.interactions.size());
    }

    @Test
    void metadataFailureBeforeSubmissionNeverStartsThePhysicalStep(final VillagerDatabase database) throws IOException {
        database.write(connection->{try(var sql=connection.createStatement()) {
            sql.execute("CREATE TRIGGER fail_intent BEFORE UPDATE ON pen_stocking WHEN NEW.pending_intent<>'' BEGIN SELECT RAISE(ABORT,'fixture'); END");
        }});
        this.tick(); this.tick(); assertTrue(this.core.control.interactions.isEmpty());
        database.write(connection->{try(var sql=connection.createStatement()) { sql.execute("DROP TRIGGER fail_intent"); }});
        this.tick(); assertTrue(this.core.control.interactions.isEmpty(),"first successful retry is metadata cleanup only");
        this.tick(); assertEquals(1,this.core.control.interactions.size());
    }

    @Test
    void aLeadOwedToAPlayerIsNeverUsedForStocking() throws IOException {
        final var obligations=new VillagerObligations(new VillagerObligationStore(null),()->100L,Logger.getLogger("test"));
        final var incoming=new ai.epic.core.api.trade.ExchangeRequestId(UUID.randomUUID());
        obligations.receiving(incoming,VillagerRequestId.random(),this.worker.resident().identityId(),UUID.randomUUID(),
            List.of(new VillagerObligations.Line(new ItemKey("minecraft:lead"),1,VillagerObligationStore.Purpose.LOAD)));
        obligations.settled(incoming,VillagerObligations.Settled.MOVED,identity->Optional.of(Map.of(new ItemKey("minecraft:lead"),1)));
        final var filtered=new VillagerObligationReads(obligations).coreApi(this.core.api(),actor->Optional.of(this.worker.resident().identityId()));
        this.run=this.runner(this.store.load().getFirst(),filtered); this.tick();
        assertEquals("real_unreserved_lead_unavailable",this.run.reason());
        assertTrue(this.core.control.interactions.isEmpty());
        assertEquals(1,this.core.inventory.count(this.worker.actorId(),"minecraft:lead"));
    }
    @Test
    void completedButMismatchedReceiptNeverAdvancesOrReleasesAnotherAnimal() {
        this.tick();
        this.interaction("leashed");
        final var id=this.core.control.lastInteractionId();
        final var receipt=this.core.control.interactionReceipts.get(id);
        this.core.control.interactionReceipts.put(id,new EntityInteractionReceipt(id,receipt.actorId(),receipt.action(),Optional.of(UUID.randomUUID()),
            receipt.effect(),receipt.inventoryCheckpoint(),receipt.completedAt()));
        this.leash(EntityLeashSnapshot.State.ATTACHED,false); this.tick();
        assertEquals("interaction_receipt_unknown_or_mismatched",this.run.reason());
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertEquals(1,this.core.control.interactions.size());
        assertFalse(this.run.active());
    }

    @Test
    void aForeignHolderIsNeverReleasedAndNoOwnedLeashIsNotCalledAnItemRefund() throws IOException {
        this.core.control.leashes.put(this.animal,new EntityLeashSnapshot(this.animal,VillagerCoreApiFixture.position(13.5,64,14.5),
            EntityLeashSnapshot.State.ATTACHED,Optional.of(UUID.randomUUID()),20L));
        this.tick();
        assertTrue(this.run.finished());
        assertEquals("stopped_no_owned_leash_gate_closed",this.run.reason());
        assertTrue(this.core.control.interactions.isEmpty());
        assertTrue(this.store.load().isEmpty());
        assertEquals(1,this.core.inventory.count(this.worker.actorId(),"minecraft:lead"));
    }

    @Test
    void opensTheGateBeforeAttachingAnOutsideSheepWhenFarmerIsInside() throws IOException {
        final var inside = new VillagerResidentView(this.worker.resident(), this.worker.snapshot(), this.worker.world(),
            new org.bukkit.Location(this.worker.world(), 13.5, 64, 14.5), this.worker.phase(), false,
            this.worker.villageKey(), this.worker.villageCenter());
        this.run.advance(this.pen, inside, true, this.now);
        assertTrue(this.core.control.interactions.isEmpty());
        assertEquals(VillagerPenStockingStore.Family.WORLD,
            this.store.load().getFirst().pending().orElseThrow().family());
        this.gate(true);
        this.run.advance(this.pen, inside, true, this.now);
        assertEquals(1, this.core.control.interactions.size());
        assertEquals(VillagerPenStockingStore.Stage.ATTACH, this.run.state().stage());
        assertEquals(VillagerPenStockingStore.Family.CONTROL,
            this.store.load().getFirst().pending().orElseThrow().family());
    }

    @Test
    void movesTheWorkerOutOfTheGateBeforeClosingIt() throws IOException {
        final var original = this.run.state();
        final var closing = original.progress(VillagerPenStockingStore.Stage.CLOSE_GATE, Optional.empty(), true);
        this.store.save(original, closing);
        this.run = this.runner(closing, this.core.api());
        this.open = true;
        final var gate = this.pen.gates().getFirst();
        final var inGate = new VillagerResidentView(this.worker.resident(), this.worker.snapshot(), this.worker.world(),
            new org.bukkit.Location(this.worker.world(), gate.x() + .5, gate.y(), gate.z() + .5),
            this.worker.phase(), false, this.worker.villageKey(), this.worker.villageCenter());
        this.run.advance(this.pen, inGate, true, this.now);
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertEquals(VillagerPenStockingStore.Family.NAVIGATION,
            this.store.load().getFirst().pending().orElseThrow().family());
        this.core.navigation.arrive(this.core.navigation.requestsFor(this.worker.actorId()).getLast());
        this.tick();
        assertEquals(1, this.core.worldActions.submissions.size());
        this.gate(false);
        this.tick();
        assertTrue(this.run.finished());
    }

    @Test
    void sustainedOutsideWaitEmitsOneJoinedSampleAtSixtyTicks() throws IOException {
        final var initial = this.run.state();
        final var waiting = initial.progress(VillagerPenStockingStore.Stage.WAIT_FOR_ANIMAL, Optional.empty(), false);
        this.store.save(initial, waiting);
        final var messages = new java.util.ArrayList<String>();
        final Logger diagnostics = Logger.getAnonymousLogger();
        diagnostics.setUseParentHandlers(false);
        diagnostics.addHandler(new Handler() {
            @Override public void publish(final LogRecord record) { messages.add(record.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        });
        final var api = this.core.api();
        this.run = new VillagerPenStockingRun(waiting, this.store, api.control(), api.navigation(),
            api.worldActions(), api.inventory(), (world, x, y, z) -> Optional.of("minecraft:oak_fence_gate[open=true]"),
            diagnostics);
        this.leash(EntityLeashSnapshot.State.ATTACHED, false);
        final var original = this.core.control.leashes.get(this.animal);
        for (long tick : new long[] {20, 79, 80, 140}) {
            this.core.control.leashes.put(this.animal, new EntityLeashSnapshot(this.animal, original.position(),
                original.state(), original.holder(), tick));
            this.tick();
            assertEquals(tick < 80 ? 0 : 1, messages.size());
        }
        assertTrue(messages.getFirst().contains("arrival={tick=20"));
        assertTrue(messages.getFirst().contains("delayed={tick=80"));
        assertTrue(messages.getFirst().contains("nativeMob=unavailable"));
        assertTrue(this.core.control.interactions.isEmpty());
        assertTrue(this.core.navigation.submissions.isEmpty());
        assertEquals(waiting, this.store.load().getFirst());
    }

    @Test
    void stoppedStockingRetainsTheExactReleasedLeadWhileTheFarmerIsBusy() throws IOException {
        final var initial = this.run.state();
        final var releasing = initial.progress(VillagerPenStockingStore.Stage.RELEASE, Optional.empty(), true);
        this.store.save(initial, releasing);
        this.run = this.runner(releasing, this.core.api());
        this.leash(EntityLeashSnapshot.State.ATTACHED, false);
        this.tick();
        final var request = this.core.control.lastInteractionId();
        final var lead = UUID.randomUUID();
        this.interaction("unleashed_drop_requested");
        final var receipt = this.core.control.interactionReceipts.get(request);
        this.core.control.interactionReceipts.put(request, new EntityInteractionReceipt(request, receipt.actorId(),
            receipt.action(), receipt.target(), receipt.effect(), receipt.inventoryCheckpoint(), this.now, Optional.of(lead)));
        this.leash(EntityLeashSnapshot.State.UNLEASHED, false);

        this.run.advance(this.pen, this.worker, false, this.now);
        this.run = this.runner(this.store.load().getFirst(), this.core.api());
        this.run.advance(this.pen, this.worker, false, this.now);

        final var saved = this.store.load().getFirst();
        assertEquals(Optional.of(lead), saved.releasedLead());
        assertEquals(VillagerPenStockingStore.Stage.CLOSE_GATE, saved.stage());
        assertTrue(saved.stopping());
        assertFalse(this.run.active());
        assertFalse(this.run.finished());
        assertTrue(this.core.inventory.pickups.isEmpty());
        assertEquals("lead_pickup_waits_for_free_worker", this.run.reason());
    }

    @Test
    void stoppingDoesNotCancelTheReleaseOrGateCloseItStarts() throws IOException {
        final var original = this.run.state();
        final var waiting = original.progress(VillagerPenStockingStore.Stage.WAIT_FOR_ANIMAL, Optional.empty(), false);
        this.store.save(original, waiting);
        this.run = this.runner(waiting, this.core.api());
        this.open = true;
        this.leash(EntityLeashSnapshot.State.ATTACHED, false);
        this.run.stop();
        this.tick();
        final var release = this.core.control.lastInteractionId();
        this.run.stop();
        this.tick();
        assertFalse(this.core.control.cancelledInteractions.contains(release));

        this.interaction("unleashed_drop_requested");
        this.leash(EntityLeashSnapshot.State.UNLEASHED, false);
        this.tick();
        final var closing = this.core.worldActions.last().requestId();
        this.run.stop();
        this.tick();
        assertEquals(closing, this.core.worldActions.last().requestId());
        assertEquals(VillagerPenStockingStore.Stage.CLOSE_GATE, this.run.state().stage());
        this.gate(false);
        this.tick();
        assertTrue(this.run.finished());
        assertTrue(this.store.load().isEmpty());
    }

    @Test
    void preemptionCancelsAnUncommittedAttachWithoutRefundOrReplacementAction() throws IOException {
        this.tick();
        final var pending=this.core.control.lastInteractionId();
        this.run.stop();
        assertTrue(this.core.control.cancelledInteractions.contains(pending));
        this.run.advance(this.pen,this.worker,false,this.now);
        assertTrue(this.run.finished());
        assertTrue(this.store.load().isEmpty());
        assertEquals(1,this.core.control.interactions.size());
        assertEquals(1,this.core.inventory.count(this.worker.actorId(),"minecraft:lead"),"unchanged original item, not a refund");
    }

}
