package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ContainerTransferRequestId;
import ai.epic.core.api.inventory.ExactContainerTransfer;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.navigation.NavigationMode;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerEngagementRequest;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerVisit;
import ai.epic.villagers.api.VillagerVisitState;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerTraderTripStore;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link VillagerTravellingTraders} against Core fakes: a village's trader takes its
 * surplus from the chest, takes Core's simulated transit to the nearest village, is reported there,
 * shops for what its village cannot make, comes home and puts what it carries into the storehouse;
 * each chest trip is logged and its goods read without what it carried of its own;
 * it is under its trip's hold while it has a body; danger, death, dusk in the host village and a
 * restart are handled; a park ends no trip, and reads where the road has a trader and, from disk after a
 * restart, what it carries; a trader's days between trips are days of game time, which setting the time of day back
 * does not rewind; a cancel Core reads for a tick while the trip goes on asks no second road, and one
 * still read at the next read is believed; the operator's send says exactly why nobody goes; and a village whose
 * trader does not set out says why once per change of reason.
 */
final class VillagerTravellingTradersTest {
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    private static final ItemKey BUCKET = new ItemKey("minecraft:bucket");

    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
        (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D)
    );
    private final Map<String, Map<ItemKey, Integer>> chests = new HashMap<>();
    private final Map<ActorId, List<VillagerWish>> wishes = new HashMap<>();
    private final Map<ActorId, UUID> identities = new HashMap<>();
    private final VillagerEngagementRegistry engagements = new VillagerEngagementRegistry();
    private VillagerTraderTripStore store = VillagerTraderTripStore.none();
    private final List<String> events = new ArrayList<>();
    private final VillagerResidentView merchant = this.resident(4, "merchant", "village-a", 8.0D);
    private final VillagerResidentView farmer = this.resident(6, "farmer", "village-a", 8.0D);
    private final VillagerResidentView baker = this.resident(300, "baker", "village-b", 300.0D);
    private VillagerTravellingTraders traders = this.traders();

    VillagerTravellingTradersTest() {
        this.world.time(1_000L);
        this.catalog.observe("village-a", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0)), 0L);
        this.catalog.observe("village-b", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, this.world.worldId(), 300, 64, 0)), 0L);
        this.chests.put("12,64,0", Map.of(BREAD, 100));
        this.wishes.put(this.farmer.actorId(), List.of(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(BUCKET), 1, 0, "a farmer needs a bucket")));
        // The host holds what village-a looks for, so the trip is worth the road.
        this.core.inventory.carry(this.baker.actorId(), "minecraft:bucket", 1);
    }

    @Test
    void aTraderLoadsTravelsVisitsShopsAndComesHome() {
        final List<String> logged = new ArrayList<>();
        final java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                logged.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger.getLogger("test").addHandler(handler);
        try {
            this.aTripOutAndHome(logged);
        } finally {
            Logger.getLogger("test").removeHandler(handler);
        }
    }

    private void aTripOutAndHome(final List<String> logged) {
        // Two loaves of its own, which are no goods of the trip.
        this.core.inventory.carry(this.merchant.actorId(), "minecraft:bread", 2);
        this.pass(1L, this.merchant, this.farmer, this.baker);
        assertEquals(Set.of(this.merchant.actorId()), this.traders.activeActorIds());
        assertEquals(VillagerTravellingTraders.REASON, this.engagements.activeFor(this.merchant.actorId()).orElseThrow().reasonCode(),
            "under its trip's hold, so no routine of its village takes it");
        this.pass(11L, this.merchant, this.farmer, this.baker);
        assertEquals(ContainerTransferDirection.WITHDRAW, this.core.inventory.transfers.getLast().direction());
        assertEquals(64, this.core.inventory.transfers.getLast().amount(), "100 loaves less the floor of 32, a stack at most");
        this.core.inventory.completeTransfer();
        this.pass(21L, this.merchant, this.farmer, this.baker);
        this.pass(61L, this.merchant, this.farmer, this.baker);
        assertTrue(logged.contains("Trader Resident4 takes minecraft:bread x64 from the chest at 12,64,0."), logged.toString());
        assertTrue(this.traders.lines().getFirst().contains("carries {minecraft:bread=64}"),
            this.traders.lines().getFirst());
        assertEquals(NavigationMode.SIMULATED_TRANSIT, this.core.navigation.submissions.getLast().mode());
        assertEquals(300.5D, this.core.navigation.submissions.getLast().target().x(), "the host's meeting well");
        final NavigationRequestId out = this.core.navigation.requestsFor(this.merchant.actorId()).getLast();
        final VillagerVisit onTheRoad = this.traders.visit(this.merchant.resident().identityId()).orElseThrow();
        assertEquals(VillagerVisitState.OUTBOUND, onTheRoad.state());
        assertEquals("village-b", onTheRoad.hostVillage());
        assertEquals(List.of(BUCKET), onTheRoad.wanted());

        // On the road it has no body: no view of it, and nothing happens until Core says it arrived.
        this.pass(71L, this.farmer, this.baker);
        assertTrue(this.traders.travelling(this.merchant.actorId()));
        assertTrue(this.traders.visitors().isEmpty());
        this.core.navigation.arrive(out);
        final VillagerResidentView there = this.at(this.merchant, 300.5D);
        this.pass(81L, there, this.farmer, this.baker);
        assertEquals(Map.of(this.merchant.actorId(), "village-b"), this.traders.visitors());
        assertEquals(List.of("arrived village-b"), this.events);
        assertEquals(1, this.traders.visitorsOf("village-b").size());
        assertEquals(List.of(BUCKET), this.traders.shopping(this.merchant.actorId()).orElseThrow().stream()
            .map(VillagerWish::preferred).toList(), "it shops for what its village cannot make");
        // Bought all it wanted, it shops for nothing more, and no refused wish stops the pass (live 2026-12-01 on the test server).
        this.core.inventory.carry(this.merchant.actorId(), BUCKET.value(), 5);
        assertTrue(this.traders.shopping(this.merchant.actorId()).orElseThrow().isEmpty());
        this.core.inventory.carry(this.merchant.actorId(), BUCKET.value(), 0);
        assertFalse(this.traders.travelling(this.merchant.actorId()));

        // 450 would cut the stay; at 292 blocks it stays its five minutes, then takes the road home.
        this.pass(81L + 5_000L, there, this.farmer, this.baker);
        assertEquals(1, this.core.navigation.submissions.size(), "still visiting");
        this.world.time(7_100L);
        this.pass(82L + 6_000L, there, this.farmer, this.baker);
        assertEquals(List.of("arrived village-b", "left village-b"), this.events);
        assertTrue(logged.contains("Trader Resident4 leaves village-b carrying {minecraft:bread=64}."),
            "its goods without its own two loaves, as the operator's list has them: " + logged);
        assertEquals(12.5D, this.core.navigation.submissions.getLast().target().x(), "home, to the stand point nearest the middle of its village");
        this.core.navigation.arrive(this.core.navigation.requestsFor(this.merchant.actorId()).getLast());
        this.pass(83L + 6_000L, this.merchant, this.farmer, this.baker);
        this.pass(84L + 6_000L, this.merchant, this.farmer, this.baker);
        assertEquals(ContainerTransferDirection.DEPOSIT, this.core.inventory.transfers.getLast().direction());
        assertEquals(64, this.core.inventory.transfers.getLast().amount(), "what it took and did not sell goes back");
        this.core.inventory.completeTransfer();
        this.pass(85L + 6_000L, this.merchant, this.farmer, this.baker);
        assertTrue(logged.contains("Trader Resident4 puts minecraft:bread x64 into the chest at 12,64,0."), logged.toString());
        assertTrue(this.traders.activeActorIds().isEmpty());
        final VillagerVisit ended = this.traders.visit(this.merchant.resident().identityId()).orElseThrow();
        assertEquals(VillagerVisitState.HOME, ended.state());
        assertEquals(Optional.of("returned"), ended.outcome());
        assertTrue(this.engagements.activeFor(this.merchant.actorId()).isEmpty(), "its hold ends with the trip");
        assertTrue(this.store.trips().isEmpty());

        this.world.time(24_000L + 1_000L);
        this.pass(90L + 6_000L + VillagerTravellingTraders.START_PERIOD_TICKS, this.merchant, this.farmer, this.baker);
        assertTrue(this.traders.activeActorIds().isEmpty(), "not again the next day");
    }

    @Test
    void settingTheTimeOfDayBackDoesNotFreeATraderBeforeItsDaysOfGameTime() throws java.io.IOException {
        // It last set out on day 5 of game time; a scenario's /time set puts the day back to morning of day 0.
        this.store.day(this.merchant.resident().identityId(), 5L);
        this.world.time(1_000L);
        this.world.gameTime(5L * 24_000L + 1_000L);
        this.pass(1L, this.merchant, this.farmer, this.baker);
        assertTrue(this.traders.activeActorIds().isEmpty(), "the same day of game time: not again");

        this.world.gameTime((5L + VillagerTraderRule.DAYS_BETWEEN_TRIPS) * 24_000L + 1_000L);
        this.pass(1L + VillagerTravellingTraders.START_PERIOD_TICKS, this.merchant, this.farmer, this.baker);
        assertEquals(Set.of(this.merchant.actorId()), this.traders.activeActorIds(), "its days of game time are past");
    }

    @Test
    void dangerInTheHostVillageSendsItHomeAndADeathEndsTheTrip() {
        final VillagerResidentView there = this.arrive();
        this.traders.tick(100L, VillagerResidentViews.capture(100L, there, this.farmer, this.baker), Set.of(),
            Set.of(this.merchant.actorId()), Set.of(), Set.of());
        assertEquals(List.of("arrived village-b", "left village-b"), this.events);
        assertTrue(this.traders.travelling(this.merchant.actorId()), "on the road home");

        this.identities.remove(this.merchant.actorId());
        this.pass(110L, this.farmer, this.baker);
        assertEquals(Optional.of("died"), this.traders.visit(this.merchant.resident().identityId()).orElseThrow().outcome());
        assertTrue(this.traders.activeActorIds().isEmpty());
    }

    @Test
    void aTalkKeepsItThereAndDuskSendsItHomeAtOnce() {
        final VillagerResidentView there = this.arrive();
        this.world.time(13_000L);
        this.engagements.engage(new VillagerEngagementRequest(new PluginKey("epicai-minds"), this.merchant.actorId(), "player_dialogue", 200), 85L);
        this.pass(91L, there, this.farmer, this.baker);
        assertEquals(1, this.core.navigation.submissions.size(), "a consumer's hold keeps it there, whatever the hour");
        assertEquals(1, this.traders.visitors().size());
        this.engagements.clear();
        this.pass(101L, there, this.farmer, this.baker);
        assertEquals(2, this.core.navigation.submissions.size(), "dusk caught it there: it goes home at once and stays no night");
    }

    @Test
    void aTraderReachesItsNearestVillageHoweverFarAndStaysTheNightIfItMust() {
        // "Normal trade trips should be as long as needed to reach at least the next nearest village"
        // (Sandwall's nearest, Hollowmead, lies 2,718 blocks off).
        final VillagerResidentView far = this.resident(2_718, "baker", "village-c", 2_718.0D);
        this.catalog.observe("village-c", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, this.world.worldId(), 2_718, 64, 0)), 0L);
        this.core.inventory.carry(far.actorId(), "minecraft:bucket", 1);
        this.pass(1L, this.merchant, this.farmer, far);
        assertEquals(Set.of(this.merchant.actorId()), this.traders.activeActorIds(), "its nearest village, beyond 600 blocks");
        this.pass(11L, this.merchant, this.farmer, far);
        this.core.inventory.completeTransfer();
        this.pass(21L, this.merchant, this.farmer, far);
        this.pass(61L, this.merchant, this.farmer, far);
        assertEquals(2_718.5D, this.core.navigation.submissions.getLast().target().x());
        this.core.navigation.arrive(this.core.navigation.requestsFor(this.merchant.actorId()).getLast());
        final VillagerResidentView there = this.at(this.merchant, 2_718.5D);
        this.world.time(13_000L);
        this.pass(81L, there, this.farmer, far);
        assertEquals(Map.of(this.merchant.actorId(), "village-c"), this.traders.visitors());
        this.pass(81L + VillagerTraderRule.STAY_TICKS + 1L, there, this.farmer, far);
        assertEquals(1, this.core.navigation.submissions.size(), "dusk does not send it onto a road that would end at night");
        // The road home takes 27,100 ticks: at day tick 4,000 it would be home by day (4,000 + 27,100 is 7,100 the next day).
        this.world.time(24_000L + 4_000L);
        this.pass(82L + VillagerTraderRule.STAY_TICKS + 1L, there, this.farmer, far);
        assertEquals(2, this.core.navigation.submissions.size(), "it takes the road home at the hour that brings it home by day");
        assertTrue(VillagerTraderRule.longRoad(2_710.0D));
    }

    @Test
    void aTraderReachesAFarVillageWhoseOwnNearestIsItsVillage() {
        // "Reverse reach". Sandwall has no trader and is nobody's nearest; its own nearest, Hollowmead, is
        // 2,718 blocks off, and its trade can come only from there.
        final VillagerResidentView far = this.resident(-2_718, "farmer", "village-c", -2_718.0D);
        this.catalog.observe("village-c", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, this.world.worldId(), -2_718, 64, 0)), 0L);
        this.wishes.put(far.actorId(), List.of(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.FOOD,
            List.of(BREAD), 4, 0, "a resident needs food")));
        this.pass(1L, this.merchant, this.farmer, this.baker, far);
        assertEquals(Set.of(this.merchant.actorId()), this.traders.activeActorIds(),
            "not its own nearest, but its village is the far one's nearest, and it wishes for what home spares");
        this.pass(11L, this.merchant, this.farmer, this.baker, far);
        this.core.inventory.completeTransfer();
        this.pass(21L, this.merchant, this.farmer, this.baker, far);
        this.pass(61L, this.merchant, this.farmer, this.baker, far);
        assertEquals(-2_717.5D, this.core.navigation.submissions.getLast().target().x());
    }

    @Test
    void aRestartOrAParkTakesTheTripUpAgain() {
        this.pass(1L, this.merchant, this.farmer, this.baker);
        this.pass(11L, this.merchant, this.farmer, this.baker);
        this.core.inventory.completeTransfer();
        this.pass(21L, this.merchant, this.farmer, this.baker);
        this.pass(61L, this.merchant, this.farmer, this.baker);
        final NavigationRequestId out = this.core.navigation.requestsFor(this.merchant.actorId()).getLast();
        assertEquals(Optional.of(out.value()), this.store.trips().getFirst().transitId());
        // A park reads where the road has the trader now, to make its body there at the unpark.
        final ai.epic.core.api.WorldPosition onTheRoad = VillagerCoreApiFixture.position(150.5D, 70.0D, 0.5D);
        this.core.navigation.positions.put(out, onTheRoad);
        assertEquals(Optional.of(onTheRoad), this.traders.onTheRoadAt(this.merchant.actorId()));
        assertEquals(Optional.empty(), this.traders.onTheRoadAt(this.farmer.actorId()));

        // A server stop forgets nothing that is stored; the new runtime follows the same Core request.
        this.traders.stop();
        this.traders = this.traders();
        this.pass(5L, this.farmer, this.baker);
        assertTrue(this.traders.travelling(this.merchant.actorId()));
        this.core.navigation.arrive(out);
        this.pass(15L, this.at(this.merchant, 300.5D), this.farmer, this.baker);
        assertEquals(1, this.traders.visitors().size());
        assertEquals(1, this.core.navigation.submissions.size(), "no second road was asked for");

        // A park stops the trips as a stop does and ends none: once the residents are back the visit goes on.
        this.traders.stop();
        assertEquals(1, this.store.trips().size());
        assertEquals("VISITING", this.store.trips().getFirst().phase());
        this.traders = this.traders();
        this.pass(80L, this.at(this.merchant, 300.5D), this.farmer, this.baker);
        assertEquals(1, this.traders.visitors().size(), "visiting again after the unpark");
    }

    @Test
    void aMissingSavedRoadResumesImmediatelyFromTheRestoredMerchant() {
        this.pass(1L, this.merchant, this.farmer, this.baker);
        this.pass(11L, this.merchant, this.farmer, this.baker);
        this.core.inventory.completeTransfer();
        this.pass(21L, this.merchant, this.farmer, this.baker);
        this.pass(61L, this.merchant, this.farmer, this.baker);
        final var original = this.core.navigation.requestsFor(this.merchant.actorId()).getLast();

        this.traders.stop();
        this.core.navigation.requests.clear();
        this.core.navigation.activeByActorRemove(this.merchant.actorId());
        this.traders = this.traders();
        this.pass(5L, this.at(this.merchant, 100.5D), this.farmer, this.baker);

        assertEquals(2, this.core.navigation.submissions.size());
        final var resumed = this.core.navigation.requestsFor(this.merchant.actorId()).getLast();
        assertFalse(original.equals(resumed));
        assertEquals(Optional.of(resumed.value()), this.store.trips().getFirst().transitId());
    }

    @Test
    void anotherActorsRouteCannotSupplyTheMerchantsParkPositionOrArrival() {
        this.pass(1L, this.merchant, this.farmer, this.baker);
        this.pass(11L, this.merchant, this.farmer, this.baker);
        this.core.inventory.completeTransfer();
        this.pass(21L, this.merchant, this.farmer, this.baker);
        this.pass(61L, this.merchant, this.farmer, this.baker);
        final var original = this.core.navigation.requestsFor(this.merchant.actorId()).getLast();
        final var road = this.core.navigation.requests.get(original);
        this.core.navigation.activeByActorRemove(this.merchant.actorId());
        this.core.navigation.requests.put(original, new ai.epic.core.api.navigation.NavigationRequest(
            road.submitter(), this.farmer.actorId(), road.target(), road.priority(), road.mode(), road.constraints(), road.arrival()));
        this.core.navigation.positions.put(original, road.target());
        this.core.navigation.states.put(original, ai.epic.core.api.navigation.NavigationState.ARRIVED);

        assertTrue(this.traders.onTheRoadAt(this.merchant.actorId()).isEmpty());
        this.pass(71L, this.farmer, this.baker);
        assertTrue(this.traders.visitors().isEmpty());
        assertEquals(1, this.core.navigation.submissions.size());

        this.pass(61L + VillagerTravellingTraders.RETRY_TICKS,
            this.at(this.merchant, 100.5D), this.farmer, this.baker);
        assertTrue(this.traders.visitors().isEmpty());
        assertEquals(2, this.core.navigation.submissions.size());
        assertEquals(this.merchant.actorId(), this.core.navigation.submissions.getLast().actorId());
        assertTrue(this.core.navigation.cancelled.isEmpty());
    }

    @Test
    void aRoadReadingOutlivesARestartUntilTheTraderIsOffTheRoad(@org.junit.jupiter.api.io.TempDir final java.nio.file.Path directory)
        throws java.io.IOException {
        final java.nio.file.Path file = directory.resolve("trader-road-inventories.yml");
        final java.util.UUID merchant = this.merchant.resident().identityId();
        this.traders.roadReadings(ai.epic.villagers.population.VillagerParkedInventories.load(file));
        this.pass(1L, this.merchant, this.farmer, this.baker);
        this.pass(11L, this.merchant, this.farmer, this.baker);
        this.core.inventory.completeTransfer();
        this.pass(21L, this.merchant, this.farmer, this.baker);
        this.pass(61L, this.merchant, this.farmer, this.baker);
        final NavigationRequestId out = this.core.navigation.requestsFor(this.merchant.actorId()).getLast();
        assertTrue(ai.epic.villagers.population.VillagerParkedInventories.load(file).entry(merchant).isPresent(), "kept on disk");

        // A restart: before its trips are taken up, a park still finds what the trader on the road carries.
        this.traders.stop();
        this.traders = this.traders();
        this.traders.roadReadings(ai.epic.villagers.population.VillagerParkedInventories.load(file));
        assertEquals(ai.epic.villagers.population.VillagerParkedInventories.load(file).entry(merchant).map(entry -> entry.summary()),
            this.traders.onTheRoadWith(this.merchant.actorId()).map(entry -> entry.summary()));
        assertTrue(this.traders.onTheRoadWith(this.farmer.actorId()).isEmpty());

        // Arrived, it is off the road: the reading is forgotten.
        this.pass(5L, this.farmer, this.baker);
        this.core.navigation.arrive(out);
        this.pass(15L, this.at(this.merchant, 300.5D), this.farmer, this.baker);
        assertEquals(1, this.traders.visitors().size());
        assertTrue(ai.epic.villagers.population.VillagerParkedInventories.load(file).identities().isEmpty(), "forgotten off the road");
    }

    @Test
    void aRoadCoreFailsIsAskedAgainAndThenGivenUp() {
        this.pass(1L, this.merchant, this.farmer, this.baker);
        this.pass(11L, this.merchant, this.farmer, this.baker);
        this.core.inventory.completeTransfer();
        this.pass(21L, this.merchant, this.farmer, this.baker);
        long tick = 61L;
        this.pass(tick, this.merchant, this.farmer, this.baker);
        for (int attempt = 1; attempt < VillagerTravellingTraders.ROAD_ATTEMPTS; attempt++) {
            this.core.navigation.fail(this.core.navigation.requestsFor(this.merchant.actorId()).getLast());
            tick += VillagerTravellingTraders.RETRY_TICKS;
            this.pass(tick, this.merchant, this.farmer, this.baker);
            assertEquals(attempt + 1, this.core.navigation.submissions.size());
            assertEquals(300.5D, this.core.navigation.submissions.getLast().target().x());
        }
        this.core.navigation.fail(this.core.navigation.requestsFor(this.merchant.actorId()).getLast());
        tick += VillagerTravellingTraders.RETRY_TICKS;
        this.pass(tick, this.merchant, this.farmer, this.baker);
        assertEquals(VillagerTravellingTraders.ROAD_ATTEMPTS, this.core.navigation.submissions.size(),
            "after three roads in vain it never left, so no road home is asked");
        this.pass(tick + VillagerTravellingTraders.SETTLE_TICKS, this.merchant, this.farmer, this.baker);
        assertEquals(ContainerTransferDirection.DEPOSIT, this.core.inventory.transfers.getLast().direction(), "it puts its load back");
        assertEquals(64, this.core.inventory.transfers.getLast().amount());
    }

    @Test
    void aTraderWhoseRoadCannotBeginOnFootWaitsWhereItIsAndLeavesOnceFree() {
        this.pass(1L, this.merchant, this.farmer, this.baker);
        this.pass(11L, this.merchant, this.farmer, this.baker);
        this.core.inventory.completeTransfer();
        this.pass(21L, this.merchant, this.farmer, this.baker);
        long tick = 61L;
        this.pass(tick, this.merchant, this.farmer, this.baker);
        // Shut in at home: Core fails each road with its own code, however often it is asked.
        for (int asked = 1; asked <= VillagerTravellingTraders.ROAD_ATTEMPTS + 2; asked++) {
            final NavigationRequestId road = this.core.navigation.requestsFor(this.merchant.actorId()).getLast();
            this.core.navigation.details.put(road, VillagerTravellingTraders.NO_WAY_OUT + "no_route");
            this.core.navigation.fail(road);
            tick += 1L;
            this.pass(tick, this.merchant, this.farmer, this.baker);
            assertEquals(asked, this.core.navigation.submissions.size(), "not asked again at once");
            assertTrue(this.traders.lines().getFirst().contains("but cannot leave village-a: no way out on foot; waiting"),
                this.traders.lines().getFirst());
            // Standing where it stood, it waits twice as long each time, at most ten minutes (core-scout, 2026-11-13: each
            // road asked costs Core a full planning attempt, and Emma was asked every minute from a water cauldron).
            final long wait = Math.min(VillagerTravellingTraders.SHUT_IN_MAX_RETRY_TICKS, VillagerTravellingTraders.SLOW_RETRY_TICKS << (asked - 1));
            this.pass(tick + wait - 2L, this.merchant, this.farmer, this.baker);
            assertEquals(asked, this.core.navigation.submissions.size(), "it waits " + wait + " ticks");
            tick += wait;
            this.pass(tick, this.merchant, this.farmer, this.baker);
        }
        assertEquals(Set.of(this.merchant.actorId()), this.traders.activeActorIds(), "the trip stays open, past the three roads in vain");
        assertEquals(VillagerVisitState.OUTBOUND, this.traders.visit(this.merchant.resident().identityId()).orElseThrow().state());

        // Free: the next road is taken and it arrives.
        this.core.navigation.arrive(this.core.navigation.requestsFor(this.merchant.actorId()).getLast());
        this.pass(tick + 1L, this.at(this.merchant, 300.5D), this.farmer, this.baker);
        assertEquals(1, this.traders.visitors().size());
        assertTrue(!this.traders.lines().getFirst().contains("cannot leave"), this.traders.lines().getFirst());
    }

    @Test
    void aRoadGivenUpAwayFromHomeTurnsForHomeByRoad() {
        this.pass(1L, this.merchant, this.farmer, this.baker);
        this.pass(11L, this.merchant, this.farmer, this.baker);
        this.core.inventory.completeTransfer();
        this.pass(21L, this.merchant, this.farmer, this.baker);
        long tick = 61L;
        this.pass(tick, this.merchant, this.farmer, this.baker);
        // Seen on the road and real there, 200 blocks out, when Core ends each road.
        final VillagerResidentView away = this.at(this.merchant, 200.5D);
        for (int attempt = 1; attempt <= VillagerTravellingTraders.ROAD_ATTEMPTS; attempt++) {
            this.core.navigation.fail(this.core.navigation.requestsFor(this.merchant.actorId()).getLast());
            tick += VillagerTravellingTraders.RETRY_TICKS;
            this.pass(tick, away, this.farmer, this.baker);
        }
        assertEquals(12.5D, this.core.navigation.submissions.getLast().target().x(), "after three roads in vain it turns for home");
    }

    @Test
    void aTraderChasedAtHomeUnloadsOnceTheThreatIsGoneAndADepositCutShortIsAskedAgain() {
        this.pass(1L, this.merchant, this.farmer, this.baker);
        this.pass(11L, this.merchant, this.farmer, this.baker);
        this.core.inventory.completeTransfer();
        this.pass(21L, this.merchant, this.farmer, this.baker);
        this.pass(61L, this.merchant, this.farmer, this.baker);
        this.core.navigation.arrive(this.core.navigation.requestsFor(this.merchant.actorId()).getLast());
        this.pass(71L, this.at(this.merchant, 300.5D), this.farmer, this.baker);
        // Danger in the host village sends it home at once.
        this.traders.tick(81L, VillagerResidentViews.capture(81L, this.at(this.merchant, 300.5D), this.farmer, this.baker),
            Set.of(), Set.of(this.merchant.actorId()), Set.of(), Set.of());
        this.core.navigation.arrive(this.core.navigation.requestsFor(this.merchant.actorId()).getLast());
        final int before = this.core.inventory.transfers.size();
        for (long tick = 91L; tick < 291L; tick += 10L) {
            this.traders.tick(tick, VillagerResidentViews.capture(tick, this.merchant, this.farmer, this.baker),
                Set.of(), Set.of(this.merchant.actorId()), Set.of(), Set.of());
        }
        assertEquals(before, this.core.inventory.transfers.size(), "fleeing, it asks for no chest trip");

        this.pass(301L, this.merchant, this.farmer, this.baker);
        assertEquals(ContainerTransferDirection.DEPOSIT, this.core.inventory.transfers.getLast().direction());
        this.core.inventory.failTransfer("approach_lost_actor_fled");
        this.pass(311L, this.merchant, this.farmer, this.baker);
        assertEquals(Set.of(this.merchant.actorId()), this.traders.activeActorIds(), "the trip is not ended with the goods on it");
        this.pass(311L + 2L * VillagerTravellingTraders.CHEST_RETRY_TICKS, this.merchant, this.farmer, this.baker);
        assertEquals(before + 2, this.core.inventory.transfers.size(), "the deposit is asked again");
        this.core.inventory.completeTransfer();
        this.pass(321L + 4L * VillagerTravellingTraders.CHEST_RETRY_TICKS, this.merchant, this.farmer, this.baker);
        assertTrue(this.traders.activeActorIds().isEmpty());
        assertEquals(0, this.core.inventory.count(this.merchant.actorId(), "minecraft:bread"));
    }

    @Test
    void aRoadCoreGivesNoStatusForIsNotAskedAgain() {
        this.pass(1L, this.merchant, this.farmer, this.baker);
        this.pass(11L, this.merchant, this.farmer, this.baker);
        this.core.inventory.completeTransfer();
        this.pass(21L, this.merchant, this.farmer, this.baker);
        this.pass(61L, this.merchant, this.farmer, this.baker);
        assertEquals(1, this.core.navigation.submissions.size());
        // Core forgets the request: its status answers not found from now on.
        this.core.navigation.requests.clear();
        for (long tick = 71L; tick < 71L + 6L * VillagerTravellingTraders.RETRY_TICKS; tick += VillagerTravellingTraders.RETRY_TICKS) {
            this.pass(tick, this.merchant, this.farmer, this.baker);
        }
        assertEquals(1, this.core.navigation.submissions.size(), "a missing status is no reason to take the road again");
    }

    @Test
    void aCancelReadForATickWhileTheTripGoesOnIsNotBelievedAndNoSecondRoadIsAsked() {
        this.pass(1L, this.merchant, this.farmer, this.baker);
        this.pass(11L, this.merchant, this.farmer, this.baker);
        this.core.inventory.completeTransfer();
        this.pass(21L, this.merchant, this.farmer, this.baker);
        this.pass(61L, this.merchant, this.farmer, this.baker);
        final NavigationRequestId out = this.core.navigation.requestsFor(this.merchant.actorId()).getLast();
        // Core stops the opening walk on purpose: for a tick the trip's status reads that walk's cancel, the body still
        // there and past the retry time, then the trip goes on bodiless under the same request.
        this.core.navigation.states.put(out, ai.epic.core.api.navigation.NavigationState.CANCELLED);
        this.pass(61L + VillagerTravellingTraders.RETRY_TICKS, this.merchant, this.farmer, this.baker);
        this.core.navigation.states.put(out, ai.epic.core.api.navigation.NavigationState.SIMULATING);
        this.pass(81L + VillagerTravellingTraders.RETRY_TICKS, this.farmer, this.baker);
        this.pass(101L + 2L * VillagerTravellingTraders.RETRY_TICKS, this.farmer, this.baker);
        assertEquals(1, this.core.navigation.submissions.size(), "no second road");
        assertTrue(this.traders.travelling(this.merchant.actorId()));
        this.core.navigation.arrive(out);
        this.pass(121L + 2L * VillagerTravellingTraders.RETRY_TICKS, this.at(this.merchant, 300.5D), this.farmer, this.baker);
        assertEquals(1, this.traders.visitors().size(), "the same road brought it there");
    }

    @Test
    void aCancelStillReadAtTheNextReadIsBelievedAndTheRoadAskedAgain() {
        this.pass(1L, this.merchant, this.farmer, this.baker);
        this.pass(11L, this.merchant, this.farmer, this.baker);
        this.core.inventory.completeTransfer();
        this.pass(21L, this.merchant, this.farmer, this.baker);
        long tick = 61L;
        this.pass(tick, this.merchant, this.farmer, this.baker);
        final NavigationRequestId out = this.core.navigation.requestsFor(this.merchant.actorId()).getLast();
        // Core ends the road for good and lets the trader go.
        this.core.navigation.states.put(out, ai.epic.core.api.navigation.NavigationState.CANCELLED);
        this.core.navigation.activeByActorRemove(this.merchant.actorId());
        tick += VillagerTravellingTraders.RETRY_TICKS;
        this.pass(tick, this.merchant, this.farmer, this.baker);
        assertEquals(1, this.core.navigation.submissions.size(), "not believed at the first read");
        this.pass(tick + 20L, this.merchant, this.farmer, this.baker);
        assertEquals(2, this.core.navigation.submissions.size(), "believed at the next, and asked again");
        assertEquals(300.5D, this.core.navigation.submissions.getLast().target().x());
    }

    @Test
    void noTraderIsPlannedOnChestsThatAreNotLoaded() {
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.merchant, this.farmer, this.baker);
        this.world.time(1_000L);
        // A chest nobody stands near is not an empty chest: what the village has to spare cannot be reckoned from it.
        this.chestsLoaded = false;
        assertEquals("No trader sent: not all of its village's chests are loaded.", this.send("village-a", Optional.empty(), capture));
    }

    @Test
    void theOperatorsSendSaysExactlyWhyNobodyGoes() {
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.merchant, this.farmer, this.baker);
        assertTrue(this.send("village-b", Optional.empty(), capture).startsWith("No trader sent: village village-b has no merchant or trader"));
        assertTrue(this.send("village-a", Optional.of("Nobody"), capture).contains("no resident of village village-a is called Nobody"));
        this.world.time(13_000L);
        assertEquals("No trader sent: it is night.", this.send("village-a", Optional.empty(), capture));
        this.world.time(9_000L);
        assertTrue(this.send("village-a", Optional.empty(), capture).startsWith("No trader sent: it is too late in the day"));
        this.world.time(1_000L);
        final VillagerResidentView farAway = this.resident(900, "baker", "village-c", 900.0D);
        // Its nearest village is in reach however far: distance is no reason any more.
        assertFalse(this.send("village-a", Optional.empty(), VillagerResidentViews.capture(1L, this.merchant, this.farmer, farAway))
            .contains("lies within 600 blocks"));
        assertTrue(this.send("village-a", Optional.empty(), VillagerResidentViews.capture(1L, this.merchant, this.farmer))
            .contains("no other village is observed"));

        // A stand-in, for a proof where the village has no trader: the baker of village-b goes to village-a.
        this.wishes.put(this.baker.actorId(), this.wishes.get(this.farmer.actorId()));
        assertEquals("No trader sent: village village-b has nothing in its chests to give for what it looks to buy {minecraft:bucket=1}.",
            this.send("village-b", Optional.of("resident300"), capture), "barter only: it could pay for nothing");
        this.catalog.observe("village-b", this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, this.world.worldId(), 300, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 310, 64, 0)), 0L);
        this.chests.put("310,64,0", Map.of(new ItemKey("minecraft:oak_log"), 80));
        assertTrue(this.send("village-b", Optional.of("resident300"), capture).startsWith("No trader sent: no village in reach of village-b wishes "
            + "for anything its chests can spare, and no resident there can spare anything of what it looks to buy {minecraft:bucket=1}"),
            "village-a was read and holds no bucket");
        this.core.inventory.carry(this.farmer.actorId(), "minecraft:bucket", 1);
        final String sent = this.send("village-b", Optional.of("resident300"), capture);
        assertTrue(sent.startsWith("Trader Resident300 of village-b sets out for village-a"), sent);
        assertTrue(sent.endsWith("an operator sent it as a stand-in."), sent);
        assertEquals("No trader sent: Resident300 is already away.", this.send("village-b", Optional.of("Resident300"), capture));
        assertEquals(1, this.traders.lines().size());
        // Village-a is now taken as a host, so a third village's trader finds no free village in reach.
        final VillagerResidentView third = this.resident(-200, "merchant", "village-c", -200.0D);
        this.wishes.put(third.actorId(), this.wishes.get(this.farmer.actorId()));
        assertTrue(this.send("village-c", Optional.empty(), VillagerResidentViews.capture(1L, this.merchant, this.farmer, third))
            .contains("has a visitor"), "one visitor per host, its nearest included");
    }

    @Test
    void itGoesWhereItsChestsServeAWishAndSaysSoBeforehand() {
        final VillagerResidentView mason = this.resident(-200, "stone_mason", "village-c", -200.0D);
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.merchant, this.farmer, this.baker, mason);
        // Village-c is the nearer; only the baker of village-b wishes for something village-a's chest can spare.
        this.wishes.put(mason.actorId(), List.of());
        this.wishes.put(this.baker.actorId(), List.of(new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.BUILDING,
            List.of(BREAD), 5, 0, "a baker out of bread")));
        final String planned = this.traders.prospect("village-a", capture);
        assertTrue(planned.startsWith("A trader of village-a would go to village-b (292 blocks): its residents lack {minecraft:bread=5} "
            + "that home can serve (catalog worth 5.00)"), planned);
        assertTrue(planned.contains("other villages in reach: [village-c 208 blocks {}]"), planned);
        assertTrue(this.traders.lines().getFirst().startsWith("No trader is away"), "a plan sends nobody");
        final String sent = this.send("village-a", Optional.empty(), capture);
        assertTrue(sent.startsWith("Trader Resident4 of village-a sets out for village-b (292 blocks): takes {minecraft:bread=5} for its "
            + "residents' wishes and {} as surplus, looks for {minecraft:bucket=1}"), sent);
    }

    @Test
    void theLastStockedIronIngotCanReachTheVillageWithTheSaddleOrder() {
        final ItemKey iron = new ItemKey("minecraft:iron_ingot");
        this.traders = this.traders(item -> VillagerTraderRule.keeps(item, 64));
        this.chests.put("12,64,0", Map.of(iron, 1));
        this.wishes.clear();
        this.wishes.put(this.baker.actorId(), List.of(new VillagerWish(VillagerWishKind.NEED,
            VillagerWishPurpose.BUILDING, List.of(iron), 1, 0, "one iron ingot for a saddle")));
        this.pass(1L, this.merchant, this.farmer, this.baker);
        this.pass(11L, this.merchant, this.farmer, this.baker);
        final var withdrawal = this.core.inventory.transfers.getLast();
        assertEquals(ContainerTransferDirection.WITHDRAW, withdrawal.direction());
        assertEquals(1, withdrawal.amount());
        this.core.inventory.completeTransfer();
        this.pass(21L, this.merchant, this.farmer, this.baker);
        this.pass(61L, this.merchant, this.farmer, this.baker);
        assertTrue(this.traders.lines().getFirst().contains("carries {minecraft:iron_ingot=1}"));
        final var outward = this.core.navigation.requestsFor(this.merchant.actorId()).getLast();
        this.core.navigation.arrive(outward);
        this.pass(71L, this.at(this.merchant, 300.5D), this.farmer, this.baker);
        assertEquals(Map.of(this.merchant.actorId(), "village-b"), this.traders.visitors());
        assertTrue(this.traders.lines().getFirst().contains("carries {minecraft:iron_ingot=1}"));
    }

    @Test
    void restartAdoptsTheOriginalWithdrawalWithoutSubmittingItAgain(@TempDir Path directory) throws Exception {
        final var iron = new ItemKey("minecraft:iron_ingot");
        this.chests.put("12,64,0", Map.of(iron, 1));
        this.wishes.clear();
        this.wishes.put(this.baker.actorId(), List.of(new VillagerWish(VillagerWishKind.NEED,
            VillagerWishPurpose.BUILDING, List.of(iron), 1, 0, "iron for a saddle")));
        final var nativeReceipts = new HashMap<ai.epic.core.api.SubmissionKey, ExactContainerTransfer.Receipt>();
        final var submissions = new ArrayList<ExactContainerTransfer.Request>();
        this.core.inventory.exactRead = key -> {
            var receipt = nativeReceipts.get(key);
            return receipt == null ? ApiResult.failure(ApiOutcome.NOT_FOUND, "exact_container_not_found", "No original")
                : ApiResult.success(receipt);
        };
        this.core.inventory.exactSubmit = request -> {
            submissions.add(request);
            assertEquals(iron, request.item());
            assertEquals(1, request.amount());
            this.core.inventory.carry(request.actor(), request.item().value(), request.amount());
            final var receipt = new ExactContainerTransfer.Receipt(request, new ContainerTransferRequestId(UUID.randomUUID()),
                UUID.randomUUID(), ExactContainerTransfer.State.COMPLETED,
                List.of(new ExactContainerTransfer.Source(ExactContainerTransfer.Area.CONTAINER, 0, "a".repeat(64), 1)),
                OptionalLong.of(2), Optional.of(Instant.EPOCH), "completed");
            nativeReceipts.put(request.key(), receipt);
            return ApiResult.success(receipt);
        };

        final Path file = directory.resolve("villagers.db");
        try (var database = VillagerDatabase.open(file)) {
            this.store = new VillagerTraderTripStore(database);
            this.traders = this.traders(item -> VillagerTraderRule.keeps(item, 64));
            this.pass(1L, this.merchant, this.farmer, this.baker);
            this.pass(11L, this.merchant, this.farmer, this.baker);
            this.pass(21L, this.merchant, this.farmer, this.baker);
            assertEquals(1, submissions.size());
            assertEquals(1, this.store.trips().getFirst().loading().size());
            assertTrue(this.store.trips().getFirst().carried().isEmpty());
            this.traders.stop();
        }

        try (var database = VillagerDatabase.open(file)) {
            this.store = new VillagerTraderTripStore(database);
            this.store.load();
            this.traders = this.traders(item -> VillagerTraderRule.keeps(item, 64));
            this.pass(1L, this.merchant, this.farmer, this.baker);
            this.pass(11L, this.merchant, this.farmer, this.baker);
            assertEquals(Map.of(iron.value(), 1), this.store.trips().getFirst().carried());
            assertTrue(this.store.trips().getFirst().loading().isEmpty());
            assertTrue(this.core.navigation.submissions.isEmpty());
            this.pass(51L, this.merchant, this.farmer, this.baker);
            assertEquals(1, this.core.navigation.submissions.size());
            assertEquals(1, submissions.size());
            assertEquals(1, this.core.inventory.count(this.merchant.actorId(), iron.value()));
        }
    }

    @Test
    void nobodyGoesWhereNoHostWishesForAnythingAndHomeBuysNothing() {
        this.wishes.remove(this.farmer.actorId());
        this.wishes.put(this.baker.actorId(), List.of());
        final VillagerResidentCapture capture = VillagerResidentViews.capture(1L, this.merchant, this.farmer, this.baker);
        assertTrue(this.send("village-a", Optional.empty(), capture)
            .startsWith("No trader sent: no village in reach of village-a wishes for anything its chests can spare"),
            this.send("village-a", Optional.empty(), capture));
        assertTrue(this.traders.prospect("village-a", capture).startsWith("No trader would go: no village in reach"));
        this.wishes.put(this.baker.actorId(), List.of(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING,
            List.of(BUCKET), 1, 0, "a bucket nobody at village-a holds")));
        assertTrue(this.traders.prospect("village-a", capture).contains(
            "(weighed: village-b 292 blocks {}, not served [minecraft:bucket x1: home holds 0 and keeps 32])"),
            this.traders.prospect("village-a", capture));
    }

    @Test
    void aVillageSaysWhyItsTraderDoesNotSetOutOncePerChangeOfReason() throws java.io.IOException {
        // Live 2026-11-29 on the test server: no trader set out all day and nothing said why; a plan's refusal was never logged.
        final List<String> said = new ArrayList<>();
        final java.util.logging.Handler handler = whyNoTraderSetsOut(said);
        Logger.getLogger("test").addHandler(handler);
        try {
            final long period = VillagerTravellingTraders.START_PERIOD_TICKS;
            // Night: the hour keeps village-a's merchant at home; village-b has nobody who makes the trip.
            this.world.time(13_000L);
            this.pass(1L, this.merchant, this.farmer, this.baker);
            assertEquals(Set.of("No trader sets out from village-a: it is night.",
                "No trader sets out from village-b: it has no merchant or trader (its roles: [baker])."), Set.copyOf(said));
            // The same reasons at later looks, the hour worded differently by day: nothing is said again.
            this.pass(1L + period, this.merchant, this.farmer, this.baker);
            this.world.time(9_000L);
            this.pass(1L + 2 * period, this.merchant, this.farmer, this.baker);
            assertEquals(2, said.size(), said.toString());

            // The next morning its chest holds nothing above the floor of 32.
            this.world.time(24_000L + 1_000L);
            this.chests.put("12,64,0", Map.of(BREAD, 10));
            this.pass(1L + 3 * period, this.merchant, this.farmer, this.baker);
            assertEquals("No trader sets out from village-a: village village-a has nothing in its chests to give for what it looks to buy "
                + "{minecraft:bucket=1}.", said.getLast());
            this.pass(1L + 4 * period, this.merchant, this.farmer, this.baker);
            assertEquals(3, said.size(), said.toString());

            // The chest is full again, but the other village wishes for nothing it has and home looks to buy nothing.
            this.chests.put("12,64,0", Map.of(BREAD, 100));
            final List<VillagerWish> bucket = this.wishes.remove(this.farmer.actorId());
            this.wishes.put(this.baker.actorId(), List.of());
            this.pass(1L + 5 * period, this.merchant, this.farmer, this.baker);
            assertTrue(said.getLast().startsWith("No trader sets out from village-a: no village in reach of village-a wishes for anything its "
                + "chests can spare, and it looks to buy nothing"), said.getLast());
            assertEquals(4, said.size(), said.toString());

            // A trip would be worth the road again, but its merchant made one today.
            this.wishes.put(this.farmer.actorId(), bucket);
            this.store.day(this.merchant.resident().identityId(), 1L);
            this.pass(1L + 6 * period, this.merchant, this.farmer, this.baker);
            assertEquals("No trader sets out from village-a: Resident4 made a trip within the last 2 game days.", said.getLast());

            // Its days between trips are past; another owner has it, then its village's alarm is up.
            this.world.time(3L * 24_000L + 1_000L);
            this.traders.tick(1L + 7 * period, VillagerResidentViews.capture(1L + 7 * period, this.merchant, this.farmer, this.baker),
                Set.of(), Set.of(), Set.of(this.merchant.actorId()), Set.of());
            assertEquals("No trader sets out from village-a: Resident4 is not free now (asleep, on duty, held, or at other work).",
                said.getLast());
            this.traders.tick(1L + 8 * period, VillagerResidentViews.capture(1L + 8 * period, this.merchant, this.farmer, this.baker),
                Set.of("village-a"), Set.of(), Set.of(), Set.of());
            assertEquals("No trader sets out from village-a: its alarm is up.", said.getLast());
            assertEquals(7, said.size(), said.toString());
            assertTrue(this.traders.activeActorIds().isEmpty(), "nobody has set out yet");

            // Free at last: it sets out, and no reason is said.
            this.pass(1L + 9 * period, this.merchant, this.farmer, this.baker);
            assertEquals(Set.of(this.merchant.actorId()), this.traders.activeActorIds());
            assertEquals(7, said.size(), said.toString());
        } finally {
            Logger.getLogger("test").removeHandler(handler);
        }
    }

    @Test
    void aVillageWithNoChestCataloguedYetSaysSoAndNotThatItHasNothingToCarry() {
        // As at every start before the first survey: village-b has a merchant here, a well and no chest catalogued.
        final VillagerResidentView other = this.resident(300, "merchant", "village-b", 300.0D);
        final List<String> said = new ArrayList<>();
        final java.util.logging.Handler handler = whyNoTraderSetsOut(said);
        Logger.getLogger("test").addHandler(handler);
        try {
            this.pass(1L, this.farmer, other);
        } finally {
            Logger.getLogger("test").removeHandler(handler);
        }
        assertEquals(Set.of("No trader sets out from village-a: it has no merchant or trader (its roles: [farmer]).",
            "No trader sets out from village-b: none of its storage chests is catalogued yet."), Set.copyOf(said));
    }

    /** @return a handler that gathers the lines saying why no trader sets out from a village */
    private static java.util.logging.Handler whyNoTraderSetsOut(final List<String> said) {
        return new java.util.logging.Handler() {
            @Override
            public void publish(final java.util.logging.LogRecord record) {
                if (record.getMessage().startsWith("No trader sets out from ")) {
                    said.add(record.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
    }

    /** Runs a trip up to the trader standing in the host village; @return its view there. */
    private VillagerResidentView arrive() {
        this.pass(1L, this.merchant, this.farmer, this.baker);
        this.pass(11L, this.merchant, this.farmer, this.baker);
        this.core.inventory.completeTransfer();
        this.pass(21L, this.merchant, this.farmer, this.baker);
        this.pass(61L, this.merchant, this.farmer, this.baker);
        this.core.navigation.arrive(this.core.navigation.requestsFor(this.merchant.actorId()).getLast());
        final VillagerResidentView there = this.at(this.merchant, 300.5D);
        this.pass(81L, there, this.farmer, this.baker);
        assertEquals(1, this.traders.visitors().size());
        return there;
    }

    private String send(final String village, final Optional<String> standIn, final VillagerResidentCapture capture) {
        return this.traders.send(village, standIn, 1L, capture, Set.of(), Set.of());
    }

    private void pass(final long tick, final VillagerResidentView... views) {
        this.engagements.expire(tick);
        this.traders.tick(tick, VillagerResidentViews.capture(tick, views), Set.of(), Set.of(), Set.of(), Set.of());
    }

    private VillagerTravellingTraders traders() {
        return this.traders(item -> 32);
    }

    private VillagerTravellingTraders traders(final java.util.function.ToIntFunction<ItemKey> floor) {
        final VillagerTravellingTraders created = new VillagerTravellingTraders(
            this.core.navigation, this.core.inventory, this.core.workOutcomes(), this.catalog,
            new VillagerStorehouse.ContentsReader() {
                @Override
                public Map<ItemKey, Integer> contents(final org.bukkit.World chestWorld, final int x, final int y, final int z) {
                    return VillagerTravellingTradersTest.this.chests.getOrDefault(x + "," + y + "," + z, Map.of());
                }

                @Override
                public boolean loaded(final org.bukkit.World chestWorld, final int x, final int y, final int z) {
                    return VillagerTravellingTradersTest.this.chestsLoaded;
                }
            },
            floor, item -> 1.0D, (held, item) -> 0, actorId -> ApiResult.success(this.wishes.getOrDefault(actorId, List.of())), this.engagements,
            actorId -> Optional.ofNullable(this.identities.get(actorId)), this.store, village -> village, Logger.getLogger("test")
        );
        created.onVisits((visit, arrived) -> this.events.add((arrived ? "arrived " : "left ") + visit.hostVillage()));
        return created;
    }

    private boolean chestsLoaded = true;

    private VillagerResidentView resident(final int bedX, final String profession, final String village, final double centerX) {
        final VillageBedOwnerKey owner = new VillageBedOwnerKey(this.world.worldId(), bedX, 64, 0, profession, "male");
        final VillagerResident resident = new VillagerResident(owner, UUID.randomUUID(), "Resident" + bedX, VillagerScheduleKind.STANDARD, 0L);
        this.identities.put(owner.actorId(), resident.identityId());
        this.core.inventory.carry(owner.actorId(), "minecraft:bread", 0);
        return new VillagerResidentView(
            resident, VillagerCoreApiFixture.snapshot(owner.actorId(), owner.ownerKey(),
                VillagerCoreApiFixture.position(bedX + 0.5D, 64.0D, 0.5D), true, UUID.randomUUID()),
            this.world.world(), this.world.location(bedX + 0.5D, 64.0D, 0.5D), VillagerDailyPhase.ACTIVE, false, village,
            this.world.location(centerX, 64.0D, 0.0D)
        );
    }

    private VillagerResidentView at(final VillagerResidentView view, final double x) {
        return new VillagerResidentView(view.resident(), view.snapshot(), view.world(), this.world.location(x, 64.0D, 0.5D),
            view.phase(), view.onDuty(), view.villageKey(), view.villageCenter());
    }
}
