package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerVisitId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerTraderLoads} against Core fakes: a withdrawal that Core completes is added to what
 * the trip carries, after a settle time in which nothing else is asked; unloading queues for the village's chest
 * everything the trader holds beyond what it carried of its own before the trip, and {@code villageGoods} names
 * what of it is still held; a deposit that ends without its goods is to be worked out again; and a trip stored
 * before its own goods were kept puts back no more than it loaded.
 */
final class VillagerTraderLoadsTest {
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    private static final ItemKey BUCKET = new ItemKey("minecraft:bucket");

    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
        (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D)
    );
    private final VillagerResidentView merchant = VillagerResidentViews.view(
        this.world, 4, "merchant", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final List<VillagerTraderTrip> saved = new ArrayList<>();
    private final VillagerTraderLoads loads = new VillagerTraderLoads(
        this.core.inventory, this.core.workOutcomes(), this.catalog, Logger.getLogger("test"), this.saved::add);

    VillagerTraderLoadsTest() {
        this.catalog.observe(this.merchant.villageKey(), this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)), 0L);
    }

    @Test
    void aCompletedWithdrawalIsCarriedAfterASettleTime() {
        final VillagerTraderTrip trip = this.trip();
        final VillagerTraderTrip.Step step = new VillagerTraderTrip.Step(this.chest(), BREAD, 64);
        assertTrue(this.loads.transferred(trip, 0L, true), "nothing pending");
        this.loads.transfer(trip, this.merchant, step, ContainerTransferDirection.WITHDRAW, 0L);
        assertEquals(1, this.core.inventory.transfers.size());
        assertFalse(this.loads.transferred(trip, 10L, true), "Core has not ended it");
        this.core.inventory.completeTransfer();
        assertTrue(this.loads.transferred(trip, 20L, true));
        assertEquals(Map.of(BREAD, 64), trip.carried);
        assertEquals(List.of(trip), this.saved);
        assertFalse(this.loads.transferred(trip, 20L + VillagerTravellingTraders.SETTLE_TICKS - 1L, true), "the road waits a moment");
        assertTrue(this.loads.transferred(trip, 20L + VillagerTravellingTraders.SETTLE_TICKS, true));
    }

    @Test
    void unloadingQueuesWhatIsTheVillagesAndKeepsWhatWasItsOwn() {
        final VillagerTraderTrip trip = this.trip();
        trip.before = Map.of(BREAD, 2);
        trip.carried.put(BREAD, 64);
        trip.wanted.put(BUCKET, 1);
        this.core.inventory.carry(this.merchant.actorId(), "minecraft:bread", 40);
        this.core.inventory.carry(this.merchant.actorId(), "minecraft:bucket", 1);
        this.core.inventory.carry(this.merchant.actorId(), "minecraft:emerald", 3);
        this.loads.unloading(trip, 0L);
        assertEquals(VillagerTraderTrip.Phase.UNLOADING, trip.phase);
        assertEquals(List.of(
            new VillagerTraderTrip.Step(this.chest(), BREAD, 38),
            new VillagerTraderTrip.Step(this.chest(), BUCKET, 1),
            new VillagerTraderTrip.Step(this.chest(), new ItemKey("minecraft:emerald"), 3)), List.copyOf(trip.queue));
        assertEquals(Map.of(BREAD, 38), this.loads.villageGoods(trip));

        // A deposit that ends without its goods is worked out again.
        this.loads.transfer(trip, this.merchant, trip.queue.poll(), ContainerTransferDirection.DEPOSIT, 0L);
        this.core.inventory.failTransfer("navigation_failed");
        assertTrue(this.loads.transferred(trip, 10L, false));
        assertTrue(trip.unloadAgain);
        assertEquals(1, trip.unloadFailures);
    }

    @Test
    void aTripStoredWithoutItsOwnGoodsPutsBackNoMoreThanItLoaded() {
        final VillagerTraderTrip trip = this.trip();
        trip.carried.put(BREAD, 64);
        this.core.inventory.carry(this.merchant.actorId(), "minecraft:bread", 70);
        this.loads.unloading(trip, 0L);
        assertEquals(List.of(new VillagerTraderTrip.Step(this.chest(), BREAD, 64)), List.copyOf(trip.queue));
    }

    private VillagerVillageFeatureCatalog.Feature chest() {
        return this.catalog.features(this.merchant.villageKey(), VillagerVillageFeatureKind.STORAGE).getFirst();
    }

    private VillagerTraderTrip trip() {
        return new VillagerTraderTrip(VillagerVisitId.random(), this.merchant.actorId(), UUID.randomUUID(), "Merchant",
            this.merchant.villageKey(), "village-b", 0L, false);
    }
}
