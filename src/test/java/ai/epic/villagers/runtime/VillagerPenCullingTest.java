package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class VillagerPenCullingTest {
    final VillagerCoreApiFixture core=new VillagerCoreApiFixture();
    final VillagerWorldFixture world=new VillagerWorldFixture();
    final VillagerResidentView farmer=VillagerResidentViews.view(world,10,"farmer",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
    final List<VillagerPenCulling.Animal> animals=new ArrayList<>();
    final Set<UUID> closed=new HashSet<>();
    VillagerAnimalPenStore.Plan pen=pen("minecraft:chicken");
    final VillagerPenCulling culling=new VillagerPenCulling(core.control,view->closed.contains(pen.id())?List.of(pen):List.of());
    {core.control.reportEngagements=true;closed.add(pen.id());culling.animals((w,p)->List.copyOf(animals));}
    VillagerAnimalPenStore.Plan pen(String kind){return new VillagerAnimalPenStore.Plan(UUID.randomUUID(),farmer.villageKey(),world.worldId(),kind,
        new VillagerAnimalPenLayout.Site(0,64,0),"minecraft:oak_fence","minecraft:oak_fence_gate",true,Optional.empty());}
    UUID animal(int id,boolean adult,boolean pet){var uuid=new UUID(0,id);animals.add(new VillagerPenCulling.Animal(uuid,adult,pet,3.5,64,3.5));return uuid;}
    int tick(long tick){return culling.tick(tick,VillagerResidentViews.capture(tick,farmer),true,Set.of(),Set.of(),Set.of(),true);}
    @Test void routineHealthyFarmerCullsOnlySurplusAdultsAndInventsNoGoods(){
        var first=animal(1,true,false);var second=animal(2,true,false);var surplus=animal(3,true,false);animal(4,false,false);animal(5,true,true);
        assertEquals(1,tick(1));assertEquals(surplus,core.control.engagements.get(farmer.actorId()));
        assertNotEquals(first,surplus);assertNotEquals(second,surplus);assertEquals(Set.of(farmer.actorId()),culling.actors());
        assertTrue(core.inventory.pickups.isEmpty());assertTrue(core.inventory.transfers.isEmpty());assertTrue(core.inventory.crafts.isEmpty());
        animals.removeIf(a->a.id().equals(surplus));core.control.engagements.clear();tick(2);
        assertTrue(culling.actors().isEmpty());assertEquals(0,tick(500));assertTrue(core.inventory.snapshot(farmer.actorId()).value().orElseThrow().aggregateCounts().isEmpty());
    }
    @Test void allFourFarmSpeciesUseTheSameTwoAdultRuleButMountsNeverBecomeMeat(){
        animal(1,true,false);animal(2,true,false);animal(3,true,false);
        for(var kind:List.of("minecraft:chicken","minecraft:cow","minecraft:sheep","minecraft:pig")){
            pen=pen(kind);closed.add(pen.id());assertEquals(1,tick(100));culling.preempt(farmer.actorId());assertTrue(culling.actors().isEmpty());
        }
        pen=pen("minecraft:horse");closed.add(pen.id());assertEquals(0,tick(300));
        pen=pen("minecraft:camel");closed.add(pen.id());assertEquals(0,tick(400));
    }
    @Test void noWildOrForeignOpenPenCullingAndBabiesPetsDoNotReplaceBreeders(){
        animal(1,true,false);animal(2,true,false);animal(3,false,false);animal(4,true,true);assertEquals(0,tick(1));
        animal(5,true,false);closed.clear();assertEquals(0,tick(2));
        pen=new VillagerAnimalPenStore.Plan(UUID.randomUUID(),"foreign",world.worldId(),"minecraft:chicken",pen.site(),pen.fence(),pen.gate(),true,Optional.empty());
        closed.add(pen.id());assertEquals(0,tick(3));assertTrue(core.control.engagements.isEmpty());
    }
    @Test void currentPenLossPetChangeOrBreederLossStopsTheExactFight(){
        animal(1,true,false);animal(2,true,false);var target=animal(3,true,false);assertEquals(1,tick(1));
        animals.removeIf(a->a.id().equals(new UUID(0,1)));tick(2);
        assertTrue(core.control.disengaged.contains(farmer.actorId()));assertTrue(culling.actors().isEmpty());assertTrue(core.control.engagements.isEmpty());
        animal(4,true,false);assertEquals(1,tick(300));closed.clear();tick(301);assertTrue(culling.actors().isEmpty());
        assertNotNull(target);
    }
    @Test void reservedBreedingAnimalBusyDutySleepAndPolicyVetoStand(){
        animal(1,true,false);animal(2,true,false);var target=animal(3,true,false);
        assertEquals(0,culling.tick(1,VillagerResidentViews.capture(1,farmer),true,Set.of(),Set.of(),Set.of(target),true));
        assertEquals(0,culling.tick(2,VillagerResidentViews.capture(2,farmer),true,Set.of(farmer.actorId()),Set.of(),Set.of(),true));
        var asleep=VillagerResidentViews.withPhase(farmer,VillagerDailyPhase.SLEEPING,false);
        assertEquals(0,culling.tick(3,VillagerResidentViews.capture(3,asleep),true,Set.of(),Set.of(),Set.of(),true));
        culling.allowed(v->false);assertEquals(0,tick(4));assertTrue(core.control.engagements.isEmpty());
    }
    @Test void reflexDifferentTargetIsNeverDisengagedAndCaptureLossCancelsOwnTarget(){
        animal(1,true,false);animal(2,true,false);animal(3,true,false);tick(1);var threat=UUID.randomUUID();
        core.control.engagements.put(farmer.actorId(),threat);tick(2);assertEquals(threat,core.control.engagements.get(farmer.actorId()));assertTrue(core.control.disengaged.isEmpty());
        core.control.engagements.clear();tick(300);culling.tick(301,VillagerResidentCapture.incomplete(301),true,Set.of(),Set.of(),Set.of(),true);
        assertFalse(core.control.disengaged.isEmpty());assertTrue(culling.actors().isEmpty());
    }
    @Test void releasePreservesADefensiveFightAgainstTheSameAnimal() {
        animal(1,true,false);
        animal(2,true,false);
        var target=animal(3,true,false);
        assertEquals(1,tick(1));
        core.control.directedEngagements=false;

        assertTrue(culling.preempt(farmer.actorId()));
        assertEquals(target,core.control.engagements.get(farmer.actorId()));
        assertTrue(core.control.disengaged.isEmpty());
        assertTrue(culling.actors().isEmpty());
    }

    @Test void lostAdmissionReplyAndRefusedCancellationRetainDrainingOwnershipWithoutReengaging(){
        animal(1,true,false);animal(2,true,false);var target=animal(3,true,false);
        core.control.loseEngageReply=true;core.control.refuseDisengage=true;
        assertEquals(0,tick(1));assertEquals(Set.of(farmer.actorId()),culling.actors());assertEquals(target,core.control.engagements.get(farmer.actorId()));
        culling.preempt(farmer.actorId());tick(2);assertEquals(Set.of(farmer.actorId()),culling.actors());assertTrue(core.control.disengaged.isEmpty());
        core.control.loseEngageReply=false;core.control.refuseDisengage=false;tick(3);
        assertTrue(culling.actors().isEmpty());assertEquals(List.of(farmer.actorId()),core.control.disengaged);assertEquals(0,tick(4));
    }
    @Test void replacementIdentityAndNewPetStatusNeverInheritTheOldCull(){
        animal(1,true,false);animal(2,true,false);var target=animal(3,true,false);tick(1);
        var replacement=new ai.epic.villagers.population.VillagerResident(farmer.resident().owner(),UUID.randomUUID(),"Replacement",farmer.resident().scheduleKind(),2);
        var next=new VillagerResidentView(replacement,farmer.snapshot(),farmer.world(),farmer.position(),farmer.phase(),false,farmer.villageKey(),farmer.villageCenter());
        culling.tick(2,VillagerResidentViews.capture(2,next),true,Set.of(),Set.of(),Set.of(),false);
        assertTrue(culling.actors().isEmpty());assertTrue(core.control.engagements.isEmpty());
        tick(300);animals.replaceAll(a->a.id().equals(target)?new VillagerPenCulling.Animal(a.id(),true,true,a.x(),a.y(),a.z()):a);
        tick(301);assertTrue(culling.actors().isEmpty());assertTrue(core.control.engagements.isEmpty());
    }
    @Test void currentReadFailureAndNewPolicyVetoStopInsteadOfGuessingTheReserve(){
        animal(1,true,false);animal(2,true,false);animal(3,true,false);tick(1);
        culling.animals((w,p)->{throw new IllegalStateException("current evidence unavailable");});tick(2);
        assertTrue(culling.actors().isEmpty());assertTrue(core.control.engagements.isEmpty());
        culling.animals((w,p)->List.copyOf(animals));tick(300);culling.allowed(v->false);tick(301);
        assertTrue(culling.actors().isEmpty());assertTrue(core.control.engagements.isEmpty());
    }
}
