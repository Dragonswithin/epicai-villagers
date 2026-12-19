package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.control.EntityLeashSnapshot;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.population.VillagerResident;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

final class VillagerPenStockingTruthTest {
    private final VillagerWorldFixture world=new VillagerWorldFixture();
    private final UUID body=UUID.randomUUID();
    private final UUID animal=UUID.randomUUID();
    private final VillagerResidentView original=VillagerResidentViews.view(this.world,0,"farmer",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
    private final VillagerResidentView current=new VillagerResidentView(this.original.resident(),
        VillagerCoreApiFixture.snapshot(this.original.actorId(),this.original.resident().owner().ownerKey(),
            VillagerCoreApiFixture.position(0.5D,64,0.5D),true,this.body),this.world.world(),this.original.position(),
        this.original.phase(),false,this.original.villageKey(),this.original.villageCenter());
    private final VillagerAnimalPenStore.Plan pen=new VillagerAnimalPenStore.Plan(UUID.randomUUID(),"village-a",this.world.worldId(),"minecraft:sheep",
        new VillagerAnimalPenLayout.Site(10,64,10),"minecraft:oak_fence","minecraft:oak_fence_gate",true,Optional.empty());
    private final VillagerPenStockingStore.Session session=new VillagerPenStockingStore.Session(this.pen.id(),this.world.worldId(),"village-a",
        this.current.actorId().value(),this.current.resident().identityId(),this.animal,VillagerPenStockingStore.Stage.ATTACH,Optional.empty(),false,100L);

    private EntityLeashSnapshot snapshot(final EntityLeashSnapshot.State state, final Optional<UUID> holder, final double x, final double y, final double z) {
        return new EntityLeashSnapshot(this.animal,VillagerCoreApiFixture.position(x,y,z),state,holder,20L);
    }

    @Test
    void loadedCurrentNativeHolderIsRequiredAndUnresolvedIsNeverUnleashed() {
        assertEquals(VillagerPenStockingTruth.Attachment.OURS,VillagerPenStockingTruth.attachment(this.session,this.current,
            ApiResult.success(this.snapshot(EntityLeashSnapshot.State.ATTACHED,Optional.of(this.body),0,64,0))));
        assertEquals(VillagerPenStockingTruth.Attachment.FOREIGN,VillagerPenStockingTruth.attachment(this.session,this.current,
            ApiResult.success(this.snapshot(EntityLeashSnapshot.State.ATTACHED,Optional.of(UUID.randomUUID()),0,64,0))));
        assertEquals(VillagerPenStockingTruth.Attachment.PENDING,VillagerPenStockingTruth.attachment(this.session,this.current,
            ApiResult.success(this.snapshot(EntityLeashSnapshot.State.PENDING,Optional.empty(),0,64,0))));
        assertEquals(VillagerPenStockingTruth.Attachment.NONE,VillagerPenStockingTruth.attachment(this.session,this.current,
            ApiResult.success(this.snapshot(EntityLeashSnapshot.State.UNLEASHED,Optional.empty(),0,64,0))));
        assertEquals(VillagerPenStockingTruth.Attachment.UNKNOWN,VillagerPenStockingTruth.attachment(this.session,this.current,
            ApiResult.failure(ApiOutcome.UNAVAILABLE,"target_unavailable","fixture")));
    }

    @Test
    void anActorSlotReusedByANewCharacterDoesNotInheritAStockingIntent() {
        final var replacement=new VillagerResident(this.current.resident().owner(),UUID.randomUUID(),"Replacement",VillagerScheduleKind.STANDARD,0L);
        final var next=new VillagerResidentView(replacement,this.current.snapshot(),this.current.world(),this.current.position(),
            this.current.phase(),false,this.current.villageKey(),this.current.villageCenter());
        assertEquals(VillagerPenStockingTruth.Attachment.STALE_CHARACTER,VillagerPenStockingTruth.attachment(this.session,next,
            ApiResult.success(this.snapshot(EntityLeashSnapshot.State.ATTACHED,Optional.of(this.body),0,64,0))));
    }

    @Test
    void arrivalOfTheFarmerOrAnOldTargetNeverProvesTheAnimalIsInside() {
        assertFalse(VillagerPenStockingTruth.inside(this.pen,this.snapshot(EntityLeashSnapshot.State.ATTACHED,Optional.of(this.body),13.5,64,9.5).position()),"animal outside gate");
        assertFalse(VillagerPenStockingTruth.inside(this.pen,this.snapshot(EntityLeashSnapshot.State.ATTACHED,Optional.of(this.body),13.5,64,10.5).position()),"gate cell");
        assertFalse(VillagerPenStockingTruth.inside(this.pen,this.snapshot(EntityLeashSnapshot.State.ATTACHED,Optional.of(this.body),13.5,70,14.5).position()),"another floor");
        assertTrue(VillagerPenStockingTruth.inside(this.pen,this.snapshot(EntityLeashSnapshot.State.ATTACHED,Optional.of(this.body),13.5,64,14.5).position()));
        final var other=new EntityLeashSnapshot(this.animal,new ai.epic.core.api.WorldPosition(UUID.randomUUID(),"minecraft:overworld",13.5,64,14.5,0.0F,0.0F),
            EntityLeashSnapshot.State.ATTACHED,Optional.of(this.body),20L);
        assertFalse(VillagerPenStockingTruth.inside(this.pen,other.position()));
        final var wrongTarget=new EntityLeashSnapshot(UUID.randomUUID(),VillagerCoreApiFixture.position(13.5,64,14.5),
            EntityLeashSnapshot.State.ATTACHED,Optional.of(this.body),20L);
        assertEquals(VillagerPenStockingTruth.Attachment.UNKNOWN,VillagerPenStockingTruth.attachment(this.session,this.current,ApiResult.success(wrongTarget)),
            "another animal at an old target is not the one being stocked");
    }
    @Test
    void releaseAndGateStepsRemainDirectedAndTheOwnerWalkIsDryPhysical() {
        assertEquals(ai.epic.core.api.control.EntityAction.RELEASE_LEAD,VillagerPenStockingRequests.animal(this.session,true).action());
        assertEquals(Optional.of(this.animal),VillagerPenStockingRequests.animal(this.session,true).target());
        final var preparing=this.session.progress(VillagerPenStockingStore.Stage.ENTER,Optional.of(new VillagerPenStockingStore.Pending(
            VillagerPenStockingStore.Family.NAVIGATION,UUID.randomUUID(),Optional.empty(),100L)),false);
        final var route=VillagerPenStockingRequests.enter(preparing,this.pen,this.current);
        assertEquals(ai.epic.core.api.navigation.NavigationMode.PHYSICAL,route.mode());
        assertFalse(route.constraints().allowDoors(), "the stocking journal owns the open gate");
        assertFalse(route.constraints().allowWater());
        assertFalse(route.constraints().allowNetherPortals());
        assertFalse(route.constraints().allowBlockBreaking());
        assertFalse(route.constraints().allowBlockPlacement());
        assertFalse(route.constraints().allowEmergencyTerrainEscape());
        assertEquals(VillagerNavigationRequests.MAX_SAFE_DROP_BLOCKS, route.constraints().maxSafeDropBlocks());
        assertTrue(route.routeMutation().isEmpty());
        assertTrue(route.follow().isEmpty(),"native leash physics moves the animal, not a fake Core actor follow");
        assertTrue(VillagerPenStockingTruth.inside(this.pen,route.target()),"the planned farmer target is deep in the interior, not animal-arrival evidence");
        final var gate=VillagerPenStockingRequests.gate(preparing,this.pen,this.current,true,java.time.Instant.now());
        assertEquals(Optional.of(true),gate.desiredState(),"open is idempotent, never a toggle");
        assertEquals(Optional.of(false),VillagerPenStockingRequests.gate(preparing,this.pen,this.current,false,java.time.Instant.now()).desiredState());
        assertEquals(ai.epic.core.api.world.WorldActionKind.USE_BLOCK,gate.kind());
        assertTrue(gate.carriedItem().isEmpty(),"gate operation never manufactures a lead or feed");
    }

}
