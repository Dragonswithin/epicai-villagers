package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.SurfaceRoutePreference;
import ai.epic.villagers.VillagerWorldFixture;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link VillagerNavigationRequests}: dry visit constraints, dwelling patrols, itineraries. */
final class VillagerNavigationRequestsTest {
    @Test
    void visitsAreDryGroundedSingleGoals() {
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final ActorId actorId = ActorId.random();

        final NavigationRequest request = VillagerNavigationRequests.visit(
            actorId, world.location(3.5D, 64.0D, 4.5D), NavigationPriority.ROUTINE
        );

        assertEquals(VillagerOwnership.PLUGIN_KEY, request.submitter());
        assertEquals(actorId, request.actorId());
        assertTrue(request.constraints().allowDoors());
        assertFalse(request.constraints().allowWater());
        assertFalse(request.constraints().allowBlockBreaking());
        assertFalse(request.constraints().allowEmergencyTerrainEscape());
        assertEquals(SurfaceRoutePreference.PREFER_SURFACE, request.constraints().surfaceRoutePreference());
        assertTrue(request.arrival().requireStableSupport());
        assertTrue(request.goalSequence().isEmpty());
        assertEquals(3.5D, request.target().x());
    }

    @Test
    void patrolsAreCyclicGoalSequencesThatHaltAtEachPost() {
        final VillagerWorldFixture world = new VillagerWorldFixture();

        final NavigationRequest request = VillagerNavigationRequests.patrol(
            ActorId.random(),
            List.of(world.location(0.5D, 64.0D, 0.5D), world.location(8.5D, 64.0D, 0.5D), world.location(8.5D, 64.0D, 8.5D)),
            60,
            NavigationPriority.ROUTINE
        );

        assertTrue(request.goalSequence().orElseThrow().cyclic());
        assertEquals(60, request.goalSequence().orElseThrow().dwellTicks());
        assertEquals(3, request.goalSequence().orElseThrow().goals().size());
        assertEquals(request.target(), request.goalSequence().orElseThrow().activeGoal());
    }

    @Test
    void aCaveDescentIsACoreValidPlaceOnlyClimbingWalk() {
        // Live on the test server 2026-12-03 the descent's route mutation was refused by Core's own constructor (a dig time of 0) in
        // every coordination pass; building the request here runs that same validation.
        final VillagerWorldFixture world = new VillagerWorldFixture();
        final NavigationRequest request = VillagerNavigationRequests.caveDescent(ActorId.random(),
            new ai.epic.core.api.actor.OwnerKey("epicai-villagers", "miner"), world.location(0.5D, 40.0D, 0.5D),
            java.time.Instant.EPOCH);
        final var mutation = request.routeMutation().orElseThrow();
        assertTrue(mutation.mayPlace());
        assertFalse(mutation.mayBreak());
        assertEquals(40.0D, request.target().y());
    }

    @Test
    void itinerariesAreFiniteSequencesWithAPauseAtEachStop() {
        final VillagerWorldFixture world = new VillagerWorldFixture();

        final NavigationRequest request = VillagerNavigationRequests.itinerary(
            ActorId.random(),
            List.of(world.location(0.5D, 64.0D, 0.5D), world.location(8.5D, 64.0D, 0.5D)),
            80,
            NavigationPriority.ROUTINE
        );

        assertFalse(request.goalSequence().orElseThrow().cyclic());
        assertEquals(80, request.goalSequence().orElseThrow().dwellTicks());
        assertEquals(0.5D, request.target().x());
        assertFalse(request.constraints().allowWater());
    }
}
