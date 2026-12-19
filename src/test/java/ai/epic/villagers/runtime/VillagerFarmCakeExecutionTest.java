package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.*;
import java.util.*;
import java.time.Instant;
import java.util.function.Function;
import java.util.logging.Logger;
import org.bukkit.World;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/** Exercises crop-farmer cake selection with observed village meal policy and scripted Core crafts and storage. */
final class VillagerFarmCakeExecutionTest {
    final VillagerCoreApiFixture core=new VillagerCoreApiFixture();
    final VillagerWorldFixture world=new VillagerWorldFixture();
    final VillagerResidentView farmer=VillagerResidentViews.view(world,4,"farmer",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
    final VillagerResidentView baker=VillagerResidentViews.view(world,5,"baker",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
    final VillagerResidentCapture capture=VillagerResidentViews.capture(1,farmer,baker);
    final VillagerVillageFeatureCatalog catalog=new VillagerVillageFeatureCatalog((kind,w,x,y,z)->new Location(w,x,y,z));
    boolean hungry;

    VillagerCrafting crafting() {
        return crafting(id -> ApiResult.success(hungry ? List.of(new VillagerWish(VillagerWishKind.NEED,
            VillagerWishPurpose.FOOD,List.of(new ItemKey("minecraft:bread")),4,0,"hungry")) : List.of()));
    }

    VillagerCrafting crafting(Function<ActorId, ApiResult<List<VillagerWish>>> wishes) {
        catalog.observe(farmer.villageKey(),world.world(),List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION,world.worldId(),20,64,0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE,world.worldId(),3,64,6)),0);
        return new VillagerCrafting(core.inventory,VillagerCraftFixture.dispatch(core),core.worldActions,core.capabilities,core.workOutcomes(),catalog,
            new VillagerWorkstationBlocks(new VillagerWorkstationBlocks.Cells() {
                public Optional<String> key(World w,int x,int y,int z) { return Optional.of(x==21 && y==64 && z==0 ? "minecraft:crafting_table" : y<64 ? "minecraft:dirt" : "minecraft:air"); }
                public boolean solid(World w,int x,int y,int z) { return y<64; }
            }), wishes,
            id->{},Instant::now,Logger.getLogger("test"));
    }
    void bill() {
        for(var item:Map.of("milk_bucket",3,"brown_egg",1,"wheat",3,"sugar",2,"bread",4).entrySet()) {
            core.inventory.carry(farmer.actorId(),"minecraft:"+item.getKey(),item.getValue());
        }
    }
    @Test void farmerWithVillageBakerUsesNormalCraftAndStoresRealCakeKeepingBuckets() {
        bill();final var work=crafting();work.tick(1,capture,Set.of(),Set.of());
        assertEquals(1,core.inventory.crafts.size());assertEquals(farmer.actorId(),core.inventory.crafts.getFirst().actorId());
        assertEquals("minecraft:cake",core.inventory.crafts.getFirst().recipe().value());
        core.inventory.completeCraft(Map.of("minecraft:milk_bucket",-3,"minecraft:sugar",-2,"minecraft:brown_egg",-1,
            "minecraft:wheat",-3,"minecraft:cake",1,"minecraft:bucket",3));
        work.tick(41,capture,Set.of(),Set.of());
        final var stored=core.inventory.transfers.getLast();assertEquals(ContainerTransferDirection.DEPOSIT,stored.direction());
        assertEquals(VillagerFarmCakes.CAKE,stored.item());assertEquals(1,stored.amount());
        assertEquals(3,core.inventory.count(farmer.actorId(),"minecraft:bucket"));
        core.inventory.completeTransfer();work.tick(81,capture,Set.of(),Set.of());
        assertEquals(1,core.inventory.crafts.size(),"no recreated ingredients or duplicate cake");
    }
    @Test void busyAlarmAndRealFoodNeedEachPreventOptionalCake() {
        bill();final var work=crafting();work.tick(1,capture,Set.of(),Set.of(farmer.actorId()));assertTrue(core.inventory.crafts.isEmpty());
        work.tick(41,capture,Set.of(farmer.villageKey()),Set.of());assertTrue(core.inventory.crafts.isEmpty());
        hungry=true;work.tick(81,capture,Set.of(),Set.of());assertTrue(core.inventory.crafts.isEmpty());
    }
    @Test void actualCakeOrderWaitsForObservedMealsAndRechecksThemAfterItsNativeSugarStep() {
        bill();
        core.inventory.carry(farmer.actorId(), "minecraft:sugar", 0);
        core.inventory.carry(farmer.actorId(), "minecraft:sugar_cane", 2);
        core.inventory.carry(baker.actorId(), "minecraft:bread", 4);
        final var wishes = new VillagerWishlists(core.inventory, actor -> true);
        final var work = crafting();
        work.cakeMeals(wishes::foodNeedsCovered);
        work.tick(1, capture, Set.of(), Set.of());
        assertTrue(core.inventory.crafts.isEmpty(), "neither resident has an observed meal yet");
        wishes.tick(1, capture);
        work.tick(41, capture, Set.of(), Set.of());
        assertEquals("minecraft:sugar_from_sugar_cane", core.inventory.crafts.getFirst().recipe().value());
        core.inventory.completeCraft(Map.of("minecraft:sugar_cane", -2, "minecraft:sugar", 2));
        core.inventory.carry(baker.actorId(), "minecraft:bread", 0);
        wishes.tick(1 + VillagerWishlists.REFRESH_TICKS, capture);
        work.tick(1 + VillagerWishlists.REFRESH_TICKS, capture, Set.of(), Set.of());
        assertEquals(1, core.inventory.crafts.size());
        assertTrue(work.activeActorIds().isEmpty(), "the fresh meal need supersedes this optional cake");
        assertEquals(3, core.inventory.count(farmer.actorId(), "minecraft:milk_bucket"));
    }

    @Test void soleFarmerWithItsObservedMealReserveChoosesOneCakeBeforeSurplusBread() {
        var home = VillagerResidentViews.capture(1, farmer);
        var wishes = new VillagerWishlists(core.inventory, farmer.actorId()::equals);
        var work = crafting(wishes::wishes);
        work.cakeMeals(wishes::foodNeedsCovered);
        var stock = Map.of("milk_bucket", 3, "egg", 1, "sugar", 2, "wheat", 3, "bread", 4);
        stock.forEach((item, count) -> core.inventory.carry(farmer.actorId(), "minecraft:" + item, count));

        wishes.tick(1, home);
        assertTrue(wishes.foodNeedsCovered(farmer.actorId()));
        work.tick(1, home, Set.of(), Set.of());

        assertEquals(1, core.inventory.crafts.size());
        var request = core.inventory.crafts.getFirst();
        assertEquals("minecraft:cake", request.recipe().value());
        assertEquals(farmer.actorId(), request.actorId());
        assertTrue(request.craftingTable().isPresent());
    }

    @Test void cakeOrderCanBePreemptedWithoutCreatingAnyCake() {
        bill();final var work=crafting();work.tick(1,capture,Set.of(),Set.of());
        assertTrue(work.preempt(farmer.actorId(),2));assertEquals(1,core.inventory.cancelled.size());
        assertTrue(work.activeActorIds().isEmpty());assertEquals(0,core.inventory.count(farmer.actorId(),"minecraft:cake"));
    }
    @Test void foodNeedAppearingAfterNativeSugarStepStopsTheOptionalCake() {
        bill();core.inventory.carry(farmer.actorId(),"minecraft:sugar",0);core.inventory.carry(farmer.actorId(),"minecraft:sugar_cane",2);
        final var work=crafting();work.tick(1,capture,Set.of(),Set.of());
        assertEquals("minecraft:sugar_from_sugar_cane",core.inventory.crafts.getFirst().recipe().value());
        core.inventory.completeCraft(Map.of("minecraft:sugar_cane",-2,"minecraft:sugar",2));
        hungry=true;work.tick(41,capture,Set.of(),Set.of());
        assertEquals(1,core.inventory.crafts.size());assertTrue(work.activeActorIds().isEmpty());
        assertEquals(3,core.inventory.count(farmer.actorId(),"minecraft:milk_bucket"));
        assertEquals(0,core.inventory.count(farmer.actorId(),"minecraft:cake"));
    }

}
