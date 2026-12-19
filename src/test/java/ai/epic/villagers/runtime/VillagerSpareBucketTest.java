package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Verifies that the spare bucket waits for known storage and resident demand. */
final class VillagerSpareBucketTest {
    @Test
    void aKeeperWaitsForAnObservedNeighbourBeforeStoringItsBucket() {
        var world = new VillagerWorldFixture();
        var keeper = VillagerResidentViews.view(world, 0, "carpenter", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        var farmer = VillagerResidentViews.view(world, 1, "farmer", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        var capture = VillagerResidentViews.capture(1L, keeper, farmer);
        var carried = Map.of(VillagerSpareBucket.BUCKET, 1);
        var spare = new VillagerSpareBucket();
        var need = new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(VillagerSpareBucket.BUCKET), 1, 0, "dry farm needs a bucket");

        assertFalse(spare.stores(keeper, capture, carried,
            id -> ApiResult.failure(ApiOutcome.NOT_FOUND, "body_unobserved", "fixture"), 1L));
        assertFalse(spare.stores(keeper, capture, carried, id -> ApiResult.success(List.of(need)), 2L));
        assertTrue(spare.stores(keeper, capture, carried, id -> ApiResult.success(List.of()), 3L));
    }

    @Test
    void unavailableStorageDoesNotStartOrStoreASpareBucket() {
        var world = new VillagerWorldFixture();
        var keeper = VillagerResidentViews.view(world, 0, "carpenter", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        var capture = VillagerResidentViews.capture(1L, keeper);
        var spare = new VillagerSpareBucket();
        var iron = Map.of(VillagerSpareBucket.IRON_INGOT, 3);
        var bucket = Map.of(VillagerSpareBucket.BUCKET, 1);

        spare.stock((view, item) -> Integer.MAX_VALUE);
        assertTrue(spare.wish(keeper, capture, iron, 1L).isEmpty());
        assertFalse(spare.stores(keeper, capture, bucket, id -> ApiResult.success(List.of()), 1L));

        spare.stock((view, item) -> item.equals(VillagerSpareBucket.WATER_BUCKET) ? 1 : 0);
        assertTrue(spare.wish(keeper, capture, iron, 2L).isEmpty());
        assertFalse(spare.stores(keeper, capture, bucket, id -> ApiResult.success(List.of()), 2L));

        spare.stock((view, item) -> item.equals(VillagerSpareBucket.IRON_INGOT) ? Integer.MAX_VALUE : 0);
        assertTrue(spare.wish(keeper, capture, iron, 3L).isPresent());
        assertTrue(spare.stores(keeper, capture, bucket, id -> ApiResult.success(List.of()), 3L));
    }

    @Test
    void anUnobservedTravellerFromAnotherVillageDoesNotBlockTheLocalDeposit() {
        var world = new VillagerWorldFixture();
        var keeper = VillagerResidentViews.view(world, 0, "carpenter", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        var visitor = VillagerResidentViews.view(world, 1, "farmer", VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE, false);
        var traveller = new VillagerResidentView(visitor.resident(), visitor.snapshot(), visitor.world(),
            visitor.position(), visitor.phase(), false, "village-b", visitor.villageCenter());
        var capture = VillagerResidentViews.capture(1L, keeper, traveller);
        assertTrue(new VillagerSpareBucket().stores(keeper, capture, Map.of(VillagerSpareBucket.BUCKET, 1),
            id -> { throw new AssertionError("Unrelated village wishlist was read"); }, 1L));
    }
}
