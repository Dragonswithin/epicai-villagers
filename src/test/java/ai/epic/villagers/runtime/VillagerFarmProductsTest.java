package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.role.VillagerLivestockKind;
import java.util.*;
import org.bukkit.Location;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/** Real-input intent controls; only Core's fixture changes inventory after an actual request. */
final class VillagerFarmProductsTest {
    final VillagerCoreApiFixture core=new VillagerCoreApiFixture();
    final VillagerWorldFixture world=new VillagerWorldFixture();
    final VillagerResidentView farmer=VillagerResidentViews.view(world,4,"farmer",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
    final Map<UUID,VillagerAnimal> animals=new LinkedHashMap<>();
    final Map<UUID,VillagerFarmProducts.Egg> eggs=new LinkedHashMap<>();
    final Map<UUID,String> origins=new HashMap<>();
    final List<VillagerAnimalPenStore.Plan> pens=new ArrayList<>();

    @Test void milkUsesThreeActualEmptyBucketsAndNeverWithdrawsFeed() {
        cow(true);pen("cow");core.inventory.carry(farmer.actorId(),"minecraft:bucket",3);
        final var work=work();assertEquals(1,tick(work,1).started());
        for(int fill=1;fill<=3;fill++) {
            assertEquals(VillagerFarmProducts.BUCKET,core.inventory.held.get(farmer.actorId()));
            core.inventory.carry(farmer.actorId(),"minecraft:bucket",3-fill);
            core.inventory.carry(farmer.actorId(),"minecraft:milk_bucket",fill);
            core.control.completeInteraction();tick(work,fill+1);
        }
        assertEquals(3,core.control.interactions.size());assertTrue(core.inventory.transfers.isEmpty());
        assertTrue(work.activeActorIds().isEmpty());assertTrue(core.mannequins.loadouts.isEmpty());
        assertEquals(0,tick(work,1000).started(),"three actual milk buckets are enough for one cake");
    }

    @Test void thirdMilkFillRetainsTheSpareBucketWithTheSameCowStillAvailable() {
        var original=cow(true);
        pen("cow");
        core.inventory.carry(farmer.actorId(),"minecraft:milk_bucket",2);
        core.inventory.carry(farmer.actorId(),"minecraft:bucket",2);
        var work=work();
        assertEquals(1,tick(work,1).started());
        assertEquals(Optional.of(original),core.control.interactions.getFirst().target());
        core.inventory.carry(farmer.actorId(),"minecraft:milk_bucket",3);
        core.inventory.carry(farmer.actorId(),"minecraft:bucket",1);
        core.control.completeInteraction();
        assertEquals(1,tick(work,2).completed());
        assertEquals(0,tick(work,2+VillagerHerdWorkCoordinator.SESSION_COOLDOWN_TICKS).started());
        assertEquals(1,core.control.interactions.size());
        assertTrue(core.inventory.transfers.isEmpty());
    }

    @Test void noEmptyBucketOrBabyOrForeignPenMeansNoMilking() {
        cow(true);pen("cow");final var work=work();assertEquals(0,tick(work,1).started());
        core.inventory.carry(farmer.actorId(),"minecraft:bucket",3);
        animals.replaceAll((id,a)->new VillagerAnimal(id,a.kind(),false,false,Optional.empty(),a.x(),a.y(),a.z(),false,false, false));
        assertEquals(0,tick(work,1000).started());
        cow(true);pens.clear();assertEquals(0,tick(work,2000).started());
        assertTrue(core.control.interactions.isEmpty());
    }

    @Test void aCowLeavingClosedPenStopsFurtherBucketFills() {
        final var id=cow(true);pen("cow");core.inventory.carry(farmer.actorId(),"minecraft:bucket",3);
        final var work=work();tick(work,1);pens.clear();core.control.completeInteraction();tick(work,2);
        assertEquals(1,core.control.interactions.size());assertTrue(work.activeActorIds().isEmpty());
    }

    @Test void blueAndBrownEggsUseExactObservedGroundEntityAndOnlyOneItem() {
        for(String key:List.of("blue_egg","brown_egg")) {
            eggs.clear();pens.clear();pen("chicken");
            final var id=UUID.randomUUID();final var item=new ItemKey("minecraft:"+key);
            eggs.put(id,new VillagerFarmProducts.Egg(id,item,3.5,64,0.5));core.inventory.droppedItems.add(item);
            final var work=work();assertEquals(1,tick(work,1).started());
            final var request=core.inventory.pickups.getLast();assertEquals(Optional.of(id),request.exactItemEntity());
            assertEquals(Optional.of(item),request.preferredItem());assertEquals(1,request.maximumAmount());
            core.inventory.completePickup(1);tick(work,2);assertTrue(work.activeActorIds().isEmpty());
            assertEquals(0,tick(work,1000).started());core.inventory.carry(farmer.actorId(),item.value(),0);
        }
    }

    @Test void noInventedEggAndOutsidePenDropsAreNotCollected() {
        pen("chicken");final var work=work();assertEquals(0,tick(work,1).started());
        final var id=UUID.randomUUID();eggs.put(id,new VillagerFarmProducts.Egg(id,new ItemKey("minecraft:egg"),20,64,0.5));
        assertEquals(0,tick(work,1000).started());assertTrue(core.inventory.pickups.isEmpty());
    }

    @Test void closedPenIsRecheckedBeforeEggSubmissionAndBusyFarmerIsSkipped() {
        pen("chicken");final var id=UUID.randomUUID();final var item=new ItemKey("minecraft:egg");
        eggs.put(id,new VillagerFarmProducts.Egg(id,item,3.5,64,0.5));core.inventory.droppedItems.add(item);
        final var work=work();assertEquals(0,work.tick(1,VillagerResidentViews.capture(1,farmer),Set.of(farmer.actorId()),Set.of(),true).started());
        final var reads=new java.util.concurrent.atomic.AtomicInteger();
        work.farmerPens(v->reads.incrementAndGet()==1 ? List.copyOf(pens) : List.of());
        assertEquals(0,tick(work,1000).started());assertTrue(core.inventory.pickups.isEmpty());
    }

    @Test void preemptionCancelsAnExactEggPickupWithoutCreatingAnEgg() {
        pen("chicken");final var id=UUID.randomUUID();final var item=new ItemKey("minecraft:egg");
        eggs.put(id,new VillagerFarmProducts.Egg(id,item,3.5,64,0.5));core.inventory.droppedItems.add(item);
        final var work=work();tick(work,1);assertTrue(work.preempt(farmer.actorId(),2));
        assertEquals(1,core.inventory.cancelled.size());assertEquals(0,core.inventory.count(farmer.actorId(),item.value()));
        assertTrue(work.activeActorIds().isEmpty());
    }

    @Test void farmersLeavePlayerPropertyAndUnknownEggsInThePen() {
        pen("chicken");
        final var item = new ItemKey("minecraft:blue_egg");
        for (var owner : List.of("player", "other", "missing")) {
            final var id = UUID.randomUUID();
            eggs.put(id, new VillagerFarmProducts.Egg(id, item, 3.5, 64, 0.5));
            this.origins.put(id, owner);
        }
        core.inventory.droppedItems.add(item);
        assertEquals(0, tick(work(), 1).started());
        assertTrue(core.inventory.pickups.isEmpty());
    }

    @Test void mixedPlayerDeathPileIsRefusedAtTheOriginalPickupEvenAfterANaturalEggWasSelected() {
        pen("chicken");
        final var id=UUID.randomUUID();
        final var item=new ItemKey("minecraft:egg");
        eggs.put(id, new VillagerFarmProducts.Egg(id, item, 3.5, 64, 0.5));
        core.inventory.droppedItems.add(item);
        final var work=work();
        assertEquals(1, tick(work, 1).started());
        final var body=farmer.snapshot().providerKey();
        assertTrue(work.allowsLivestockPickup(body,id,false));
        this.origins.put(id,"player");
        assertFalse(work.allowsLivestockPickup(body,id,false));
        final var mannequin = ai.epic.villagers.VillagerWorldFixture.nativeEntity(org.bukkit.entity.LivingEntity.class, UUID.fromString(body.value()),
            org.bukkit.entity.EntityType.MANNEQUIN);
        final var groundEgg = ai.epic.villagers.VillagerWorldFixture.nativeEntity(org.bukkit.entity.Item.class, id, org.bukkit.entity.EntityType.ITEM);
        final var nativePickup = new org.bukkit.event.entity.EntityPickupItemEvent(mannequin, groundEgg, 0);
        work.onLivestockPickup(nativePickup);
        assertTrue(nativePickup.isCancelled());
        assertTrue(work.allowsLivestockPickup(body,UUID.randomUUID(),false));
        assertTrue(work.allowsLivestockPickup(ai.epic.core.api.actor.ActorProviderKey.paperMannequin(UUID.randomUUID()),id,false));
        this.origins.put(id, "actor");
        assertTrue(work.allowsLivestockPickup(body,id,false), "Core identifies the actor that dropped it.");
        core.inventory.committing=true;
        assertTrue(work.preempt(farmer.actorId(),2));
        assertFalse(work.allowsLivestockPickup(body,id,false), "An already-stopped pickup is still draining at Core.");
    }

    @Test void unreadableInventoryCannotAuthorizeCollectionOrManufactureBuckets() {
        cow(true);pen("cow");core.inventory.carry(farmer.actorId(),"minecraft:bucket",3);core.inventory.unreadable.add(farmer.actorId());
        final var work=work();assertEquals(0,tick(work,1).started());assertTrue(core.control.interactions.isEmpty());
        assertTrue(core.inventory.transfers.isEmpty());assertTrue(core.mannequins.loadouts.isEmpty());
    }

    @Test void bucketWishUsesExactUnfilledMilkBillAndOnlyActualEmptyBucketCounts() {
        cow(true);pen("cow");core.inventory.carry(farmer.actorId(),"minecraft:milk_bucket",1);
        core.inventory.carry(farmer.actorId(),"minecraft:bucket",1);
        final var work=work();work.tick(1,VillagerResidentViews.capture(1,farmer),Set.of(farmer.actorId()),Set.of(),false);
        core.inventory.snapshotReads.clear();
        core.inventory.aggregateReads.clear();
        final var wish=work.wishes(farmer.actorId()).getFirst();assertEquals(2,wish.wanted());assertEquals(1,wish.held());
        assertEquals(1,wish.missing());assertEquals(List.of(VillagerFarmProducts.BUCKET),wish.accepted());
        core.inventory.unreadable.add(farmer.actorId());
        assertTrue(work.wishes(farmer.actorId()).isEmpty());
        core.inventory.unreadable.clear();
        pens.clear();assertTrue(work.wishes(farmer.actorId()).isEmpty());
        assertEquals(3, core.inventory.aggregateReads.get(farmer.actorId()));
        assertTrue(core.inventory.snapshotReads.isEmpty());
    }

    VillagerHerdWorkCoordinator work() {
        core.actors.register(farmer.snapshot());core.capabilities.enable(ActorCapability.ENTITY_INTERACTION);core.capabilities.enable(ActorCapability.ITEM_PICKUP);
        final var survey=new VillagerHerdSurvey(new VillagerHerdSurvey.HerdReader() {
            public List<VillagerAnimal> animals(World w,Location p,double r) { return List.copyOf(animals.values()); }
            public Optional<VillagerAnimal> animal(World w,UUID id) { return Optional.ofNullable(animals.get(id)); }
        },new VillagerLevelWay(new VillagerQuarrySites.Ground() {
            public Optional<Integer> surface(World w,int x,int z) { return Optional.of(63); }
            public Optional<String> key(World w,int x,int y,int z) { return Optional.of("minecraft:grass_block"); }
        }));
        final var work=new VillagerHerdWorkCoordinator(true,core.control,core.inventory,core.capabilities,core.workOutcomes(),survey,new VillagerVillageFeatureCatalog((k,w,x,y,z)->new Location(w,x,y,z)));
        work.dropOrigins(actor -> eggs.values().stream().map(egg -> {
            final String origin = origins.getOrDefault(egg.id(),"none");
            final var traits = new HashMap<String,String>();
            traits.put("item", egg.item().value());
            if (!origin.equals("missing")) {traits.put("thrower",origin);}
            return new ai.epic.core.api.perception.VisibleEntityFact(egg.id(),Optional.empty(),"minecraft:item",
                VillagerCoreApiFixture.position(egg.x(),egg.y(),egg.z()),Optional.empty(),traits,false);
        }).toList());
        work.cullingAnimals((w,p)->List.of());
        work.farmerPens(v->List.copyOf(pens));work.eggs(new VillagerFarmProducts.EggReader() {
            public List<VillagerFarmProducts.Egg> eggs(World w,VillagerAnimalPenStore.Plan p) { return List.copyOf(eggs.values()); }
            public Optional<VillagerFarmProducts.Egg> read(World w,UUID id) { return Optional.ofNullable(eggs.get(id)); }
        });
        work.observe(farmer.villageKey(),world.world(),farmer.villageCenter());return work;
    }
    VillagerHerdWorkCoordinator.HerdSummary tick(VillagerHerdWorkCoordinator work,long tick) { return work.tick(tick,VillagerResidentViews.capture(tick,farmer),Set.of(),Set.of(),true); }
    void pen(String kind) { pens.add(new VillagerAnimalPenStore.Plan(UUID.randomUUID(),farmer.villageKey(),world.worldId(),"minecraft:"+kind,new VillagerAnimalPenLayout.Site(0,64,-3),"minecraft:oak_fence","minecraft:oak_fence_gate",true,Optional.empty())); }
    UUID cow(boolean milkable) { final var id=UUID.randomUUID();animals.put(id,new VillagerAnimal(id,VillagerLivestockKind.COW,false,false,Optional.empty(),3.5,64,0.5,false,milkable, false));return id; }
}
