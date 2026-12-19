package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionReceipt;
import ai.epic.core.api.world.WorldActionState;
import ai.epic.core.api.world.WorldActionStatus;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.io.IOException;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.World;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Unit tests for {@link VillagerAnimalPenBuilding} against the fake Core services and a real plan store: a farmer
 * builds a recorded pen only from fence and gate items it carries, one committed Core step at a time, and wishes for
 * what it lacks; restarts, missing results, preemption, a failed metadata write and disabling neither repeat a
 * placement nor credit or refund materials; a sleeping, alarmed, busy or starving farmer starts nothing; a solid
 * block in the fence line is left alone; a gate left open is shut through Core while one a walk holds open for a
 * moment is not; and the enclosed mark needs the whole ring with its gate shut.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerAnimalPenBuildingTest {
    private final VillagerCoreApiFixture core=new VillagerCoreApiFixture();
    private final VillagerWorldFixture world=new VillagerWorldFixture();
    private final VillagerResidentView farmer=VillagerResidentViews.view(this.world,0,"farmer",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
    private final Map<String,String> blocks=new HashMap<>();
    private final Instant now=Instant.parse("2026-11-16T23:00:00Z");
    private final Logger logger=Logger.getLogger("test");
    private VillagerDatabase database;
    private VillagerAnimalPenPlans plans;
    private VillagerAnimalPenStore.Plan plan;
    private final VillagerAnimalPenSites sites=new VillagerAnimalPenSites(new VillagerQuarrySites.Ground() {
        @Override public Optional<Integer> surface(final World world,final int x,final int z) { return Optional.of(63); }
        @Override public Optional<String> key(final World world,final int x,final int y,final int z) {
            return Optional.of(y==63 ? "minecraft:grass_block" : blocks.getOrDefault(x+"/"+y+"/"+z,"minecraft:air"));
        }
    });

    @BeforeEach void database(final VillagerDatabase database) throws IOException {
        this.database=database;
        this.plan=new VillagerAnimalPenStore.Plan(UUID.randomUUID(),"village-a",this.world.worldId(),"minecraft:sheep",
            new VillagerAnimalPenLayout.Site(10,64,10),"minecraft:oak_fence","minecraft:oak_fence_gate",false,Optional.empty());
        new VillagerAnimalPenStore(database).save(this.plan);
        this.plans=this.load();
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
    }

    private VillagerAnimalPenPlans load() {
        return new VillagerAnimalPenPlans(new VillagerAnimalPenStore(this.database),this.sites,key->(x,z)->false,village->"minecraft:plains",this.logger);
    }

    private VillagerAnimalPenBuilding builder() {
        return new VillagerAnimalPenBuilding(this.plans,this.sites,this.core.worldActions,this.core.inventory,this.core.capabilities,
            (world,x,y,z)->Optional.of(this.blocks.getOrDefault(x+"/"+y+"/"+z,"minecraft:air")),
            ()->Set.of(this.farmer.resident().identityId()),actor->{},()->this.now,this.logger);
    }

    private void tick(final VillagerAnimalPenBuilding builder,final long tick) {
        builder.tick(tick,VillagerResidentViews.capture(tick,this.farmer),true,Set.of(),Set.of(),Set.of());
    }

    private void status(final WorldActionState state) {
        final var sent=this.core.worldActions.last();
        this.core.worldActions.statuses.put(sent.requestId(),new WorldActionStatus(sent.requestId(),sent.actorId(),state,
            state==WorldActionState.COMPLETED ? 1 : 0,state.name().toLowerCase(),this.now));
    }

    private void commitFence() {
        final var sent=this.core.worldActions.last();
        this.status(WorldActionState.COMPLETED);
        this.blocks.put((int)sent.target().x()+"/"+(int)sent.target().y()+"/"+(int)sent.target().z(),"minecraft:oak_fence");
        this.core.inventory.carry(this.farmer.actorId(),"minecraft:oak_fence",0);
        this.core.worldActions.receipts.put(sent.requestId(),new WorldActionReceipt(sent.requestId(),sent.actorId(),sent.kind(),sent.target(),
            "minecraft:air","minecraft:oak_fence",Map.of(new ItemKey("minecraft:oak_fence"),-1),sent.actorId().value().toString(),this.now));
    }

    @Test
    void isolatedFixtureUsesTheActualCoreOwnerWithoutClaimingAPopulationBed() {
        final var owner=new ai.epic.core.api.actor.OwnerKey("epicai-villagers","pen-proof/"+UUID.randomUUID());
        assertTrue(ai.epic.villagers.subject.VillageBedOwnerKey.parse(owner).isEmpty());
        final var actor=ai.epic.core.api.actor.ActorId.derived(ai.epic.villagers.subject.VillagerOwnership.PLUGIN_KEY,owner);
        final var snapshot=VillagerCoreApiFixture.snapshot(actor,owner,this.farmer.snapshot().position().orElseThrow(),true,UUID.randomUUID());
        final var temporary=new VillagerResidentView(this.farmer.resident(),snapshot,this.farmer.world(),this.farmer.position(),
            this.farmer.phase(),false,this.farmer.villageKey(),this.farmer.villageCenter());
        this.core.inventory.carry(actor,"minecraft:oak_fence",23);
        this.builder().tick(1,VillagerResidentViews.capture(1,temporary),true,Set.of(),Set.of(),Set.of());
        assertEquals(actor,this.core.worldActions.last().actorId());
        assertEquals(owner,this.core.worldActions.last().authorization().ownerKey());
        assertNotEquals(this.farmer.resident().owner().ownerKey(),owner,"no fake permanent population reservation");
    }

    @Test
    void fullSuppliedEnclosureNeedsAll24ActualCommitsAndPersistedSettlement() throws IOException {
        this.core.inventory.carry(this.farmer.actorId(),"minecraft:oak_fence",23);
        this.core.inventory.carry(this.farmer.actorId(),"minecraft:oak_fence_gate",1);
        final var builder=this.builder();
        this.tick(builder,1);
        final var unique=new java.util.HashSet<UUID>();
        for (int step=0;step<24;step++) {
            final var sent=this.core.worldActions.last();
            assertTrue(unique.add(sent.requestId().value()));
            final var stored=new VillagerAnimalPenStore(this.database).load().getFirst();
            assertEquals(sent.requestId().value(),stored.work().orElseThrow().request());
            final String key=sent.carriedItem().orElseThrow().value();
            this.blocks.put((int)sent.target().x()+"/"+(int)sent.target().y()+"/"+(int)sent.target().z(),
                key.equals("minecraft:oak_fence_gate") ? key+"[facing=north,in_wall=false,open=false,powered=false]" : key);
            this.core.inventory.carry(this.farmer.actorId(),key,this.core.inventory.count(this.farmer.actorId(),key)-1);
            this.status(WorldActionState.COMPLETED);
            final var receipt=new WorldActionReceipt(sent.requestId(),sent.actorId(),sent.kind(),sent.target(),"minecraft:air",key,
                Map.of(new ItemKey(key),-1),"fixture",this.now);
            assertTrue(VillagerPenProofEvidence.placement(this.plan,this.farmer.actorId(),stored.work().orElseThrow(),receipt));
            this.core.worldActions.receipts.put(sent.requestId(),receipt);
            this.tick(builder,2+step*20L);
            assertTrue(builder.activeActorIds().isEmpty());
            assertEquals(Set.of(this.farmer.actorId()), builder.nextFarmTurn(),
                "a verified commit holds the next farm turn until the scan");
            this.tick(builder,21+step*20L);
        }
        assertEquals(24,this.core.worldActions.submissions.size());
        final var stored=new VillagerAnimalPenStore(this.database).load().getFirst();
        assertTrue(stored.built());
        assertTrue(builder.nextFarmTurn().isEmpty());
        assertTrue(stored.work().isEmpty());
        assertTrue(builder.closedEnclosure(stored,this.world.world()));
        assertEquals(0,this.core.inventory.count(this.farmer.actorId(),"minecraft:oak_fence"));
        assertEquals(0,this.core.inventory.count(this.farmer.actorId(),"minecraft:oak_fence_gate"));
    }

    @Test
    void noMaterialMeansRealNeedsAndNoPhysicalSubmissionOrInventoryCreation() {
        final var builder=this.builder();
        this.blocks.put("10/64/10","minecraft:short_grass");
        this.tick(builder,1);
        assertEquals(2,builder.wishes(this.farmer.actorId()).size());
        assertEquals(24,builder.wishes(this.farmer.actorId()).stream().mapToInt(wish->wish.missing()).sum());
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertEquals(0,this.core.inventory.count(this.farmer.actorId(),"minecraft:oak_fence"));
        assertTrue(builder.activeActorIds().isEmpty(),"waiting for materials is not a body hold");
    }

    @Test
    void aBusyFarmerCanRequestPenMaterialsWithoutStartingPlacement() {
        final var builder = this.builder();
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:oak_fence", 1);
        builder.tick(1, VillagerResidentViews.capture(1, this.farmer), true,
            Set.of(), Set.of(this.farmer.actorId()), Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertEquals(23, builder.wishes(this.farmer.actorId()).stream().mapToInt(wish -> wish.missing()).sum());
        assertTrue(builder.wishes(this.farmer.actorId()).stream()
            .anyMatch(wish -> wish.accepted().contains(new ItemKey("minecraft:oak_fence_gate"))));
    }

    @Test
    void aFullySuppliedPenWaitsForTheCurrentFarmActionThenClaimsTheNextTurn() {
        final var builder = this.builder();
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:oak_fence", 23);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:oak_fence_gate", 1);
        builder.tick(1, VillagerResidentViews.capture(1, this.farmer), true,
            Set.of(), Set.of(this.farmer.actorId()), Set.of());
        assertEquals(Set.of(this.farmer.actorId()), builder.nextFarmTurn());
        assertTrue(this.core.worldActions.submissions.isEmpty());

        this.tick(builder, 21);
        assertEquals(1, this.core.worldActions.submissions.size());
        assertEquals(Set.of(this.farmer.actorId()), builder.nextFarmTurn());
    }

    @Test
    void handingTheSamePlanToAnotherFreeFarmerTransfersRatherThanDuplicatesItsMaterialWish() {
        final var other=VillagerResidentViews.view(this.world,1,"farmer",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
        final var builder=new VillagerAnimalPenBuilding(this.plans,this.sites,this.core.worldActions,this.core.inventory,this.core.capabilities,
            (world,x,y,z)->Optional.of(this.blocks.getOrDefault(x+"/"+y+"/"+z,"minecraft:air")),
            ()->Set.of(this.farmer.resident().identityId(),other.resident().identityId()),actor->{},()->this.now,this.logger);
        builder.tick(1,VillagerResidentViews.capture(1,this.farmer,other),true,Set.of(),Set.of(other.actorId()),Set.of());
        assertEquals(24,builder.wishes(this.farmer.actorId()).stream().mapToInt(wish->wish.missing()).sum());
        builder.tick(21,VillagerResidentViews.capture(21,this.farmer,other),true,Set.of(),Set.of(this.farmer.actorId()),Set.of());
        assertTrue(builder.wishes(this.farmer.actorId()).isEmpty(),"the prior farmer must no longer request this same batch");
        assertEquals(24,builder.wishes(other.actorId()).stream().mapToInt(wish->wish.missing()).sum());
        builder.tick(41,VillagerResidentViews.capture(41,this.farmer,other),true,Set.of(),Set.of(other.actorId()),Set.of());
        assertTrue(builder.wishes(other.actorId()).isEmpty());
        assertEquals(24,builder.wishes(this.farmer.actorId()).stream().mapToInt(wish->wish.missing()).sum());
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertTrue(builder.activeActorIds().isEmpty(),"a material wish itself adds no hold");
    }

    @Test
    void actualCommitAndRestartAdvanceOnlyFromWorldTruthAndRetainUnusedMaterialNeeds() throws IOException {
        this.core.inventory.carry(this.farmer.actorId(),"minecraft:oak_fence",1);
        final var builder=this.builder();
        this.tick(builder,1);
        assertEquals(WorldActionKind.PLACE_BLOCK,this.core.worldActions.last().kind());
        assertTrue(new VillagerAnimalPenStore(this.database).load().getFirst().work().isPresent(),"intent precedes execution");
        this.commitFence();
        this.plans=this.load();
        final var resumed=this.builder();
        this.tick(resumed,21);
        assertTrue(new VillagerAnimalPenStore(this.database).load().getFirst().work().isEmpty());
        assertEquals(1,this.core.worldActions.submissions.size());
        assertEquals(23,resumed.wishes(this.farmer.actorId()).stream().mapToInt(wish->wish.missing()).sum());
        assertFalse(this.plans.all().getFirst().built());
    }

    @Test
    void missingCoreResultAfterRestartDoesNotRetryRefundOrFreezeTheBody() {
        this.core.inventory.carry(this.farmer.actorId(),"minecraft:oak_fence",1);
        this.tick(this.builder(),1);
        this.plans=this.load();
        final var resumed=this.builder();
        this.tick(resumed,21);
        this.tick(resumed,41);
        assertEquals(1,this.core.worldActions.submissions.size());
        assertTrue(this.plans.all().getFirst().work().isPresent());
        assertTrue(resumed.activeActorIds().isEmpty(),"unknown physical result pauses the plan, not an otherwise free resident");
        assertEquals(1,this.core.inventory.count(this.farmer.actorId(),"minecraft:oak_fence"),"no invented refund");
    }

    @Test
    void preemptedCommittingStepRemainsVisibleUntilActualTerminalProof() {
        this.core.inventory.carry(this.farmer.actorId(),"minecraft:oak_fence",1);
        final var builder=this.builder();
        this.tick(builder,1);
        this.status(WorldActionState.COMMITTING);
        this.tick(builder,11);
        builder.preempt(this.farmer.actorId(),12);
        assertEquals(1,this.core.worldActions.cancelled.size());
        assertTrue(builder.activeActorIds().contains(this.farmer.actorId()));
        this.commitFence();
        this.tick(builder,21);
        assertTrue(builder.activeActorIds().isEmpty());
        assertTrue(this.plans.all().getFirst().work().isEmpty());
        assertEquals(1,this.core.worldActions.submissions.size());
    }

    @Test
    void disabledSleepAlarmBusyAndHungerEdgeCannotStartPenWork() {
        this.core.inventory.carry(this.farmer.actorId(),"minecraft:oak_fence",24);
        for (int cause=0;cause<5;cause++) {
            final var builder=this.builder();
            final var view=cause==1 ? VillagerResidentViews.withPhase(this.farmer,VillagerDailyPhase.SLEEPING,false) : this.farmer;
            builder.tick(cause*100L,VillagerResidentViews.capture(cause*100L,view),cause!=0,
                cause==2 ? Set.of("village-a") : Set.of(),cause==3 ? Set.of(view.actorId()) : Set.of(),
                cause==4 ? Set.of(view.actorId()) : Set.of());
            assertTrue(this.core.worldActions.submissions.isEmpty(),"cause="+cause);
        }
    }

    @Test
    void aGateLeftOpenIsShutThroughCoreAndOneAWalkHoldsOpenIsLeftAlone() {
        // Live 2026-11-29 on the test server: Stonefield's farmer, inside its sheep pen, was claimed to shut the gate each time
        // its own walk out opened it, 11 times in two minutes, and stayed inside 34 minutes.
        final String open="minecraft:oak_fence_gate[facing=south,in_wall=false,open=true,powered=false]";
        String gate=null;
        for (var block:this.plan.site().perimeter()) {
            final String cell=block.x()+"/"+block.y()+"/"+block.z();
            if (block.part()==VillagerAnimalPenLayout.Part.GATE) { gate=cell; }
            this.blocks.put(cell,block.part()==VillagerAnimalPenLayout.Part.GATE ? open : "minecraft:oak_fence");
        }
        final var builder=this.builder();
        this.tick(builder,1);
        this.tick(builder,1+VillagerAnimalPenBuilding.GATE_OPEN_TICKS-20);
        assertTrue(this.core.worldActions.submissions.isEmpty(),"a gate open for a moment is a walk passing through");
        this.blocks.put(gate,open.replace("open=true","open=false"));
        this.tick(builder,1+VillagerAnimalPenBuilding.GATE_OPEN_TICKS);
        this.blocks.put(gate,open);
        this.tick(builder,21+VillagerAnimalPenBuilding.GATE_OPEN_TICKS);
        this.tick(builder,1+2*VillagerAnimalPenBuilding.GATE_OPEN_TICKS);
        assertTrue(this.core.worldActions.submissions.isEmpty(),"each spell open is timed from its own start");
        this.tick(builder,21+2*VillagerAnimalPenBuilding.GATE_OPEN_TICKS);
        assertEquals(WorldActionKind.USE_BLOCK,this.core.worldActions.last().kind());
        assertTrue(this.core.worldActions.last().carriedItem().isEmpty());
        assertEquals(Optional.of(false),this.core.worldActions.last().desiredState(),"close idempotently, never toggle a gate that closes during approach");
    }

    @Test
    void unrelatedSolidObstructionIsNotDemolished() {
        this.blocks.put("10/64/10","minecraft:stone");
        this.core.inventory.carry(this.farmer.actorId(),"minecraft:oak_fence",24);
        this.tick(this.builder(),1);
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertEquals("minecraft:stone",this.blocks.get("10/64/10"));
    }

    @Test
    void sqlFailureAfterPhysicalCommitRetriesMetadataWithoutDuplicateConstruction() throws IOException {
        this.core.inventory.carry(this.farmer.actorId(),"minecraft:oak_fence",1);
        final var builder=this.builder();
        this.tick(builder,1);
        this.commitFence();
        this.database.write(connection->{
            try (var statement=connection.createStatement()) {
                statement.execute("CREATE TRIGGER fail_pen_settle BEFORE UPDATE OF pending_id ON animal_pens WHEN NEW.pending_id='' BEGIN SELECT RAISE(ABORT,'fixture'); END");
            }
        });
        this.tick(builder,21);
        assertTrue(this.plans.all().getFirst().work().isPresent());
        assertTrue(new VillagerAnimalPenStore(this.database).load().getFirst().work().isPresent());
        assertTrue(builder.activeActorIds().isEmpty(),"a failed metadata write adds no hold to a terminal body");
        assertEquals(1,this.core.worldActions.submissions.size());
        this.database.write(connection->{try (var statement=connection.createStatement()) { statement.execute("DROP TRIGGER fail_pen_settle"); }});
        this.tick(builder,41);
        assertTrue(this.plans.all().getFirst().work().isEmpty());
        assertEquals(1,this.core.worldActions.submissions.size());
    }

    @Test
    void disablingCancelsKnownWorkAndDropsItsMaterialWishesWithoutRefund() {
        this.core.inventory.carry(this.farmer.actorId(),"minecraft:oak_fence",1);
        final var builder=this.builder();
        this.tick(builder,1);
        this.status(WorldActionState.EXECUTING);
        this.core.worldActions.cancelDecision=id->ApiResult.success(new WorldActionStatus(id,this.farmer.actorId(),WorldActionState.FAILED,0,"cancelled",this.now));
        builder.tick(11,VillagerResidentViews.capture(11,this.farmer),false,Set.of(),Set.of(),Set.of());
        assertFalse(this.core.worldActions.cancelled.isEmpty());
        assertTrue(this.plans.all().getFirst().work().isEmpty());
        assertTrue(builder.activeActorIds().isEmpty());
        assertTrue(builder.wishes(this.farmer.actorId()).isEmpty());
        assertEquals(1,this.core.inventory.count(this.farmer.actorId(),"minecraft:oak_fence"));
    }

    @Test
    void enclosureFlagRequiresActualWholeRingAndNeverCreditsMaterials() {
        for (var block:this.plan.site().perimeter()) {
            this.blocks.put(block.x()+"/"+block.y()+"/"+block.z(),block.part()==VillagerAnimalPenLayout.Part.GATE
                ? "minecraft:oak_fence_gate[facing=south,in_wall=false,open=false,powered=false]" : "minecraft:oak_fence");
        }
        final var builder=this.builder();
        this.tick(builder,1);
        assertTrue(this.plans.all().getFirst().built(),"observed enclosure, not a claim about who supplied it");
        assertTrue(this.core.worldActions.submissions.isEmpty());
        assertEquals(0,this.core.inventory.count(this.farmer.actorId(),"minecraft:oak_fence"));
        this.blocks.remove("10/64/10");
        this.tick(builder,21);
        assertFalse(this.plans.all().getFirst().built(),"a missing piece reopens construction from actual blocks");
        assertEquals(1,builder.wishes(this.farmer.actorId()).getFirst().missing());
        assertTrue(this.core.worldActions.submissions.isEmpty(),"no replacement material is invented");
    }
}
