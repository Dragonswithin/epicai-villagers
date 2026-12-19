package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.control.EntityAction;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.role.VillagerLivestockKind;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerHerdWorkCoordinator} and {@link VillagerHerdSessionRunner}:
 * shearing ready sheep with shears Core supplies and storing the wool, a weaver doing the same and breeding none,
 * breeding a small herd with
 * feed fetched from village storage, leaving a full herd and pets alone, staying off while
 * livestock work is disabled, and cancelling in Core a preempted keeper's interaction so the keeper
 * is free at once. Also a farmer breeding a penned horse or camel pair: the four-animal pen limit,
 * the native tamed-and-owned read before each parent's feed, and no feed without that read.
 */
final class VillagerHerdWorkCoordinatorTest {
    private static final ItemKey WHITE_WOOL = new ItemKey("minecraft:white_wool");
    private static final ItemKey WHEAT = new ItemKey("minecraft:wheat");

    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final Map<UUID, VillagerAnimal> animals = new LinkedHashMap<>();
    /** Columns whose ground is water two deep, x then z; dry grass at 63 everywhere else. */
    private final java.util.Set<String> water = new java.util.HashSet<>();

    private VillagerAnimalPenStore.Plan chickenPen(final VillagerResidentView farmer) {
        return new VillagerAnimalPenStore.Plan(UUID.randomUUID(),farmer.villageKey(),this.world.worldId(),"minecraft:chicken",
            new VillagerAnimalPenLayout.Site(0,64,-3),"minecraft:oak_fence","minecraft:oak_fence_gate",true,Optional.empty());
    }

    @Test void actualHerdOwnerAdmitsRoutineSurplusAndPreemptsItForAnotherOwner() {
        final var farmer=this.keeper("farmer");final var herds=this.herds(true,this.storage());
        final var pen=this.chickenPen(farmer);herds.farmerPens(view->List.of(pen));this.core.control.reportEngagements=true;
        herds.cullingAnimals((w,p)->java.util.stream.IntStream.rangeClosed(1,3)
            .mapToObj(n->new VillagerPenCulling.Animal(new UUID(0,n),true,false,3.5,64,0.5)).toList());
        assertEquals(1,this.tick(herds,farmer,1).started());assertEquals(Set.of(farmer.actorId()),herds.activeActorIds());
        assertEquals(Set.of(farmer.actorId()),herds.carriedActorIds());assertTrue(this.core.control.interactions.isEmpty());
        assertTrue(herds.preempt(farmer.actorId(),2));assertTrue(herds.activeActorIds().isEmpty());assertTrue(this.core.control.engagements.isEmpty());
    }

    @Test void cropFarmerFeedsAnActualClosedPenChickenPairWithRealSeeds() {
        final var farmer=this.keeper("farmer");
        this.animal(VillagerLivestockKind.CHICKEN,2,true);this.animal(VillagerLivestockKind.CHICKEN,4,true);
        this.core.inventory.carry(farmer.actorId(),"minecraft:wheat_seeds",2);
        final var herds=this.herds(true,this.storage());final var pen=this.chickenPen(farmer);
        herds.farmerPens(view->List.of(pen));
        assertEquals(1,this.tick(herds,farmer,1).started());
        assertEquals(new ItemKey("minecraft:wheat_seeds"),this.core.inventory.held.get(farmer.actorId()));
        this.core.inventory.carry(farmer.actorId(),"minecraft:wheat_seeds",1);this.core.control.completeInteraction();
        this.tick(herds,farmer,2);
        assertEquals(2,this.core.control.interactions.size());
        assertTrue(this.core.inventory.transfers.isEmpty());
        assertTrue(this.core.mannequins.loadouts.isEmpty(),"no feed manufactured");
    }

    private VillagerAnimalPenStore.Plan mountPen(final VillagerResidentView farmer,final VillagerLivestockKind kind) {
        final var chicken=this.chickenPen(farmer);
        return new VillagerAnimalPenStore.Plan(chicken.id(),chicken.village(),chicken.world(),kind.entityType(),chicken.site(),chicken.fence(),chicken.gate(),true,Optional.empty());
    }
    private ai.epic.core.api.control.HorseTamingSnapshot mount(final UUID id,final VillagerLivestockKind kind,final boolean tamed,final Optional<UUID> owner) {
        final var at=this.animals.get(id);
        return new ai.epic.core.api.control.HorseTamingSnapshot(id,new ai.epic.core.api.WorldPosition(this.world.worldId(),"minecraft:overworld",at.x(),at.y(),at.z(),0F,0F),
            kind.entityType(),true,tamed,owner,0,100,List.of(),1L);
    }

    @Test void farmerBreedsItsTamedPennedHorsePairWithCarriedGoldenCarrots() {
        final var farmer=this.keeper("farmer");
        final var body=ai.epic.villagers.population.VillagerResidentDirectory.providerEntityId(farmer.snapshot());
        final UUID first=this.animal(VillagerLivestockKind.HORSE,2,true);final UUID second=this.animal(VillagerLivestockKind.HORSE,4,true);
        this.core.inventory.carry(farmer.actorId(),"minecraft:golden_carrot",2);
        final var herds=this.herds(true,this.storage());final var pen=this.mountPen(farmer,VillagerLivestockKind.HORSE);
        herds.farmerPens(view->List.of(pen));
        assertEquals(0,this.tick(herds,farmer,1).started(),"no native horse read, no feed");
        final var owner=new java.util.concurrent.atomic.AtomicReference<Optional<UUID>>(body);
        herds.mountReads(id->Optional.of(this.mount(id,VillagerLivestockKind.HORSE,true,owner.get())));
        assertEquals(1,this.tick(herds,farmer,1000).started());
        assertEquals(new ItemKey("minecraft:golden_carrot"),this.core.inventory.held.get(farmer.actorId()));
        assertEquals(EntityAction.USE_HELD_ITEM,this.core.control.interactions.getLast().action());
        assertTrue(Set.of(first,second).contains(this.core.control.interactions.getLast().target().orElseThrow()));
        owner.set(Optional.of(UUID.randomUUID()));this.core.inventory.carry(farmer.actorId(),"minecraft:golden_carrot",1);
        this.core.control.completeInteraction();this.tick(herds,farmer,1001);
        assertEquals(1,this.core.control.interactions.size(),"a parent another owner now holds is not fed");
        assertTrue(this.core.mannequins.loadouts.isEmpty(),"no feed manufactured");
    }

    @Test void farmerLeavesAFullMountPenAnUntamedHorseAndAPlayersHorseAlone() {
        final var farmer=this.keeper("farmer");
        final var body=ai.epic.villagers.population.VillagerResidentDirectory.providerEntityId(farmer.snapshot());
        this.animal(VillagerLivestockKind.HORSE,2,true);this.animal(VillagerLivestockKind.HORSE,4,true);
        this.core.inventory.carry(farmer.actorId(),"minecraft:golden_carrot",2);
        final var herds=this.herds(true,this.storage());final var pen=this.mountPen(farmer,VillagerLivestockKind.HORSE);
        herds.farmerPens(view->List.of(pen));
        herds.mountReads(id->Optional.of(this.mount(id,VillagerLivestockKind.HORSE,false,Optional.empty())));
        assertEquals(0,this.tick(herds,farmer,1).started(),"untamed");
        herds.mountReads(id->Optional.of(this.mount(id,VillagerLivestockKind.HORSE,true,Optional.of(UUID.randomUUID()))));
        assertEquals(0,this.tick(herds,farmer,1000).started(),"a player's or another village's horse");
        this.animal(VillagerLivestockKind.HORSE,3,false);this.animal(VillagerLivestockKind.HORSE,5,false);
        assertEquals(VillagerLivestockKind.MOUNT_PEN_LIMIT,this.animals.size());
        final var full=this.herds(true,this.storage());full.farmerPens(view->List.of(pen)); // a first survey that sees all four
        full.mountReads(id->Optional.of(this.mount(id,VillagerLivestockKind.HORSE,true,body)));
        assertEquals(0,this.tick(full,farmer,1).started(),"four already live in the pen");
        assertTrue(this.core.control.interactions.isEmpty());
    }

    @Test void farmerBreedsAnUnownedPennedCamelPairWithCactus() {
        final var farmer=this.keeper("farmer");
        this.animal(VillagerLivestockKind.CAMEL,2,true);this.animal(VillagerLivestockKind.CAMEL,4,true);
        this.core.inventory.carry(farmer.actorId(),"minecraft:cactus",2);
        final var herds=this.herds(true,this.storage());final var pen=this.mountPen(farmer,VillagerLivestockKind.CAMEL);
        herds.farmerPens(view->List.of(pen));
        herds.mountReads(id->Optional.of(this.mount(id,VillagerLivestockKind.CAMEL,true,Optional.of(UUID.randomUUID()))));
        assertEquals(0,this.tick(herds,farmer,1).started(),"a camel someone else owns");
        herds.mountReads(id->Optional.of(this.mount(id,VillagerLivestockKind.CAMEL,false,Optional.empty())));
        assertEquals(1,this.tick(herds,farmer,1000).started());
        assertEquals(new ItemKey("minecraft:cactus"),this.core.inventory.held.get(farmer.actorId()));
    }

    @Test void farmerDoesNotBreedWildAnimalsOrBorrowAnotherVillagesPen() {
        final var farmer=this.keeper("farmer");
        this.animal(VillagerLivestockKind.CHICKEN,2,true);this.animal(VillagerLivestockKind.CHICKEN,4,true);
        this.core.inventory.carry(farmer.actorId(),"minecraft:wheat_seeds",2);
        final var herds=this.herds(true,this.storage());
        assertEquals(0,this.tick(herds,farmer,1).started());
        final var original=this.chickenPen(farmer);
        final var foreign=new VillagerAnimalPenStore.Plan(original.id(),"foreign",original.world(),original.animal(),original.site(),original.fence(),original.gate(),true,Optional.empty());
        herds.farmerPens(view->List.of(foreign));
        assertEquals(0,this.tick(herds,farmer,1000).started());
        assertTrue(this.core.control.interactions.isEmpty());
    }

    @Test void freshAnimalAndClosedPenChecksApplyBeforeEachParentsFeed() {
        final var farmer=this.keeper("farmer");
        this.animal(VillagerLivestockKind.CHICKEN,2,true);this.animal(VillagerLivestockKind.CHICKEN,4,true);
        this.core.inventory.carry(farmer.actorId(),"minecraft:wheat_seeds",2);
        final var herds=this.herds(true,this.storage());final var pen=this.chickenPen(farmer);
        final var closed=new java.util.concurrent.atomic.AtomicBoolean(true);
        herds.farmerPens(view->closed.get() ? List.of(pen) : List.of());
        this.tick(herds,farmer,1);closed.set(false);this.core.control.completeInteraction();
        this.tick(herds,farmer,2);
        assertEquals(1,this.core.control.interactions.size(),"no second parent fed from stale closed-pen facts");
    }

    @Test void farmerFetchesOnlyTheActualPairsMissingFeed() {
        final var farmer=this.keeper("farmer");
        this.animal(VillagerLivestockKind.CHICKEN,2,true);this.animal(VillagerLivestockKind.CHICKEN,4,true);
        this.core.inventory.carry(farmer.actorId(),"minecraft:wheat_seeds",1);
        final var herds=this.herds(true,this.storage());final var pen=this.chickenPen(farmer);
        herds.farmerPens(view->List.of(pen));this.tick(herds,farmer,1);
        assertEquals(1,this.core.inventory.transfers.getLast().amount());
        assertEquals(new ItemKey("minecraft:wheat_seeds"),this.core.inventory.transfers.getLast().item());
    }

    @Test void replacementDoesNotInheritThePreviousFarmersHerdSession() {
        final var farmer=this.keeper("farmer");
        this.animal(VillagerLivestockKind.CHICKEN,2,true);this.animal(VillagerLivestockKind.CHICKEN,4,true);
        this.core.inventory.carry(farmer.actorId(),"minecraft:wheat_seeds",2);
        final var herds=this.herds(true,this.storage());final var pen=this.chickenPen(farmer);
        herds.farmerPens(view->List.of(pen));this.tick(herds,farmer,1);
        final var born=new ai.epic.villagers.population.VillagerResident(farmer.resident().owner(),UUID.randomUUID(),"Replacement",farmer.resident().scheduleKind(),99);
        final var replacement=new VillagerResidentView(born,farmer.snapshot(),farmer.world(),farmer.position(),farmer.phase(),false,farmer.villageKey(),farmer.villageCenter());
        herds.tick(2,VillagerResidentViews.capture(2,replacement),Set.of(),Set.of(),false);
        assertEquals(1,this.core.control.cancelledInteractions.size());
        assertTrue(herds.activeActorIds().isEmpty());
    }

    @Test void farmerDutyAndExistingBusyVetoesStillWin() {
        final var farmer=this.keeper("farmer");
        this.animal(VillagerLivestockKind.CHICKEN,2,true);this.animal(VillagerLivestockKind.CHICKEN,4,true);
        this.core.inventory.carry(farmer.actorId(),"minecraft:wheat_seeds",2);
        final var herds=this.herds(true,this.storage());final var pen=this.chickenPen(farmer);
        herds.farmerPens(view->List.of(pen));
        final var onDuty=new VillagerResidentView(farmer.resident(),farmer.snapshot(),farmer.world(),farmer.position(),farmer.phase(),true,farmer.villageKey(),farmer.villageCenter());
        assertEquals(0,this.tick(herds,onDuty,1).started());
        assertEquals(0,herds.tick(1000,VillagerResidentViews.capture(1000,farmer),Set.of(farmer.actorId()),Set.of(),true).started(),"hunger/alarm/other-owner busy input stays authoritative");
        assertTrue(this.core.control.interactions.isEmpty());
    }

    @Test void parentOutsideItsOwnPenIsNotFedFromAnOldSurvey() {
        final var farmer=this.keeper("farmer");
        final var far=this.animal(VillagerLivestockKind.CHICKEN,2,true);this.animal(VillagerLivestockKind.CHICKEN,4,true);
        this.core.inventory.carry(farmer.actorId(),"minecraft:wheat_seeds",2);
        final var herds=this.herds(true,this.storage());final var pen=this.chickenPen(farmer);
        herds.farmerPens(view->List.of(pen));this.tick(herds,farmer,1);
        this.animals.put(far,new VillagerAnimal(far,VillagerLivestockKind.CHICKEN,true,false,Optional.empty(),12,64,0.5,false, false, false));
        this.core.control.completeInteraction();this.tick(herds,farmer,2);
        assertEquals(1,this.core.control.interactions.size());
    }

    @Test void chickenPairCanUseDifferentActualNativeAcceptedSeeds() {
        final var farmer=this.keeper("farmer");
        this.animal(VillagerLivestockKind.CHICKEN,2,true);this.animal(VillagerLivestockKind.CHICKEN,4,true);
        this.core.inventory.carry(farmer.actorId(),"minecraft:melon_seeds",1);
        this.core.inventory.carry(farmer.actorId(),"minecraft:beetroot_seeds",1);
        final var herds=this.herds(true,this.storage());final var pen=this.chickenPen(farmer);
        herds.farmerPens(view->List.of(pen));this.tick(herds,farmer,1);
        assertEquals(new ItemKey("minecraft:melon_seeds"),this.core.inventory.held.get(farmer.actorId()));
        this.core.inventory.carry(farmer.actorId(),"minecraft:melon_seeds",0);this.core.control.completeInteraction();
        this.tick(herds,farmer,2);
        assertEquals(new ItemKey("minecraft:beetroot_seeds"),this.core.inventory.held.get(farmer.actorId()));
        assertTrue(this.core.inventory.transfers.isEmpty());
    }

    @Test
    void shearingCannotSendTheKeeperAfterPlayerOwnedOrUnclassifiedWool() {
        final var shepherd = this.keeper("shepherd");
        this.core.inventory.carry(shepherd.actorId(), "minecraft:shears", 1);
        final UUID sheep = this.sheep(6, true);
        final var herds = this.herds(true, this.storage());
        herds.dropOrigins(actor -> List.of(this.wool(UUID.randomUUID(), "player"), this.wool(UUID.randomUUID(), "other")));
        this.tick(herds, shepherd, 1);
        this.shorn(sheep);
        this.core.inventory.droppedItems.add(WHITE_WOOL);
        this.tick(herds, shepherd, 2);
        assertTrue(this.core.inventory.pickups.isEmpty());
    }

    @Test
    void woolPickupIsBoundToTheOriginalEligibleEntityAndRechecksItsOriginAtArrival() {
        final var shepherd = this.keeper("shepherd");
        this.core.inventory.carry(shepherd.actorId(), "minecraft:shears", 1);
        final UUID sheep = this.sheep(6, true);
        final var herds = this.herds(true, this.storage());
        final UUID playerWool = UUID.randomUUID(), shornWool = UUID.randomUUID();
        final var observed = new java.util.ArrayList<>(List.of(this.wool(playerWool, "player"), this.wool(shornWool, "none")));
        herds.dropOrigins(actor -> List.copyOf(observed));
        this.tick(herds, shepherd, 1);
        this.shorn(sheep);
        this.core.inventory.droppedItems.add(WHITE_WOOL);
        this.tick(herds, shepherd, 2);
        assertEquals(Optional.of(shornWool), this.core.inventory.pickups.getLast().exactItemEntity());
        assertTrue(herds.allowsLivestockPickup(shepherd.snapshot().providerKey(), shornWool,false));
        assertFalse(herds.allowsLivestockPickup(shepherd.snapshot().providerKey(), shornWool, true), "Native owner lock appeared during approach.");
        observed.set(1,this.wool(shornWool,"player"));
        assertFalse(herds.allowsLivestockPickup(shepherd.snapshot().providerKey(), shornWool,false));
        assertTrue(herds.allowsLivestockPickup(shepherd.snapshot().providerKey(), playerWool,false));
    }

    @Test
    void aStoppedShepherdsDrainingWoolPickupStillRefusesPlayerWoolAtTheNativeEvent() {
        final var shepherd = this.keeper("shepherd");
        this.core.inventory.carry(shepherd.actorId(), "minecraft:shears", 1);
        final UUID sheep = this.sheep(6, true);
        final var herds = this.herds(true, this.storage());
        final UUID shornWool = UUID.randomUUID();
        final var observed = new java.util.ArrayList<>(List.of(this.wool(shornWool, "none")));
        herds.dropOrigins(actor -> List.copyOf(observed));
        this.tick(herds, shepherd, 1);
        this.shorn(sheep);
        this.core.inventory.droppedItems.add(WHITE_WOOL);
        this.tick(herds, shepherd, 2);
        final var body = shepherd.snapshot().providerKey();
        assertTrue(herds.allowsLivestockPickup(body, shornWool, false));
        this.core.inventory.committing = true;
        assertTrue(herds.preempt(shepherd.actorId(), 3));
        assertFalse(herds.allowsLivestockPickup(body, shornWool, false), "a stopped pickup is still draining at Core");
        observed.set(0, this.wool(shornWool, "player"));
        final var mannequin = ai.epic.villagers.VillagerWorldFixture.nativeEntity(org.bukkit.entity.LivingEntity.class,
            UUID.fromString(body.value()), org.bukkit.entity.EntityType.MANNEQUIN);
        final var groundWool = ai.epic.villagers.VillagerWorldFixture.nativeEntity(org.bukkit.entity.Item.class, shornWool,
            org.bukkit.entity.EntityType.ITEM);
        final var nativePickup = new org.bukkit.event.entity.EntityPickupItemEvent(mannequin, groundWool, 0);
        herds.onLivestockPickup(nativePickup);
        assertTrue(nativePickup.isCancelled(), "the listener still guards the original body and wool after the stop");
    }

    private ai.epic.core.api.perception.VisibleEntityFact wool(final UUID id, final String origin) {
        return new ai.epic.core.api.perception.VisibleEntityFact(id, Optional.empty(), "minecraft:item",
            VillagerCoreApiFixture.position(6,64,0), Optional.empty(), Map.of("item",WHITE_WOOL.value(),"thrower",origin), false);
    }

    @Test
    void shearsReadySheepGathersTheWoolAndStoresIt() {
        final VillagerResidentView shepherd = this.keeper("shepherd");
        this.core.inventory.carry(shepherd.actorId(), WHITE_WOOL.value(), 30);
        this.core.inventory.carry(shepherd.actorId(), "minecraft:shears", 1);
        final UUID near = this.sheep(6.0D, true);
        final UUID far = this.sheep(12.0D, true);
        final VillagerHerdWorkCoordinator herds = this.herds(true, this.storage());

        assertEquals(1, this.tick(herds, shepherd, 1L).started());
        assertTrue(this.core.mannequins.loadouts.isEmpty());
        assertEquals(EntityAction.USE_HELD_ITEM, this.core.control.interactions.getLast().action());
        assertEquals(Optional.of(near), this.core.control.interactions.getLast().target());

        this.shorn(near);
        this.tick(herds, shepherd, 2L);
        assertEquals(Optional.of(far), this.core.control.interactions.getLast().target());
        this.shorn(far);
        this.core.inventory.droppedItems.add(WHITE_WOOL);
        final UUID wool = UUID.randomUUID();
        herds.dropOrigins(actor -> this.core.inventory.droppedItems.contains(WHITE_WOOL)
            ? List.of(this.wool(wool, "none")) : List.of());
        this.tick(herds, shepherd, 3L);
        assertEquals(WHITE_WOOL, this.core.inventory.pickups.getLast().preferredItem().orElseThrow());

        this.core.inventory.completePickup(4);
        this.core.inventory.droppedItems.remove(WHITE_WOOL);
        this.tick(herds, shepherd, 4L);
        assertEquals(WHITE_WOOL, this.core.inventory.transfers.getLast().item());
        assertEquals(34, this.core.inventory.transfers.getLast().amount());
        assertEquals(ContainerTransferDirection.DEPOSIT, this.core.inventory.transfers.getLast().direction());
        this.core.inventory.completeTransfer();
        this.tick(herds, shepherd, 5L);

        assertTrue(herds.activeActorIds().isEmpty());
        assertEquals(0, this.core.inventory.count(shepherd.actorId(), WHITE_WOOL.value()));
    }

    @Test
    void aWeaverWithShearsShearsAReadySheepStoresTheWoolAndBreedsNone() {
        // "Weavers shear too": "A weaver shears ready sheep near its village, as a shepherd does, with
        // shears it gets like any other tool, and the wool goes to the village chest."
        final VillagerResidentView weaver = this.keeper("weaver");
        this.core.inventory.carry(weaver.actorId(), WHITE_WOOL.value(), VillagerHerdSessionRunner.WOOL_DEPOSIT_THRESHOLD - 1);
        final UUID ready = this.sheep(6.0D, true);
        final VillagerHerdWorkCoordinator herds = this.herds(true, this.storage());

        assertEquals(0, this.tick(herds, weaver, 1L).started(), "a sheep is ready, but it carries no shears and wishes for them");
        assertTrue(this.core.control.interactions.isEmpty());
        assertTrue(herds.activeActorIds().isEmpty());

        this.core.inventory.carry(weaver.actorId(), "minecraft:shears", 1);
        assertEquals(1, this.tick(herds, weaver, 1_000L).started());
        assertEquals(new ItemKey("minecraft:shears"), this.core.inventory.held.get(weaver.actorId()));
        assertEquals(EntityAction.USE_HELD_ITEM, this.core.control.interactions.getLast().action());
        assertEquals(Optional.of(ready), this.core.control.interactions.getLast().target());
        this.shorn(ready);
        this.core.inventory.droppedItems.add(WHITE_WOOL);
        final UUID wool = UUID.randomUUID();
        herds.dropOrigins(actor -> this.core.inventory.droppedItems.contains(WHITE_WOOL)
            ? List.of(this.wool(wool, "none")) : List.of());
        this.tick(herds, weaver, 1_001L);
        assertEquals(WHITE_WOOL, this.core.inventory.pickups.getLast().preferredItem().orElseThrow());
        this.core.inventory.completePickup(1);
        this.core.inventory.droppedItems.remove(WHITE_WOOL);
        this.tick(herds, weaver, 1_002L);
        assertEquals(WHITE_WOOL, this.core.inventory.transfers.getLast().item());
        assertEquals(VillagerHerdSessionRunner.WOOL_DEPOSIT_THRESHOLD, this.core.inventory.transfers.getLast().amount(),
            "the wool goes to the village chest as a shepherd's does, once it carries eight");
        assertEquals(8, VillagerHerdSessionRunner.WOOL_DEPOSIT_THRESHOLD);
        assertEquals(ContainerTransferDirection.DEPOSIT, this.core.inventory.transfers.getLast().direction());
        this.core.inventory.completeTransfer();
        this.tick(herds, weaver, 1_003L);
        assertTrue(herds.activeActorIds().isEmpty());

        // Two adults able to breed and a small herd: a shepherd would fetch wheat and feed them; a weaver only shears.
        this.animals.clear();
        this.animal(VillagerLivestockKind.SHEEP, 5.0D, true);
        this.animal(VillagerLivestockKind.SHEEP, 7.0D, true);
        final int transfers = this.core.inventory.transfers.size();
        final VillagerHerdWorkCoordinator pair = this.herds(true, this.storage());
        assertEquals(0, this.tick(pair, weaver, 1L).started());
        assertEquals(transfers, this.core.inventory.transfers.size(), "no wheat is taken from the chests");
        final VillagerResidentView shepherd = VillagerResidentViews.view(
            this.world, 6, "shepherd", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        this.core.actors.register(shepherd.snapshot());
        assertEquals(1, this.tick(pair, shepherd, 1L).started(), "the shepherd's breeding stays as it was");
        assertEquals(WHEAT, this.core.inventory.transfers.getLast().item());
        assertEquals(ContainerTransferDirection.WITHDRAW, this.core.inventory.transfers.getLast().direction());
    }

    @Test
    void noKeeperGoesToAnAnimalInTheWaterAtALakesEdgeOrFarBelowTheVillage() {
        // Minds, as director, 2026-11-15: no walking owner leaves the band; animals wander downhill to water.
        final VillagerResidentView shepherd = this.keeper("shepherd");
        this.core.inventory.carry(shepherd.actorId(), "minecraft:shears", 1);
        final UUID swimming = UUID.randomUUID();
        this.animals.put(swimming, new VillagerAnimal(swimming, VillagerLivestockKind.SHEEP, false, true, Optional.of(WHITE_WOOL), 5.0D, 64.0D, 0.5D, true, false, false));
        final UUID below = UUID.randomUUID();
        this.animals.put(below, new VillagerAnimal(below, VillagerLivestockKind.SHEEP, false, true, Optional.of(WHITE_WOOL), 6.0D, 64.0D - 13.0D, 0.5D, false, false, false));
        final UUID onTheBank = this.sheep(7.0D, true);
        this.water.add("8,1");
        final UUID dry = this.sheep(12.0D, true);
        final VillagerHerdWorkCoordinator herds = this.herds(true, this.storage());

        assertEquals(1, this.tick(herds, shepherd, 1L).started());
        assertEquals(Optional.of(dry), this.core.control.interactions.getLast().target(),
            "only the dry sheep at the village's level, not the nearer one on a lake's bank " + onTheBank);
        this.shorn(dry);
        this.tick(herds, shepherd, 2L);
        assertEquals(1, this.core.control.interactions.size(), "nor the others afterwards");
    }

    @Test
    void breedsASmallHerdWithFeedFromTheVillageStorage() {
        final VillagerResidentView rancher = this.keeper("rancher");
        final UUID first = this.cow(5.0D, true);
        final UUID second = this.cow(7.0D, true);
        final VillagerHerdWorkCoordinator herds = this.herds(true, this.storage());

        assertEquals(1, this.tick(herds, rancher, 1L).started());
        assertEquals(ContainerTransferDirection.WITHDRAW, this.core.inventory.transfers.getLast().direction());
        assertEquals(WHEAT, this.core.inventory.transfers.getLast().item());
        assertTrue(this.core.control.interactions.isEmpty());
        this.core.inventory.completeTransfer();
        this.tick(herds, rancher, 2L);

        assertEquals(Optional.of(first), this.core.control.interactions.getLast().target());
        assertEquals(WHEAT, this.core.inventory.held.get(rancher.actorId()));
        this.fedInLove(first);
        this.tick(herds, rancher, 3L);
        assertEquals(Optional.of(second), this.core.control.interactions.getLast().target());
        this.fedInLove(second);
        this.tick(herds, rancher, 4L);

        assertTrue(herds.activeActorIds().isEmpty());
        assertEquals(2, this.core.control.interactions.size());
    }

    @Test
    void leavesAFullHerdAndPetsAlone() {
        final VillagerResidentView swineherd = this.keeper("swineherd");
        this.core.inventory.carry(swineherd.actorId(), "minecraft:carrot", 5);
        for (int index = 0; index < VillagerHerdWorkCoordinator.MAX_HERD; index++) {
            this.animal(VillagerLivestockKind.PIG, 5.0D + index, true);
        }
        final VillagerHerdWorkCoordinator full = this.herds(true, this.storage());
        assertEquals(0, this.tick(full, swineherd, 1L).started());

        this.animals.clear();
        this.animal(VillagerLivestockKind.PIG, 5.0D, false);
        this.animal(VillagerLivestockKind.PIG, 6.0D, false);
        this.animal(VillagerLivestockKind.PIG, 7.0D, true);
        final VillagerHerdWorkCoordinator pets = this.herds(true, this.storage());
        assertEquals(0, this.tick(pets, swineherd, 1L).started());
        assertTrue(this.core.control.interactions.isEmpty());
    }

    @Test
    void staysIdleWhileLivestockWorkIsDisabled() {
        final VillagerResidentView shepherd = this.keeper("shepherd");
        this.sheep(6.0D, true);
        final VillagerHerdWorkCoordinator herds = this.herds(false, this.storage());

        assertEquals(0, this.tick(herds, shepherd, 1L).started());
        assertTrue(this.core.control.interactions.isEmpty());
    }

    @Test
    void aPreemptedKeepersInteractionIsCancelledInCoreAndFreesItAtOnce() {
        final VillagerResidentView shepherd = this.keeper("shepherd");
        this.core.inventory.carry(shepherd.actorId(), "minecraft:shears", 1);
        this.sheep(6.0D, true);
        final VillagerHerdWorkCoordinator herds = this.herds(true, this.storage());
        this.tick(herds, shepherd, 1L);
        assertEquals(Set.of(shepherd.actorId()), herds.carriedActorIds());

        assertTrue(herds.preempt(shepherd.actorId(), 2L));
        assertEquals(1, this.core.control.cancelledInteractions.size(), "the shearing is cancelled in Core (API 2.104)");
        assertTrue(herds.activeActorIds().isEmpty());
        assertTrue(herds.carriedActorIds().isEmpty());
    }

    private VillagerHerdWorkCoordinator herds(final boolean enabled, final VillagerVillageFeatureCatalog features) {
        this.core.capabilities.enable(ActorCapability.ENTITY_INTERACTION);
        this.core.capabilities.enable(ActorCapability.ITEM_PICKUP);
        final VillagerHerdSurvey survey = new VillagerHerdSurvey(new VillagerHerdSurvey.HerdReader() {
            @Override
            public List<VillagerAnimal> animals(final World w, final Location center, final double radius) {
                return List.copyOf(VillagerHerdWorkCoordinatorTest.this.animals.values());
            }

            @Override
            public Optional<VillagerAnimal> animal(final World w, final UUID entityId) {
                return Optional.ofNullable(VillagerHerdWorkCoordinatorTest.this.animals.get(entityId));
            }
        }, new VillagerLevelWay(new VillagerQuarrySites.Ground() {
            @Override
            public Optional<Integer> surface(final World w, final int x, final int z) {
                return Optional.of(63);
            }

            @Override
            public Optional<String> key(final World w, final int x, final int y, final int z) {
                return Optional.of(VillagerHerdWorkCoordinatorTest.this.water.contains(x + "," + z) ? "minecraft:water" : "minecraft:grass_block");
            }
        }));
        final VillagerHerdWorkCoordinator herds = new VillagerHerdWorkCoordinator(
            enabled, this.core.control, this.core.inventory, this.core.capabilities,
            this.core.workOutcomes(), survey, features
        );
        herds.cullingAnimals((w,p)->List.of());
        herds.eggs(new VillagerFarmProducts.EggReader() {
            public List<VillagerFarmProducts.Egg> eggs(World w,VillagerAnimalPenStore.Plan p) { return List.of(); }
            public Optional<VillagerFarmProducts.Egg> read(World w,UUID id) { return Optional.empty(); }
        });
        herds.observe("village-a", this.world.world(), this.world.location(8.0D, 64.0D, 0.0D));
        return herds;
    }

    private VillagerVillageFeatureCatalog storage() {
        final VillagerVillageFeatureCatalog features = new VillagerVillageFeatureCatalog(
            (kind, w, x, y, z) -> new Location(w, x + 0.5D, y, z + 1.5D)
        );
        features.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 3, 64, 6)
        ), 0L);
        return features;
    }

    private VillagerResidentView keeper(final String role) {
        final VillagerResidentView view = VillagerResidentViews.view(
            this.world, 4, role, VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
        );
        this.core.actors.register(view.snapshot());
        return view;
    }

    private VillagerHerdWorkCoordinator.HerdSummary tick(
        final VillagerHerdWorkCoordinator herds,
        final VillagerResidentView keeper,
        final long tick
    ) {
        return herds.tick(tick, VillagerResidentViews.capture(tick, keeper), Set.of(), Set.of(), true);
    }

    private UUID sheep(final double x, final boolean ready) {
        final UUID id = UUID.randomUUID();
        this.animals.put(id, new VillagerAnimal(id, VillagerLivestockKind.SHEEP, false, ready, Optional.of(WHITE_WOOL), x, 64.0D, 0.5D, false, false, false));
        return id;
    }

    private UUID cow(final double x, final boolean breedable) {
        return this.animal(VillagerLivestockKind.COW, x, breedable);
    }

    private UUID animal(final VillagerLivestockKind kind, final double x, final boolean breedable) {
        final UUID id = UUID.randomUUID();
        this.animals.put(id, new VillagerAnimal(id, kind, breedable, false, Optional.empty(), x, 64.0D, 0.5D, false, false, false));
        return id;
    }

    /** Records a shearing Core completed. */
    private void shorn(final UUID sheep) {
        final VillagerAnimal before = this.animals.get(sheep);
        this.animals.put(sheep, new VillagerAnimal(sheep, before.kind(), false, false, before.wool(), before.x(), before.y(), before.z(), before.wet(), false, false));
        this.core.control.completeInteraction();
    }

    /** Records a feeding Core completed: the animal is in love and the feed is spent. */
    private void fedInLove(final UUID animal) {
        final VillagerAnimal before = this.animals.get(animal);
        this.animals.put(animal, new VillagerAnimal(animal, before.kind(), false, false, before.wool(), before.x(), before.y(), before.z(), before.wet(), false, false));
        final ai.epic.core.api.actor.ActorId actor = this.core.control.interactions.getLast().actorId();
        this.core.inventory.carry(actor, WHEAT.value(), this.core.inventory.count(actor, WHEAT.value()) - 1);
        this.core.control.completeInteraction();
    }
}
