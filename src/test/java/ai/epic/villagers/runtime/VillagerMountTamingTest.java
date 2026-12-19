package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;
import ai.epic.core.api.control.*;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.*;
import ai.epic.villagers.storage.*;
import java.time.Instant;
import java.util.*;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(VillagerTestDatabase.class)
final class VillagerMountTamingTest {
    final VillagerCoreApiFixture core=new VillagerCoreApiFixture();
    final VillagerWorldFixture world=new VillagerWorldFixture();
    final VillagerResidentView farmer=VillagerResidentViews.view(world,1,"farmer",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
    final UUID target=UUID.randomUUID(),body=UUID.fromString(farmer.snapshot().providerKey().value());
    final List<UUID> targets=new ArrayList<>(List.of(target));
    boolean foodNeed,interacting;
    VillagerMountTamingTest() {
        core.inventory.carry(farmer.actorId(),"minecraft:bread",4);
        horse(target,"minecraft:horse",false,Optional.empty(),List.of());
    }
    void horse(UUID id,String kind,boolean tamed,Optional<UUID> owner,List<UUID> riders) {
        final var at=VillagerCoreApiFixture.position(8.5,64,.5);
        core.control.horses.put(id,new HorseTamingSnapshot(id,at,kind,true,tamed,owner,0,100,riders,1));
        core.control.leashes.put(id,new EntityLeashSnapshot(id,at,EntityLeashSnapshot.State.UNLEASHED,Optional.empty(),1));
    }
    boolean penned=true;
    VillagerMountTaming coordinator(VillagerDatabase db) {
        final var taming=new VillagerMountTaming(core.control,core.inventory,view->List.copyOf(targets),village->foodNeed,
            actor->{},Logger.getLogger("test"),db,actor->Optional.of(interacting));
        taming.pens(view->penned ? List.of(new VillagerAnimalPenStore.Plan(UUID.randomUUID(),view.villageKey(),world.worldId(),"minecraft:horse",
            new VillagerAnimalPenLayout.Site(5,64,-3),"minecraft:oak_fence","minecraft:oak_fence_gate",true,Optional.empty())) : List.of());
        return taming;
    }

    @Test void noHorseIsTamedBeforeTheVillageHasAClosedHorsePen(VillagerDatabase db) {
        penned=false;final var taming=coordinator(db);tick(taming,1);
        assertTrue(core.control.interactions.isEmpty(),"a holding area first");
        penned=true;tick(taming,1+VillagerHerdWorkCoordinator.IDLE_RETRY_TICKS+100);
        assertEquals(EntityAction.TAME_MOUNT,core.control.interactions.getFirst().action());
    }
    void tick(VillagerMountTaming taming,long tick) { taming.tick(tick,VillagerResidentViews.capture(tick,farmer),true,Set.of(),Set.of(),true); }
    void status(ControlState state,String detail) {
        final var id=core.control.lastInteractionId();
        core.control.interactionStatuses.put(id,new ControlStatus(id,farmer.actorId(),state,detail,Instant.EPOCH));
    }

    @Test void nativeTameCompletionRequiresActualOwnershipAndDismountBeforeFreeingTheFarmer(VillagerDatabase db) {
        final var taming=coordinator(db);tick(taming,1);
        assertEquals(EntityAction.TAME_MOUNT,core.control.interactions.getFirst().action());
        tick(taming,2);assertEquals(Set.of(farmer.actorId()),taming.activeActorIds());
        status(ControlState.COMPLETED,"tamed");horse(target,"minecraft:horse",true,Optional.of(body),List.of(body));
        tick(taming,3);assertEquals(EntityAction.DISMOUNT,core.control.interactions.getLast().action());
        assertEquals(Set.of(farmer.actorId()),taming.activeActorIds());
        status(ControlState.COMPLETED,"dismounted");horse(target,"minecraft:horse",true,Optional.of(body),List.of());
        tick(taming,4);assertTrue(taming.activeActorIds().isEmpty());
    }

    @Test void dutyFoodAlarmBusySleepAndForeignOwnershipNeverBecomeTamingAdmission(VillagerDatabase db) {
        final var taming=coordinator(db);
        foodNeed=true;tick(taming,1);foodNeed=false;
        taming.tick(101,VillagerResidentViews.capture(101,farmer),true,Set.of(farmer.actorId()),Set.of(),true);
        taming.tick(201,VillagerResidentViews.capture(201,farmer),true,Set.of(),Set.of(farmer.villageKey()),true);
        taming.tick(301,VillagerResidentViews.capture(301,VillagerResidentViews.withPhase(farmer,VillagerDailyPhase.SLEEPING,false)),true,Set.of(),Set.of(),true);
        taming.tick(401,VillagerResidentViews.capture(401,VillagerResidentViews.withPhase(farmer,VillagerDailyPhase.ACTIVE,true)),true,Set.of(),Set.of(),true);
        horse(target,"minecraft:horse",false,Optional.of(UUID.randomUUID()),List.of());tick(taming,501);
        horse(target,"minecraft:camel",true,Optional.empty(),List.of());tick(taming,601);
        assertTrue(core.control.interactions.isEmpty(),"camel's tamed=true never means ownership or need to tame");
        horse(target,"minecraft:horse",false,Optional.empty(),List.of());core.inventory.carry(farmer.actorId(),"minecraft:bread",3);tick(taming,701);
        assertTrue(core.control.interactions.isEmpty());
    }

    @Test void nativeCancelPendingKeepsTheAttemptReservedUntilItsRealTerminal(VillagerDatabase db) {
        final var taming=coordinator(db);tick(taming,1);core.control.interactionCancelPending=true;
        assertTrue(taming.preempt(farmer.actorId(),2));tick(taming,3);
        assertFalse(taming.activeActorIds().isEmpty());
        core.control.interactionCancelPending=false;tick(taming,4);
        assertTrue(taming.activeActorIds().isEmpty());assertEquals(1,core.control.interactions.size());
    }

    @Test void lostReplyAndRestartReadTheSavedTargetWithoutRemounting(VillagerDatabase db) throws Exception {
        final var taming=coordinator(db);
        core.control.afterInteractionSubmit=request->{
            assertEquals(target,assertDoesNotThrow(()->new VillagerMountAttempts(db).load()).getFirst().target());
            throw new IllegalStateException("lost response");
        };
        tick(taming,1);assertEquals(1,core.control.interactions.size());
        interacting=true;final var restarted=coordinator(db);tick(restarted,2);
        assertEquals(1,core.control.interactions.size());
        core.control.afterInteractionSubmit=request->{};interacting=false;
        horse(target,"minecraft:horse",true,Optional.of(body),List.of(body));
        tick(restarted,3);assertEquals(2,core.control.interactions.size());assertEquals(EntityAction.DISMOUNT,core.control.interactions.getLast().action());
    }

    @Test void aReplacementCannotAdoptTheOldBodyMountOrDismountOnItsBehalf(VillagerDatabase db) {
        final var taming=coordinator(db);tick(taming,1);status(ControlState.COMPLETED,"tamed");
        horse(target,"minecraft:horse",true,Optional.of(body),List.of(body));
        final var replacement=VillagerResidentViews.view(world,1,"farmer",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
        taming.tick(2,VillagerResidentViews.capture(2,replacement),true,Set.of(),Set.of(),true);
        assertEquals(1,core.control.interactions.size(),"new body's native action cannot stand in for the old body's rider");
    }

    @Test void intentWriteFailureMakesNoPhysicalSubmission(VillagerDatabase db) throws Exception {
        db.write(c->{try(var sql=c.createStatement()){sql.execute("CREATE TRIGGER refuse_mount BEFORE INSERT ON mount_attempts BEGIN SELECT RAISE(FAIL,'injected'); END");}});
        tick(coordinator(db),1);assertTrue(core.control.interactions.isEmpty());assertTrue(new VillagerMountAttempts(db).load().isEmpty());
    }

    @Test void refusedDismountIsNotReportedAsCleanAndHeldCleanupIsNotCancelled(VillagerDatabase db) {
        final var taming=coordinator(db);tick(taming,1);status(ControlState.COMPLETED,"tamed");
        horse(target,"minecraft:horse",true,Optional.of(body),List.of(body));tick(taming,2);
        final int cancelled=core.control.cancelledInteractions.size();taming.preempt(farmer.actorId(),3);
        assertEquals(cancelled,core.control.cancelledInteractions.size(),"hold waits for real dismount rather than cancelling it");
        status(ControlState.FAILED,"dismount_refused");tick(taming,4);
        assertFalse(taming.activeActorIds().isEmpty());assertEquals(2,core.control.interactions.size());
    }

    @Test void twoActuallyOwnedLocalMountsOfTheKindPreventFurtherAcquisition(VillagerDatabase db) {
        for(int i=0;i<2;i++){final var id=UUID.randomUUID();targets.add(id);horse(id,"minecraft:horse",true,Optional.of(body),List.of());}
        tick(coordinator(db),1);assertTrue(core.control.interactions.isEmpty());
    }

    @Test void restartDuringDismountMayOnlyFinishActualRiderCleanupNeverRemount(VillagerDatabase db) {
        final var taming=coordinator(db);tick(taming,1);status(ControlState.COMPLETED,"tamed");
        horse(target,"minecraft:horse",true,Optional.of(body),List.of(body));tick(taming,2);
        assertEquals(EntityAction.DISMOUNT,core.control.interactions.getLast().action());
        core.control.interactionStatuses.clear();
        tick(coordinator(db),3);
        assertEquals(List.of(EntityAction.TAME_MOUNT,EntityAction.DISMOUNT,EntityAction.DISMOUNT),core.control.interactions.stream().map(EntityInteractionRequest::action).toList());
    }
}
