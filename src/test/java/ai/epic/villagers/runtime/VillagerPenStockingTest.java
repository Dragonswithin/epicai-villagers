package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.control.EntityLeashSnapshot;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.role.VillagerLivestockKind;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.World;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(VillagerTestDatabase.class)
final class VillagerPenStockingTest {
    private final VillagerCoreApiFixture core=new VillagerCoreApiFixture();
    private final VillagerWorldFixture world=new VillagerWorldFixture();
    private final VillagerResidentView farmer=VillagerResidentViews.view(this.world,0,"farmer",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
    private final VillagerResidentView other=VillagerResidentViews.view(this.world,2,"farmer",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
    private final List<VillagerAnimal> animals=new ArrayList<>();
    private final Logger logger=Logger.getLogger("test");
    private boolean supportUnavailable;
    private final VillagerQuarrySites.Ground ground=new VillagerQuarrySites.Ground() {
        @Override public Optional<Integer> surface(final World world,final int x,final int z) { return Optional.of(63); }
        @Override public Optional<String> key(final World world,final int x,final int y,final int z) { return supportUnavailable ? Optional.empty() : Optional.of(y<=63 ? "minecraft:grass_block" : "minecraft:air"); }
    };
    private VillagerAnimalPenStore.Plan pen;
    private VillagerAnimalPenBuilding building;
    private VillagerPenStockingStore store;
    private VillagerPenStocking stocking;
    private boolean open, enforceRadius;
    private final VillagerAnimalPenBuilding.Cells cells=(world,x,y,z)->Optional.of(y==64
        && (x==10 || x==16 || z==10 || z==16)
        ? (x==13 && z==10 ? "minecraft:oak_fence_gate[open="+this.open+"]" : "minecraft:oak_fence") : "minecraft:air");

    @BeforeEach void prepare(final VillagerDatabase database) throws IOException {
        this.pen=new VillagerAnimalPenStore.Plan(UUID.randomUUID(),"village-a",this.world.worldId(),"minecraft:sheep",
            new VillagerAnimalPenLayout.Site(10,64,10),"minecraft:oak_fence","minecraft:oak_fence_gate",true,Optional.empty());
        new VillagerAnimalPenStore(database).save(this.pen);
        final var sites=new VillagerAnimalPenSites(this.ground);
        final var plans=new VillagerAnimalPenPlans(new VillagerAnimalPenStore(database),sites,village->(x,z)->false,village->"minecraft:plains",this.logger);
        this.building=new VillagerAnimalPenBuilding(plans,sites,this.core.worldActions,this.core.inventory,this.core.capabilities,this.cells,
            ()->Set.of(this.farmer.resident().identityId(),this.other.resident().identityId()),actor->{},Instant::now,this.logger);
        this.store=new VillagerPenStockingStore(database);
        final var survey=new VillagerHerdSurvey(new VillagerHerdSurvey.HerdReader() {
            @Override public List<VillagerAnimal> animals(final World world,final org.bukkit.Location center,final double radius) { return VillagerPenStockingTest.this.animals.stream().filter(animal -> !enforceRadius
                || animal.horizontalDistanceSquared(center.getX(), center.getZ()) <= radius * radius).toList(); }
            @Override public Optional<VillagerAnimal> animal(final World world,final UUID id) { return VillagerPenStockingTest.this.animals.stream().filter(animal->animal.entityId().equals(id)).findFirst(); }
        },new VillagerLevelWay(this.ground));
        this.stocking=new VillagerPenStocking(plans,this.building,this.store,this.core.api(),survey,this.cells,actor->{},Instant::now,this.logger);
        this.building.stocking(this.stocking::reservedPlans);
        this.core.capabilities.enable(ActorCapability.ENTITY_INTERACTION);
        this.core.capabilities.enable(ActorCapability.BLOCK_PLACEMENT);
    }
    private VillagerAnimal animal(final int id,final double x,final double z) {
        final UUID uuid=new UUID(0,id);
        final var animal=new VillagerAnimal(uuid,VillagerLivestockKind.SHEEP,true,true,Optional.empty(),x,64,z,false, false, false);
        this.animals.add(animal);
        this.core.control.leashes.put(uuid,new EntityLeashSnapshot(uuid,VillagerCoreApiFixture.position(x,64,z),EntityLeashSnapshot.State.UNLEASHED,Optional.empty(),20L));
        return animal;
    }
    private void tick(final long tick,final Set<ai.epic.core.api.actor.ActorId> busy) {
        this.stocking.tick(tick,VillagerResidentViews.capture(tick,this.farmer,this.other),true,Set.of(),busy,Set.of());
    }

    @Test void camelTamedFlagAloneIsNotCustodyAndForeignOrOldBodyOwnerIsNeverAdopted() {
        final UUID id=UUID.randomUUID();
        final var camel=new VillagerAnimal(id,VillagerLivestockKind.CAMEL,false,false,Optional.empty(),1,64,1,false,false,true);
        final var plan=new VillagerAnimalPenStore.Plan(UUID.randomUUID(),"village-a",this.world.worldId(),"minecraft:camel",
            new VillagerAnimalPenLayout.Site(20,64,20),"minecraft:oak_fence","minecraft:oak_fence_gate",true,Optional.empty());
        final var body=UUID.fromString(this.farmer.snapshot().providerKey().value());
        final var capture=VillagerResidentViews.capture(1,this.farmer);
        java.util.function.Consumer<Optional<UUID>> owner=known->this.core.control.horses.put(id,new ai.epic.core.api.control.HorseTamingSnapshot(id,
            VillagerCoreApiFixture.position(1,64,1),"minecraft:camel",true,true,known,0,100,List.of(),1));
        owner.accept(Optional.of(UUID.randomUUID()));assertFalse(this.stocking.mountAvailable(camel,capture,plan));
        owner.accept(Optional.empty());assertTrue(this.stocking.mountAvailable(camel,capture,plan),"unowned native camel is only a candidate for actual lead/enclosure, never a claimed tame");
        owner.accept(Optional.of(body));assertTrue(this.stocking.mountAvailable(camel,capture,plan));
        final var replacement=VillagerResidentViews.view(this.world,0,"farmer",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
        assertFalse(this.stocking.mountAvailable(camel,VillagerResidentViews.capture(2,replacement),plan));
    }

    @Test
    void freeFarmerWithLeadStocksInsteadOfPublishingAnAvoidableShortage() throws IOException {
        final var target = this.animal(1,1,1);
        final var carrier = this.farmer.resident().identityId().toString()
            .compareTo(this.other.resident().identityId().toString()) > 0 ? this.farmer : this.other;
        this.core.inventory.carry(carrier.actorId(), "minecraft:lead", 1);
        this.tick(1, Set.of());
        assertFalse(this.stocking.awaitsLead(this.pen.village()));
        final var admitted = this.store.load().getFirst();
        assertEquals(carrier.actorId().value(), admitted.actor());
        assertEquals(target.entityId(), admitted.animal());
    }

    @Test
    void unreadableEligibleFarmerDoesNotCreateANewLeadShortage() throws IOException {
        this.animal(1, 1, 1);
        this.core.inventory.carry(this.other.actorId(), "minecraft:lead", 1);
        this.core.inventory.unreadable.add(this.other.actorId());
        this.tick(1, Set.of());
        assertFalse(this.stocking.awaitsLead(this.pen.village()));
        assertTrue(this.store.load().isEmpty());
        this.core.inventory.unreadable.remove(this.other.actorId());
        this.tick(101, Set.of());
        assertEquals(this.other.actorId().value(), this.store.load().getFirst().actor());
    }

    @Test
    void missingRealLeadIsOneTransferableNeedWithoutAnyPhysicalSubmission() throws IOException {
        assertFalse(this.stocking.awaitsLead(this.pen.village()));
        this.animal(1,1,1);
        this.tick(1,Set.of(this.other.actorId()));
        assertTrue(this.stocking.awaitsLead(this.pen.village()));
        assertFalse(this.stocking.awaitsLead("other-village"));
        assertEquals(1,this.stocking.wishes(this.farmer.actorId()).getFirst().missing());
        assertTrue(this.stocking.wishes(this.other.actorId()).isEmpty());
        assertTrue(this.stocking.activeActorIds().isEmpty());
        assertTrue(this.core.control.interactions.isEmpty()); assertTrue(this.store.load().isEmpty());
        this.tick(101,Set.of(this.farmer.actorId()));
        assertTrue(this.stocking.wishes(this.farmer.actorId()).isEmpty());
        assertEquals(1,this.stocking.wishes(this.other.actorId()).getFirst().missing(),"one plan has only its current claimant's lead need");
        assertTrue(this.core.inventory.crafts.isEmpty(),"ordinary crafter, not stocking, owns any eventual craft");
    }

    @Test
    void anObservedLeadClearsTheSleepingFarmersShortageWithoutWaitingForAnotherPenTurn() throws IOException {
        this.animal(1, 1, 1);
        this.tick(1, Set.of(this.other.actorId()));
        assertTrue(this.stocking.awaitsLead(this.pen.village()));
        final var asleep = new VillagerResidentView(this.farmer.resident(), this.farmer.snapshot(),
            this.farmer.world(), this.farmer.position(), VillagerDailyPhase.SLEEPING, false,
            this.farmer.villageKey(), this.farmer.villageCenter());
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:lead", 1);
        this.core.inventory.unreadable.add(this.farmer.actorId());

        this.stocking.tick(2, VillagerResidentViews.capture(2, asleep), true, Set.of(), Set.of(), Set.of());
        assertTrue(this.stocking.awaitsLead(this.pen.village()), "unknown inventory preserves the existing need");

        this.core.inventory.unreadable.remove(this.farmer.actorId());
        this.stocking.tick(3, VillagerResidentViews.capture(3, asleep), true, Set.of(), Set.of(), Set.of());
        assertFalse(this.stocking.awaitsLead(this.pen.village()));
        assertTrue(this.stocking.wishes(this.farmer.actorId()).isEmpty());
        assertTrue(this.store.load().isEmpty(), "no physical stocking while the farmer sleeps");
    }

    @Test
    void aSleepingFarmersLeadNeedClearsWhenThePenLosesItsLastCandidate() throws IOException {
        this.animal(1, 1, 1);
        this.tick(1, Set.of(this.other.actorId()));
        assertTrue(this.stocking.awaitsLead(this.pen.village()));
        final var asleep = new VillagerResidentView(this.farmer.resident(), this.farmer.snapshot(),
            this.farmer.world(), this.farmer.position(), VillagerDailyPhase.SLEEPING, false,
            this.farmer.villageKey(), this.farmer.villageCenter());

        this.stocking.tick(101, VillagerResidentViews.capture(101, asleep), true, Set.of(), Set.of(), Set.of());
        assertTrue(this.stocking.awaitsLead(this.pen.village()), "an eligible animal still supports the shortage");
        this.animals.clear();
        this.stocking.tick(201, VillagerResidentViews.capture(201, asleep), true, Set.of(), Set.of(), Set.of());

        assertFalse(this.stocking.awaitsLead(this.pen.village()));
        assertTrue(this.store.load().isEmpty());
    }

    @Test
    void aKnownLeashClearsTheSleepingFarmersNeedButAnUnreadableLeashDoesNot() throws IOException {
        final var sheep = this.animal(1, 1, 1);
        this.tick(1, Set.of(this.other.actorId()));
        assertTrue(this.stocking.awaitsLead(this.pen.village()));
        final var asleep = new VillagerResidentView(this.farmer.resident(), this.farmer.snapshot(),
            this.farmer.world(), this.farmer.position(), VillagerDailyPhase.SLEEPING, false,
            this.farmer.villageKey(), this.farmer.villageCenter());
        this.core.control.leashes.remove(sheep.entityId());
        this.stocking.tick(101, VillagerResidentViews.capture(101, asleep), true, Set.of(), Set.of(), Set.of());
        assertTrue(this.stocking.awaitsLead(this.pen.village()));

        this.core.control.leashes.put(sheep.entityId(), new EntityLeashSnapshot(sheep.entityId(),
            VillagerCoreApiFixture.position(1, 64, 1), EntityLeashSnapshot.State.ATTACHED, Optional.of(UUID.randomUUID()), 201L));
        this.stocking.tick(201, VillagerResidentViews.capture(201, asleep), true, Set.of(), Set.of(), Set.of());

        assertFalse(this.stocking.awaitsLead(this.pen.village()));
        assertTrue(this.store.load().isEmpty());
    }

    @Test
    void anUnloadedKnownCandidateDoesNotClearTheSleepingFarmersNeed() throws IOException {
        this.animal(1, 20, 1);
        this.tick(1, Set.of(this.other.actorId()));
        assertTrue(this.stocking.awaitsLead(this.pen.village()));
        final var asleep = new VillagerResidentView(this.farmer.resident(), this.farmer.snapshot(),
            this.farmer.world(), this.farmer.position(), VillagerDailyPhase.SLEEPING, false,
            this.farmer.villageKey(), this.farmer.villageCenter());
        this.animals.clear();
        this.world.unloadedChunks.add("1,0");

        this.stocking.tick(101, VillagerResidentViews.capture(101, asleep), true, Set.of(), Set.of(), Set.of());
        assertTrue(this.stocking.awaitsLead(this.pen.village()));
        assertEquals("lead_candidate_chunk_unavailable", this.stocking.lastWait(this.pen.id()));

        this.world.unloadedChunks.clear();
        this.stocking.tick(201, VillagerResidentViews.capture(201, asleep), true, Set.of(), Set.of(), Set.of());
        assertFalse(this.stocking.awaitsLead(this.pen.village()));
        assertTrue(this.store.load().isEmpty());
    }

    @Test
    void closerCattleCannotFillTheSheepPensBoundedSurvey() throws IOException {
        for (int index = 0; index < VillagerHerdSurvey.MAX_ANIMALS; index++) {
            this.animals.add(new VillagerAnimal(new UUID(1, index), VillagerLivestockKind.COW,
                true, true, Optional.empty(), 8, 64, 1, false, false, false));
        }
        this.animal(1, 1, 1);
        this.tick(1, Set.of(this.other.actorId()));

        assertEquals("waiting_for_real_unreserved_lead", this.stocking.lastWait(this.pen.id()));
        assertTrue(this.stocking.awaitsLead(this.pen.village()));
        assertTrue(this.core.control.interactions.isEmpty());
    }

    @Test
    void nonBreedableSheepOutsideThePenCannotHideAnEligibleAdult() throws IOException {
        for (int index = 0; index < VillagerHerdSurvey.MAX_ANIMALS; index++) {
            this.animals.add(new VillagerAnimal(new UUID(2, index), VillagerLivestockKind.SHEEP,
                false, true, Optional.empty(), 8, 64, 1, false, false, false));
        }
        this.animal(1, 1, 1);
        this.tick(1, Set.of(this.other.actorId()));

        assertEquals("waiting_for_real_unreserved_lead", this.stocking.lastWait(this.pen.id()));
        assertTrue(this.stocking.awaitsLead(this.pen.village()));
    }

    @Test
    void foodWorkAndOpenOrUnfinishedEnclosureNeverCreateStockingMaterials() throws IOException {
        this.animal(1,1,1);
        this.stocking.tick(1, VillagerResidentViews.capture(1, this.farmer, this.other),
            true, Set.of(), Set.of(), Set.of(this.farmer.actorId(), this.other.actorId()));
        assertEquals("no_free_active_farmer",this.stocking.lastWait(this.pen.id()));
        assertTrue(this.core.control.leashReads.isEmpty(),"food priority is ahead of animal/lead work");
        this.supportUnavailable=true; this.tick(101,Set.of());
        assertEquals("physical_enclosure_unavailable",this.stocking.lastWait(this.pen.id()));
        assertTrue(this.core.control.leashReads.isEmpty(),"unavailable terrain admits no stocking work");
        this.supportUnavailable=false;
        this.open=true; this.tick(201,Set.of());
        assertEquals("physical_enclosure_not_closed",this.stocking.lastWait(this.pen.id()));
        assertTrue(this.stocking.wishes(this.farmer.actorId()).isEmpty()); assertTrue(this.stocking.wishes(this.other.actorId()).isEmpty());
        assertTrue(this.store.load().isEmpty());
    }

    @Test
    void eligibleSheepAndActualLeadReserveOnlyTheNextFreeFarmTurn() throws IOException {
        var sheep = this.animal(1, 1, 1);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:lead", 1);
        var capture = VillagerResidentViews.capture(1, this.farmer);
        this.stocking.tick(1, capture, true, Set.of(), Set.of(this.farmer.actorId()), Set.of());
        assertEquals("awaiting_stocking_turn", this.stocking.lastWait(this.pen.id()));
        assertEquals(Set.of(this.farmer.actorId()), this.stocking.nextFarmTurn());
        assertTrue(this.stocking.activeActorIds().isEmpty());
        assertTrue(this.store.load().isEmpty());

        this.stocking.tick(101, capture, true, Set.of(), Set.of(), Set.of());
        assertEquals(sheep.entityId(), this.store.load().getFirst().animal());
        assertEquals(Set.of(this.farmer.actorId()), this.stocking.activeActorIds());
    }

    @Test
    void detectsAnEligibleSheepNearThePenOutsideTheVillageSurvey() throws IOException {
        this.enforceRadius = true;
        var sheep = this.animal(10, 39, 13);
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:lead", 1);
        this.tick(1, Set.of(this.other.actorId()));
        assertEquals(sheep.entityId(), this.store.load().getFirst().animal());
        assertEquals(1, this.core.control.leashReads.size());
    }

    @Test
    void actualPairInsideNeedsNeitherAnotherAnimalNorLead() {
        this.animal(1,13.5,13.5); this.animal(2,14.5,14.5);
        this.tick(1,Set.of());
        assertEquals("actual_pair_already_inside",this.stocking.lastWait(this.pen.id()));
        assertTrue(this.core.control.leashReads.isEmpty());
        assertTrue(this.stocking.wishes(this.farmer.actorId()).isEmpty());
    }

    @Test
    void boundedNativeReadsNeverTreatPendingAsUnleashedAndReachLaterCandidate() {
        for (int id=1;id<=5;id++) {
            final var animal=this.animal(id,id,1);
            if (id<5) { this.core.control.leashes.put(animal.entityId(),new EntityLeashSnapshot(animal.entityId(),VillagerCoreApiFixture.position(id,64,1),
                EntityLeashSnapshot.State.PENDING,Optional.empty(),20L)); }
        }
        this.tick(1,Set.of(this.other.actorId()));
        assertEquals(4,this.core.control.leashReads.size());
        assertEquals("native_leash_state_not_available",this.stocking.lastWait(this.pen.id()));
        this.tick(101,Set.of(this.other.actorId()));
        assertEquals(5,this.core.control.leashReads.size(),"bounded cursor reaches the fifth real candidate on next turn");
        assertEquals(1,this.stocking.wishes(this.farmer.actorId()).getFirst().missing());
    }

    @Test
    void aLeadNeedClearsAfterAllFiveAnimalsAreConfirmedLeashedAcrossBoundedTurns() {
        final var animals = new ArrayList<VillagerAnimal>();
        for (int id=1; id<=5; id++) animals.add(this.animal(id,id,1));
        this.tick(1,Set.of(this.other.actorId()));
        assertTrue(this.stocking.awaitsLead(this.pen.village()));
        for (var animal : animals) {
            this.core.control.leashes.put(animal.entityId(), new EntityLeashSnapshot(animal.entityId(),
                VillagerCoreApiFixture.position(animal.x(),64,animal.z()), EntityLeashSnapshot.State.ATTACHED,
                Optional.of(UUID.randomUUID()), 101L));
        }
        final int initialReads = this.core.control.leashReads.size();
        this.tick(101,Set.of(this.other.actorId()));
        assertTrue(this.stocking.awaitsLead(this.pen.village()), "an incomplete survey must keep the need");
        assertEquals(4,this.core.control.leashReads.size()-initialReads);
        this.tick(201,Set.of(this.other.actorId()));
        assertFalse(this.stocking.awaitsLead(this.pen.village()), "the complete survey has no stockable animal");
        assertEquals(5,this.core.control.leashReads.size()-initialReads);
    }

    @Test
    void savedStockingIntentReservesItsGateAgainstConstructionClosingIt() throws IOException {
        this.animal(1,1,1);
        this.core.inventory.carry(this.farmer.actorId(),"minecraft:lead",1);
        this.tick(1,Set.of(this.other.actorId()));
        assertEquals(1,this.store.load().size());
        assertEquals(this.farmer.resident().identityId(),this.store.load().getFirst().identity());
        this.open=true;
        this.building.tick(2,VillagerResidentViews.capture(2,this.farmer),true,Set.of(),Set.of(),Set.of());
        assertTrue(this.core.worldActions.submissions.isEmpty(),"the builder must not close a gate another owned stocking attempt is using");
    }
    @Test
    void chickensAreRealStockableSpeciesWithoutAnInventedKeeperProfession() {
        assertEquals(Optional.of(VillagerLivestockKind.CHICKEN),VillagerLivestockKind.forEntityType("minecraft:chicken"));
        assertTrue(VillagerLivestockKind.keptBy("chicken_keeper").isEmpty());
        assertTrue(VillagerLivestockKind.keptBy("farmer").isEmpty(),"stocking uses the existing crop farmer owner, not a new keeper mapping");
    }

}
