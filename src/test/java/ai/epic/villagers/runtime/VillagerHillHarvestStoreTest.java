package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ContainerTransferRequest;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerHillHarvestStore} against Core fakes, with the stays at home given by hand: a
 * farmer home at evening, on its walk home, is released from that walk and stores every kind of its surplus above
 * its reserves in the chest, one transfer a kind, and is active until the last ends; a farmer fetched home by day
 * stores once whoever fetched it lets it go; a farmer with nothing to store is asked for no transfer and looked at
 * once for the stay; a stay is stored for once, a new stay again; a refused transfer is asked again and given up
 * after {@link VillagerHillHarvestStore#ATTEMPTS}; a deposit that fails ends the storing; a hold cuts it short; and
 * nothing is begun while the village's alarm is up.
 */
final class VillagerHillHarvestStoreTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
        (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D)
    );
    private final VillagerResidentView farmer = VillagerResidentViews.view(
        this.world, 10, "farmer", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final List<ActorId> released = new ArrayList<>();
    private final VillagerHillHarvestStore store = new VillagerHillHarvestStore(
        this.core.inventory, this.core.workOutcomes(), this.catalog, this.released::add, Logger.getLogger("test"));
    private final ActorId id = this.farmer.actorId();

    VillagerHillHarvestStoreTest() {
        this.catalog.observe(this.farmer.villageKey(), this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)), 0L);
    }

    @Test
    void homeAtEveningItStoresEveryKindBeforeBed() {
        this.core.inventory.carry(this.id, "minecraft:wheat", 40);
        this.core.inventory.carry(this.id, "minecraft:carrot", 50);
        final Map<ai.epic.core.api.inventory.ItemKey, Integer> surplus =
            VillagerFarmProduce.surplus(this.core.inventory.snapshot(this.id).value().orElseThrow().aggregateCounts());
        assertEquals(2, surplus.size());
        final VillagerResidentView walkingHome = VillagerResidentViews.withPhase(this.farmer, VillagerDailyPhase.RETURNING_HOME, false);

        this.tick(100L, walkingHome, Map.of(this.id, 100L), Set.of());
        assertEquals(List.of(this.id), this.released, "its walk home is ended first");
        assertEquals(Set.of(this.id), this.store.activeActorIds());
        final ContainerTransferRequest first = this.core.inventory.transfers.getLast();
        assertEquals(ContainerTransferDirection.DEPOSIT, first.direction());
        assertEquals(surplus.get(first.item()), first.amount());
        this.tick(110L, walkingHome, Map.of(this.id, 100L), Set.of());
        assertEquals(1, this.core.inventory.transfers.size(), "one transfer at a time");

        this.core.inventory.completeTransfer();
        this.tick(120L, walkingHome, Map.of(this.id, 100L), Set.of());
        assertEquals(2, this.core.inventory.transfers.size());
        assertEquals(Set.of(this.id), this.store.activeActorIds());
        this.core.inventory.completeTransfer();
        this.tick(130L, walkingHome, Map.of(this.id, 100L), Set.of());
        assertTrue(this.store.activeActorIds().isEmpty(), "stored: the walk to bed may have it again");
        assertTrue(VillagerFarmProduce.surplus(this.core.inventory.snapshot(this.id).value().orElseThrow().aggregateCounts()).isEmpty());

        // The same stay is not stored for twice; a new stay is.
        this.core.inventory.carry(this.id, "minecraft:carrot", 90);
        this.tick(300L, walkingHome, Map.of(this.id, 100L), Set.of());
        assertEquals(2, this.core.inventory.transfers.size());
        this.tick(400L, this.farmer, Map.of(), Set.of());
        this.tick(500L, this.farmer, Map.of(this.id, 500L), Set.of());
        assertEquals(3, this.core.inventory.transfers.size());
    }

    @Test
    void fetchedHomeByDayItStoresOnceItIsLetGo() {
        this.core.inventory.carry(this.id, "minecraft:carrot", 50);
        this.tick(100L, this.farmer, Map.of(this.id, 100L), Set.of(this.id));
        assertTrue(this.core.inventory.transfers.isEmpty(), "whoever fetched it still has it");
        this.tick(100L + VillagerHillHarvestStore.CHECK_PERIOD_TICKS, this.farmer, Map.of(this.id, 100L), Set.of());
        assertEquals(1, this.core.inventory.transfers.size());
        assertEquals(Set.of(this.id), this.store.activeActorIds());
    }

    @Test
    void withNothingToStoreItIsLookedAtOnceAndLeft() {
        this.core.inventory.carry(this.id, "minecraft:bread", 6);
        this.tick(100L, this.farmer, Map.of(this.id, 100L), Set.of());
        assertTrue(this.core.inventory.transfers.isEmpty());
        assertTrue(this.store.activeActorIds().isEmpty());
        assertTrue(this.released.isEmpty(), "nothing of its is ended for nothing");
        // A harvest it comes by later in the same stay is a farm session's to store, not this owner's.
        this.core.inventory.carry(this.id, "minecraft:carrot", 50);
        this.tick(200L, this.farmer, Map.of(this.id, 100L), Set.of());
        assertTrue(this.core.inventory.transfers.isEmpty());
    }

    @Test
    void aRefusalIsAskedAgainAndGivenUpAfterItsTries() {
        this.core.inventory.carry(this.id, "minecraft:carrot", 50);
        this.core.inventory.transferRefusal = ApiResult.failure(ApiOutcome.CONFLICT, "actor_navigation_active", "fixture");
        long tick = 100L;
        for (int tries = 1; tries < VillagerHillHarvestStore.ATTEMPTS; tries++) {
            this.tick(tick, this.farmer, Map.of(this.id, 100L), Set.of());
            assertEquals(Set.of(this.id), this.store.activeActorIds(), "try " + tries);
            tick += VillagerHillHarvestStore.CHECK_PERIOD_TICKS;
        }
        this.tick(tick, this.farmer, Map.of(this.id, 100L), Set.of());
        assertTrue(this.store.activeActorIds().isEmpty(), "given up for this stay");
        assertEquals(50, this.core.inventory.count(this.id, "minecraft:carrot"));
    }

    @Test
    void aFailedDepositEndsTheStoringAndAHoldCutsItShort() {
        this.core.inventory.carry(this.id, "minecraft:carrot", 50);
        this.tick(100L, this.farmer, Map.of(this.id, 100L), Set.of());
        this.core.inventory.failTransfer("approach_failed");
        this.tick(110L, this.farmer, Map.of(this.id, 100L), Set.of());
        assertTrue(this.store.activeActorIds().isEmpty());
        assertFalse(this.store.preempt(this.id, 120L), "nothing to cut short");

        this.tick(500L, this.farmer, Map.of(), Set.of());
        this.tick(600L, this.farmer, Map.of(this.id, 600L), Set.of());
        assertEquals(Set.of(this.id), this.store.activeActorIds());
        assertTrue(this.store.preempt(this.id, 610L));
        assertTrue(this.store.activeActorIds().isEmpty());
    }

    @Test
    void nothingIsBegunWhileTheAlarmIsUp() {
        this.core.inventory.carry(this.id, "minecraft:carrot", 50);
        this.store.tick(100L, VillagerResidentViews.capture(100L, this.farmer), Map.of(this.id, 100L), Set.of(this.farmer.villageKey()), Set.of());
        assertTrue(this.core.inventory.transfers.isEmpty());
        this.tick(100L + VillagerHillHarvestStore.CHECK_PERIOD_TICKS, this.farmer, Map.of(this.id, 100L), Set.of());
        assertEquals(1, this.core.inventory.transfers.size(), "the stay was not used up by the alarm");
    }

    private void tick(final long tick, final VillagerResidentView view, final Map<ActorId, Long> atHome, final Set<ActorId> busy) {
        this.store.tick(tick, VillagerResidentViews.capture(tick, view), atHome, Set.of(), busy);
    }
}
