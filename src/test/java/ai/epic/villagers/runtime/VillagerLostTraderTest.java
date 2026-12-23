package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorSpawnRequestId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.population.VillagerReplacementCoordinator;
import ai.epic.villagers.population.VillagerReplacementDebt;
import ai.epic.villagers.population.VillagerReplacementFixtures;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerResidentObserver;
import ai.epic.villagers.population.VillagerResidentRoster;
import ai.epic.villagers.population.VillagerTraderTripStore;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Runs {@link VillagerTravellingTraders} and the real {@link VillagerReplacementCoordinator} together for a trader
 * lost on the road (Minds, 2026-11-13): a relief trader on the road of whom Core knows neither actor nor road for
 * ten awake minutes has its trip ended and is handed to the replacement owner, which at the next dawn puts the same
 * character back at its own bed, by its own owner key, with no death and no new resident reported; and while the
 * trip stood, the replacement owner did not take the bodiless trader for a lost body.
 */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerLostTraderTest {
    private static final ItemKey SEEDS = new ItemKey("minecraft:wheat_seeds");

    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
        (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D)
    );
    private final Map<String, VillagerReliefRule.Village> facts = new HashMap<>();
    private final VillagerEngagementRegistry engagements = new VillagerEngagementRegistry();

    @Test
    void aTraderLostOnTheRoadIsPutBackAsItselfAtItsBedCarryingNothing(final VillagerDatabase database) throws Exception {
        this.world.time(0L);
        this.world.set(4, 64, 0, Material.RED_BED);
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(this.world.worldId(), 4, 64, 0, "merchant", "male");
        final VillagerResident russell = new VillagerResident(owner, UUID.randomUUID(), "Russell", VillagerScheduleKind.STANDARD, 0L);
        final VillagerResidentRoster roster = VillagerResidentRoster.load(database);
        roster.put(russell);
        this.core.actors.register(VillagerCoreApiFixture.snapshot(owner.actorId(), owner.ownerKey(), null, false, UUID.randomUUID()));
        this.core.inventory.carry(owner.actorId(), "minecraft:bread", 0);
        final List<String> observed = new ArrayList<>();
        final VillagerResidentObserver observer = new VillagerResidentObserver() {
            @Override
            public void residentRecorded(final VillagerResident recorded) {
                observed.add("recorded:" + recorded.identityName());
            }

            @Override
            public void residentDied(final VillagerResident deceased, final String cause) {
                observed.add("died:" + deceased.identityName());
            }

            @Override
            public void residentReplaced(final VillagerResident previous, final VillagerResident replacement) {
                observed.add("replaced:" + previous.identityName() + ">" + replacement.identityName());
            }

            @Override
            public void residentRemoved(final VillagerResident removed) {
                observed.add("removed:" + removed.identityName());
            }
        };
        roster.attach(observer);
        final VillagerReplacementCoordinator replacements =
            VillagerReplacementFixtures.coordinator(this.core, roster, database, id -> this.world.world(), observer);

        final VillagerTravellingTraders traders = new VillagerTravellingTraders(
            this.core.navigation, this.core.inventory, this.core.workOutcomes(), this.catalog,
            (chestWorld, x, y, z) -> x == 12 ? Map.of(SEEDS, 100) : Map.of(),
            item -> 32, item -> 1.0D, (held, item) -> 0, actorId -> ApiResult.success(List.of()), this.engagements,
            actorId -> actorId.equals(owner.actorId()) ? Optional.of(russell.identityId()) : Optional.empty(),
            VillagerTraderTripStore.none(), village -> village, Logger.getLogger("test")
        );
        // As the host wires them: the replacement owner spares a trader on the road, and the lost one is handed to it.
        replacements.sparingBodiless(traders::travelling);
        traders.lostTraders(actorId -> this.core.actors.snapshot(actorId).value().isPresent(),
            actorId -> replacements.recordBodyMissing(actorId, "the road it was lost on"));
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)), 0L);
        this.catalog.observe("village-b", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 3_004, 64, 0)), 0L);
        this.facts.put("village-a", new VillagerReliefRule.Village(1, 0, true, Map.of(SEEDS, 100), 0, 0, 40, false));
        this.facts.put("village-b", new VillagerReliefRule.Village(1, 1, true, Map.of(), 0, 0, 0, true));
        traders.relief(new VillagerTravellingTraders.Relief() {
            @Override
            public VillagerReliefRule.Village village(final String key, final VillagerResidentCapture capture) {
                return VillagerLostTraderTest.this.facts.get(key);
            }

            @Override
            public double generosity(final UUID identityId) {
                return 1.0D;
            }
        });
        final VillagerResidentView merchant = new VillagerResidentView(
            russell, VillagerCoreApiFixture.snapshot(owner.actorId(), owner.ownerKey(), VillagerCoreApiFixture.position(4.5D, 64.0D, 0.5D), true,
                UUID.randomUUID()),
            this.world.world(), this.world.location(4.5D, 64.0D, 0.5D), VillagerDailyPhase.ACTIVE, false, "village-a",
            this.world.location(8.0D, 64.0D, 0.0D));
        final VillagerResidentView hungry = VillagerResidentViews.view(
            new VillagerWorldFixture(this.world.worldId()), 3_000, "shepherd", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false);
        final VillagerResidentView there = new VillagerResidentView(hungry.resident(), hungry.snapshot(), this.world.world(),
            this.world.location(3_000.5D, 64.0D, 0.5D), hungry.phase(), hungry.onDuty(), "village-b", this.world.location(3_000.0D, 64.0D, 0.0D));

        // He loads his seed and takes the road.
        this.pass(traders, 1L, merchant, there);
        this.pass(traders, 11L, merchant, there);
        this.core.inventory.completeTransfer();
        this.pass(traders, 200L, merchant, there);
        this.pass(traders, 200L + VillagerTravellingTraders.SETTLE_TICKS, merchant, there);
        assertEquals(1, this.core.navigation.submissions.size(), "on the road");
        assertTrue(traders.travelling(owner.actorId()));
        // Bodiless on the road, he is no lost body to the replacement owner.
        assertTrue(replacements.recordBodyMissing(owner.actorId(), "nowhere").isEmpty());
        assertTrue(replacements.pendingDebts().isEmpty());

        // Core knows neither him nor his road, for ten awake minutes: only the roster still has his actor's ID.
        this.core.actors.snapshots.remove(owner.actorId());
        this.core.navigation.requests.clear();
        long tick = 240L + VillagerTravellingTraders.SETTLE_TICKS;
        for (; tick <= 240L + VillagerTravellingTraders.LOST_AFTER_AWAKE_TICKS + 80L; tick += 40L) {
            this.pass(traders, tick, there);
        }
        assertTrue(traders.activeActorIds().isEmpty(), "his trip is ended");
        final VillagerReplacementDebt debt = replacements.pendingDebts().getFirst();
        assertTrue(debt.restore(), "the same character is to be put back, not a new one made");
        assertEquals(russell.identityId(), debt.replacementId());
        assertEquals(owner, debt.owner());

        // At the next dawn he is put back at his own bed, by his own owner key.
        this.world.time(12_000L);
        assertEquals("idle", replacements.tick().code(), "at dawn, as a replacement is");
        this.world.time(23_600L);
        this.core.perception.hostiles = java.util.List.of();
        assertEquals("replacement_provision_pending", replacements.tick().code());
        final ActorSpawnRequestId requestId = this.core.mannequins.requests.keySet().iterator().next();
        assertEquals(owner.ownerKey(), this.core.mannequins.requests.get(requestId).ownerKey());
        this.core.mannequins.complete(requestId);
        assertEquals("replacement_ready", replacements.tick().code());
        assertEquals(russell, roster.byOwner(owner).orElseThrow(), "the same character, row and all");
        assertTrue(observed.isEmpty(), "no death, replacement or new resident is reported: " + observed);
    }

    private void pass(final VillagerTravellingTraders traders, final long tick, final VillagerResidentView... views) {
        this.engagements.expire(tick);
        traders.tick(tick, VillagerResidentViews.capture(tick, views), Set.of(), Set.of(), Set.of(), Set.of());
    }
}
