package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;
import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.*;
import java.util.*;
import org.junit.jupiter.api.Test;

/** Checks the actual ingredient and meal gates for optional farm cake, including custom wishlist failure. */
final class VillagerFarmCakesTest {
    final VillagerWorldFixture world=new VillagerWorldFixture();
    final VillagerResidentView farmer=VillagerResidentViews.view(world,4,"farmer",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
    final VillagerResidentCapture capture=VillagerResidentViews.capture(1,farmer);
    Map<ItemKey,Integer> bill() {
        final var bill=new HashMap<ItemKey,Integer>();
        bill.put(new ItemKey("minecraft:milk_bucket"),3);bill.put(new ItemKey("minecraft:brown_egg"),1);
        bill.put(new ItemKey("minecraft:wheat"),3);bill.put(new ItemKey("minecraft:sugar_cane"),2);
        bill.put(new ItemKey("minecraft:bread"),4);return bill;
    }
    @Test void completeRealBillCanBakeButAnEmptyBucketCannotStandForMilk() {
        final var bill=bill();assertTrue(VillagerFarmCakes.ready(farmer,capture,bill,id -> true));
        bill.remove(new ItemKey("minecraft:milk_bucket"));bill.put(new ItemKey("minecraft:bucket"),3);
        assertFalse(VillagerFarmCakes.ready(farmer,capture,bill,id -> true));
    }
    @Test void hungerAndUnknownNeighbourNeedsKeepWheatForOrdinaryFood() {
        final var need=new VillagerWish(VillagerWishKind.NEED,VillagerWishPurpose.FOOD,List.of(new ItemKey("minecraft:bread")),4,0,"hungry");
        assertFalse(VillagerFarmCakes.ready(farmer,capture,bill(),VillagerFarmCakes.observedMeals(id -> ApiResult.success(List.of(need)))));
        assertFalse(VillagerFarmCakes.ready(farmer,capture,bill(),VillagerFarmCakes.observedMeals(id -> ApiResult.failure(ApiOutcome.UNAVAILABLE,"unknown","unknown"))));
        final var bill=bill();bill.remove(new ItemKey("minecraft:bread"));
        assertFalse(VillagerFarmCakes.ready(farmer,capture,bill,id -> true));
    }
    @Test void noCakeStockpileOrDutyOverrideAndNoNewInputIsGranted() {
        final var bill=bill();bill.put(VillagerFarmCakes.CAKE,1);
        assertFalse(VillagerFarmCakes.ready(farmer,capture,bill,id -> true));
        final var duty=new VillagerResidentView(farmer.resident(),farmer.snapshot(),farmer.world(),farmer.position(),farmer.phase(),true,farmer.villageKey(),farmer.villageCenter());
        assertFalse(VillagerFarmCakes.ready(duty,capture,bill(),id -> true));
        final var copy=Map.copyOf(bill);VillagerFarmCakes.ready(farmer,capture,bill,id -> true);assertEquals(copy,bill);
    }
}
