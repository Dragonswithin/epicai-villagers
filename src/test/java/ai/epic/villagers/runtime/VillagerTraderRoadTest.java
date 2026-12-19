package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.NavigationMode;
import ai.epic.villagers.VillagerCoreApiFixture;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerScheduleKind;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerVisitId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link VillagerTraderRoad} against Core fakes: a trader is sent to a village's meeting well, to
 * its chest when the well was refused, and to its middle when the village has neither; taking a road submits one
 * simulated transit, notes it on the trip and stores the trip; the road reads under way, then arrived or failed as
 * Core's status says, and a failure whose detail begins {@link VillagerTravellingTraders#NO_WAY_OUT} marks the
 * trip shut in; a road taken to no target, or never asked, has failed; and a trader standing at its target counts
 * as arrived when Core gives no status; a road Core no longer has, of a trader with a body, has arrived in the
 * village it led to and ended short anywhere else, once it is a minute old; a cancel is believed only at the read
 * after it; and a road of the same leg Core still has under way is taken up again, not asked twice, and kept when
 * Core refuses a second one while it still drives the trader.
 */
final class VillagerTraderRoadTest {
    private final VillagerCoreApiFixture core = new VillagerCoreApiFixture();
    private final VillagerWorldFixture world = new VillagerWorldFixture();
    private final VillagerVillageFeatureCatalog catalog = new VillagerVillageFeatureCatalog(
        (kind, observedWorld, x, y, z) -> new Location(observedWorld, x + 0.5D, y, z + 0.5D)
    );
    private final VillagerResidentView merchant = VillagerResidentViews.view(
        this.world, 4, "merchant", VillagerScheduleKind.STANDARD, VillagerDailyPhase.ACTIVE, false
    );
    private final List<VillagerTraderTrip> saved = new ArrayList<>();
    private final List<VillagerTraderTrip> freed = new ArrayList<>();
    private final VillagerTraderRoad road = new VillagerTraderRoad(
        this.core.navigation, this.core.inventory, this.catalog, key -> key, Logger.getLogger("test"), this.saved::add, this.freed::add);

    @Test
    void aTraderIsSentToTheWellElseAChestElseTheMiddle() {
        final VillagerResidentCapture capture = VillagerResidentViews.capture(0L, this.merchant);
        final String key = this.merchant.villageKey();
        final Location centre = capture.villages().get(key).center();
        final Optional<WorldPosition> middle = this.road.target(key, this.world.worldId(), capture, Set.of());
        assertEquals(centre.getX(), middle.orElseThrow().x());
        assertTrue(this.road.target("village-unseen", this.world.worldId(), capture, Set.of()).isEmpty());

        this.catalog.observe(key, this.world.world(), List.of(
            new VillagerFeatureSighting(VillagerVillageFeatureKind.STORAGE, this.world.worldId(), 12, 64, 0),
            new VillagerFeatureSighting(VillagerVillageFeatureKind.MEETING_WELL, this.world.worldId(), 30, 64, 0)), 0L);
        assertEquals(30.5D, this.road.target(key, this.world.worldId(), capture, Set.of()).orElseThrow().x());
        assertEquals(12.5D, this.road.target(key, this.world.worldId(), capture, Set.of("30,64,0")).orElseThrow().x(),
            "a well Core could not set it down at is passed over");
    }

    @Test
    void aRoadTakenIsFollowedToItsEnd() {
        final VillagerTraderTrip trip = this.trip();
        assertEquals(VillagerTraderRoad.State.FAILED, this.road.followed(trip, this.merchant, false, 0L), "no road was asked");
        this.road.take(trip, VillagerTraderTrip.Phase.OUTBOUND, Optional.empty(), 0L);
        assertTrue(this.core.navigation.submissions.isEmpty(), "no target, no request");
        assertNull(trip.transit);

        final WorldPosition target = VillagerCoreApiFixture.position(300.5D, 64.0D, 0.5D);
        this.road.take(trip, VillagerTraderTrip.Phase.OUTBOUND, Optional.of(target), 10L);
        assertEquals(1, this.core.navigation.submissions.size());
        assertEquals(NavigationMode.SIMULATED_TRANSIT, this.core.navigation.submissions.getFirst().mode());
        assertEquals(VillagerTraderTrip.Phase.OUTBOUND, trip.phase);
        assertEquals(target, trip.target);
        assertEquals(2, trip.roads);
        assertEquals(List.of(trip), this.saved);
        assertEquals(VillagerTraderRoad.State.UNDER_WAY, this.road.followed(trip, this.merchant, false, 20L));
        this.core.navigation.arrive(trip.transit);
        assertEquals(VillagerTraderRoad.State.ARRIVED, this.road.followed(trip, this.merchant, false, 30L));
    }

    @Test
    void ARoadThatCannotBeginOnFootMarksTheTripShutIn() {
        final VillagerTraderTrip trip = this.trip();
        this.road.take(trip, VillagerTraderTrip.Phase.RETURNING, Optional.of(VillagerCoreApiFixture.position(300.5D, 64.0D, 0.5D)), 0L);
        this.core.navigation.details.put(trip.transit, VillagerTravellingTraders.NO_WAY_OUT + "no_route");
        this.core.navigation.fail(trip.transit);
        assertEquals(VillagerTraderRoad.State.FAILED, this.road.followed(trip, this.merchant, false, 10L));
        assertTrue(trip.noWayOut);
        assertEquals(trip.transit, trip.reportedEnd, "the end is said once");
        assertTrue(this.freed.isEmpty());
    }

    @Test
    void aTraderAtItsTargetHasArrivedWhenCoreGivesNoStatus() {
        final VillagerTraderTrip trip = this.trip();
        trip.transit = ai.epic.core.api.navigation.NavigationRequestId.random();
        trip.target = VillagerCoreApiFixture.position(900.5D, 64.0D, 0.5D);
        assertEquals(VillagerTraderRoad.State.UNDER_WAY, this.road.followed(trip, this.merchant, false, 10L));
        assertTrue(trip.statusMissing);
        trip.target = VillagerCoreApiFixture.position(this.merchant.position().getX() + 3.0D, 64.0D, this.merchant.position().getZ());
        assertEquals(VillagerTraderRoad.State.ARRIVED, this.road.followed(trip, this.merchant, false, 20L));
    }

    @Test
    void aRoadCoreNoLongerHasIsSettledFromWhereTheTraderStands() {
        final VillagerTraderTrip trip = this.trip();
        trip.transit = ai.epic.core.api.navigation.NavigationRequestId.random();
        // Taken up after a restart: no target is kept, and the road is old.
        trip.distance = 2_000.0D;
        final long now = VillagerTraderRoad.SETTLE_AFTER_TICKS;
        assertEquals(VillagerTraderRoad.State.UNDER_WAY, this.road.followed(trip, this.merchant, true, now - 1L), "a road just asked is left");
        assertEquals(VillagerTraderRoad.State.ARRIVED, this.road.followed(trip, this.merchant, true, now), "in the village the road led to");
        assertEquals(VillagerTraderRoad.State.FAILED, this.road.followed(trip, this.merchant, false, now), "anywhere else it ended short");
        assertEquals(trip.transit, trip.reportedEnd, "said once");
        assertEquals(VillagerTraderRoad.State.UNDER_WAY, this.road.followed(trip, null, false, now), "with no body it may still be on the road");
    }

    @Test
    void aRoadOfTheSameLegCoreStillHasIsTakenUpAgainAndNotAskedTwice() {
        final VillagerTraderTrip trip = this.trip();
        final WorldPosition target = VillagerCoreApiFixture.position(300.5D, 64.0D, 0.5D);
        this.road.take(trip, VillagerTraderTrip.Phase.RETURNING, Optional.of(target), 0L);
        final ai.epic.core.api.navigation.NavigationRequestId first = trip.transit;
        this.core.navigation.states.put(first, ai.epic.core.api.navigation.NavigationState.SIMULATING);

        // Written off by the owner, yet Core reads it under way for this trader: taken up, nothing submitted.
        this.road.take(trip, VillagerTraderTrip.Phase.RETURNING, Optional.of(target), 300L);
        assertEquals(1, this.core.navigation.submissions.size());
        assertEquals(first, trip.transit);
        assertEquals(1, trip.roads, "no new road counted");

        // Ended in Core and still holding the trader: the new road is refused and the earlier one is kept to read.
        this.core.navigation.states.put(first, ai.epic.core.api.navigation.NavigationState.CANCELLED);
        this.road.take(trip, VillagerTraderTrip.Phase.RETURNING, Optional.of(target), 600L);
        assertEquals(2, this.core.navigation.submissions.size());
        assertEquals(first, trip.transit);

        // Ended and let go: a second road runs.
        this.core.navigation.activeByActorRemove(trip.actorId);
        this.road.take(trip, VillagerTraderTrip.Phase.RETURNING, Optional.of(target), 900L);
        assertEquals(3, this.core.navigation.submissions.size());
        assertTrue(!first.equals(trip.transit));
    }

    @Test
    void aCancelIsBelievedOnlyAtTheReadAfterIt() {
        final VillagerTraderTrip trip = this.trip();
        this.road.take(trip, VillagerTraderTrip.Phase.OUTBOUND, Optional.of(VillagerCoreApiFixture.position(300.5D, 64.0D, 0.5D)), 0L);
        this.core.navigation.states.put(trip.transit, ai.epic.core.api.navigation.NavigationState.CANCELLED);
        assertEquals(VillagerTraderRoad.State.UNDER_WAY, this.road.followed(trip, this.merchant, false, 10L), "a body, but the first read");
        this.core.navigation.states.put(trip.transit, ai.epic.core.api.navigation.NavigationState.SIMULATING);
        assertEquals(VillagerTraderRoad.State.UNDER_WAY, this.road.followed(trip, null, false, 11L), "the trip went on");
        this.core.navigation.states.put(trip.transit, ai.epic.core.api.navigation.NavigationState.CANCELLED);
        assertEquals(VillagerTraderRoad.State.UNDER_WAY, this.road.followed(trip, this.merchant, false, 12L), "a new first read");
        assertEquals(VillagerTraderRoad.State.FAILED, this.road.followed(trip, this.merchant, false, 13L), "still ended: believed");
    }

    private VillagerTraderTrip trip() {
        final ActorId actorId = this.merchant.actorId();
        return new VillagerTraderTrip(VillagerVisitId.random(), actorId, UUID.randomUUID(), "Merchant", this.merchant.villageKey(),
            "village-b", 0L, false);
    }
}
