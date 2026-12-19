package ai.epic.villagers;

import static ai.epic.villagers.VillagerCoreApiFixture.failure;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.navigation.GoalSequenceStatus;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationRoutePurpose;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.navigation.NavigationState;
import ai.epic.core.api.navigation.NavigationStatus;
import ai.epic.core.api.navigation.ResidencyDiagnosticsSnapshot;
import ai.epic.core.api.navigation.RouteEstimate;
import ai.epic.core.api.navigation.RouteEstimateId;
import ai.epic.core.api.navigation.RouteEstimateRequest;
import ai.epic.core.api.navigation.RoutingHealthSnapshot;
import ai.epic.core.api.navigation.StartExit;
import ai.epic.core.api.navigation.VehicleTravelGrant;
import ai.epic.core.api.navigation.VehicleTripSnapshot;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Navigation double enforcing one active request per actor, part of
 * {@link VillagerCoreApiFixture}.
 *
 * <p>Every submission is recorded; one that finds the actor already driven is refused
 * {@code CONFLICT actor_navigation_active} as Core refuses it. A test ends a request with
 * {@link #arrive} or {@link #fail}, or the code under test cancels it; each end publishes one
 * {@code NAVIGATION} event through {@link FakeEvents} as Core does ({@code navigation_arrived},
 * {@code navigation_cancelled}, {@code navigation_failed_no_route}). Status reads report the
 * recorded state with a detail of its lower-cased name and the body's place a test sets in
 * {@link #positions}. Routing health, residency,
 * goal-sequence, and route-estimate reads are unsupported.</p>
 */
public final class FakeNavigation implements NavigationService {
    public final List<NavigationRequest> submissions = new ArrayList<>();
    public java.util.function.Consumer<NavigationRequest> beforeNavigationSubmit=request->{};
    public boolean loseNavigationSubmitReply;
    public final Map<NavigationRequestId, NavigationRequest> requests = new LinkedHashMap<>();
    public final Map<NavigationRequestId, NavigationState> states = new HashMap<>();
    public final List<NavigationRequestId> cancelled = new ArrayList<>();
    /** The detail code a request's status reports, where a test set one; otherwise the state's name. */
    public final Map<NavigationRequestId, String> details = new HashMap<>();
    /** Where a request has its body now, as Core's status names it; none when absent. */
    public final Map<NavigationRequestId, WorldPosition> positions = new HashMap<>();
    /** Core's failure reason a request's status reports, where a test set one. */
    public final Map<NavigationRequestId, ai.epic.core.api.navigation.NavigationFailureReason> failures = new HashMap<>();
    public record VehicleGrantCall(PluginKey owner,ActorId actor,VehicleTravelGrant grant) { }
    public final List<VehicleGrantCall> vehicleGrantCalls=new ArrayList<>();
    public final Map<ActorId,VehicleTravelGrant> vehicleGrants=new HashMap<>();
    public final Map<ActorId,ApiResult<VehicleTravelGrant>> vehicleGrantAnswers=new HashMap<>();
    public final java.util.Set<ActorId> throwVehicleGrant=new java.util.HashSet<>();
    public final Map<ActorId,VehicleTripSnapshot> vehicleTrips=new HashMap<>();
    public final Map<ActorId,ApiResult<VehicleTripSnapshot>> vehicleTripAnswers=new HashMap<>();

    @Override public ApiResult<VehicleTravelGrant> grantVehicleTravel(PluginKey owner,ActorId actor,VehicleTravelGrant grant) {
        this.vehicleGrantCalls.add(new VehicleGrantCall(owner,actor,grant));
        if(this.throwVehicleGrant.contains(actor)){throw new IllegalStateException("lost grant reply");}
        var answer=this.vehicleGrantAnswers.getOrDefault(actor,ApiResult.success(grant));
        if(answer.succeeded()&&answer.value().filter(grant::equals).isPresent()){this.vehicleGrants.put(actor,grant);}
        return answer;
    }
    @Override public ApiResult<VehicleTripSnapshot> vehicleTrip(ActorId actor) {
        return this.vehicleTripAnswers.getOrDefault(actor,this.vehicleTrips.containsKey(actor)
            ? ApiResult.success(this.vehicleTrips.get(actor)):failure(ApiOutcome.NOT_FOUND,"vehicle_trip_not_active","no captured trip"));
    }

    private final Map<ActorId, NavigationRequestId> activeByActor = new HashMap<>();
    private final FakeEvents events;

    FakeNavigation(final FakeEvents events) {
        this.events = events;
    }

    /** @return the request ids submitted for an actor, oldest first */
    public List<NavigationRequestId> requestsFor(final ActorId actorId) {
        return this.requests.entrySet().stream()
            .filter(entry -> entry.getValue().actorId().equals(actorId))
            .map(Map.Entry::getKey)
            .toList();
    }

    /** Lets an actor's request go as Core does when it ends a road without an event, so a new one may be submitted. */
    public void activeByActorRemove(final ActorId actorId) {
        this.activeByActor.remove(actorId);
    }

    public void arrive(final NavigationRequestId requestId) {
        this.terminate(requestId, NavigationState.ARRIVED);
    }

    public void fail(final NavigationRequestId requestId) {
        this.terminate(requestId, NavigationState.FAILED);
    }

    /** Fails a request as Core does when the world on its way was not read yet, with that typed reason. */
    public void failForWorldData(final NavigationRequestId requestId) {
        this.failures.put(requestId, ai.epic.core.api.navigation.NavigationFailureReason.INCOMPLETE_WORLD_DATA);
        this.states.put(requestId, NavigationState.FAILED);
        final ActorId actorId = this.requests.get(requestId).actorId();
        this.activeByActor.remove(actorId, requestId);
        this.events.publish(CoreEventKind.NAVIGATION, actorId, requestId.value().toString(), "navigation_failed_incomplete_world_data");
    }

    private void terminate(final NavigationRequestId requestId, final NavigationState state) {
        final NavigationState previous = this.states.put(requestId, state);
        final ActorId actorId = this.requests.get(requestId).actorId();
        this.activeByActor.remove(actorId, requestId);
        if (previous == NavigationState.ARRIVED || previous == NavigationState.CANCELLED
            || previous == NavigationState.FAILED) {
            return;
        }
        this.events.publish(CoreEventKind.NAVIGATION, actorId, requestId.value().toString(), switch (state) {
            case ARRIVED -> "navigation_arrived";
            case CANCELLED -> "navigation_cancelled";
            default -> "navigation_failed_no_route";
        });
    }

    @Override
    public ApiResult<NavigationRequestId> submit(final NavigationRequest request) {
        this.submissions.add(request);
        this.beforeNavigationSubmit.accept(request);
        if (this.activeByActor.containsKey(request.actorId())) {
            return failure(ApiOutcome.CONFLICT, "actor_navigation_active", "actor already has an active navigation request");
        }
        final NavigationRequestId requestId = NavigationRequestId.random();
        this.requests.put(requestId, request);
        this.states.put(requestId, NavigationState.QUEUED);
        this.activeByActor.put(request.actorId(), requestId);
        if(this.loseNavigationSubmitReply){throw new IllegalStateException("lost accepted navigation reply");}
        return ApiResult.accepted(requestId);
    }

    @Override
    public ApiResult<NavigationStatus> status(final NavigationRequestId requestId) {
        final NavigationRequest request = this.requests.get(requestId);
        if (request == null) {
            return failure(ApiOutcome.NOT_FOUND, "navigation_request_not_found", "unknown");
        }
        final NavigationState state = this.states.get(requestId);
        return ApiResult.success(new NavigationStatus(
            requestId, request.actorId(), state, request.target(), Optional.ofNullable(this.positions.get(requestId)),
            switch (state) {
                case SIMULATING -> NavigationRoutePurpose.SIMULATED_TRANSIT;
                case ARRIVED, MOVING, REPLANNING, PORTAL_TRANSITION -> NavigationRoutePurpose.GOAL;
                default -> NavigationRoutePurpose.NONE;
            },
            0, 0, false, Optional.ofNullable(this.failures.get(requestId)),
            this.details.getOrDefault(requestId, state.name().toLowerCase(java.util.Locale.ROOT)),
            Optional.empty(), 1, Instant.now(), StartExit.UNKNOWN
        ));
    }

    @Override
    public ApiResult<NavigationStatus> cancel(final PluginKey submitter, final ActorId actorId, final NavigationRequestId requestId) {
        if (!this.requests.containsKey(requestId)) {
            return failure(ApiOutcome.NOT_FOUND, "navigation_request_not_found", "unknown");
        }
        this.cancelled.add(requestId);
        this.terminate(requestId, NavigationState.CANCELLED);
        return this.status(requestId);
    }

    /** Core's planner health as a test sets it; unset, the fixture answers unsupported. */
    public RoutingHealthSnapshot health;

    @Override
    public ApiResult<RoutingHealthSnapshot> routingHealth() {
        return this.health != null ? ApiResult.success(this.health)
            : failure(ApiOutcome.UNSUPPORTED, "routing_health_unsupported", "fixture");
    }

    @Override
    public ApiResult<ResidencyDiagnosticsSnapshot> residency() {
        return failure(ApiOutcome.UNSUPPORTED, "residency_unsupported", "fixture");
    }

    @Override
    public ApiResult<GoalSequenceStatus> goalSequence(final NavigationRequestId requestId) {
        return failure(ApiOutcome.NOT_FOUND, "navigation_request_not_found", "fixture");
    }

    /** Optional capture and result functions for a fixture that exercises Core route estimates. */
    public java.util.function.Function<RouteEstimateRequest, ApiResult<RouteEstimateId>> estimateRequest =
        request -> failure(ApiOutcome.UNSUPPORTED, "route_estimate_unsupported", "fixture");
    public java.util.function.Function<RouteEstimateId, ApiResult<RouteEstimate>> estimateResult =
        id -> failure(ApiOutcome.UNSUPPORTED, "route_estimate_unsupported", "fixture");

    @Override
    public ApiResult<RouteEstimateId> estimate(final RouteEstimateRequest request) {
        return this.estimateRequest.apply(request);
    }

    @Override
    public ApiResult<RouteEstimate> estimateStatus(final RouteEstimateId id) {
        return this.estimateResult.apply(id);
    }
}
