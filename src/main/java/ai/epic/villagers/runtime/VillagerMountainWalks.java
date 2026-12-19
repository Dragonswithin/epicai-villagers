package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.ArrivalEnvelope;
import ai.epic.core.api.navigation.GroundGait;
import ai.epic.core.api.navigation.NavigationConstraints;
import ai.epic.core.api.navigation.NavigationMode;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.navigation.SurfaceRoutePreference;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import org.bukkit.Location;

/**
 * Holds the one Core walk of each village's mountain trip ({@link VillagerMountainIron}; "they should
 * walk to the mountain mine"): out to the stand before the tunnel's mouth, in to the shelter behind the mouth before it
 * is shut for the night, home to the village's centre in the morning, down into a cave the tunnel met, building a safe
 * drop with placed blocks ({@link #descend}), and back into the tunnel when attacked there ({@link VillagerCaveVisit}).
 * The walks in, down and back go on foot.
 *
 * <p>Each walk is one durable Core navigation goal on the dry village route ({@link VillagerNavigationRequests}). The walk
 * out and home goes as a trader's road ({@link #mode}: on foot near players, carried on where none sees it); the walk in
 * lies under the slope, is asked {@link SurfaceRoutePreference#DIRECT} and goes on foot. Another owner's walks of the miner end first
 * ({@code release}). {@link #ended} hands back each walk Core has ended, or that ran longer than its timeout and is
 * cancelled; {@link #preempt} and {@link #stop} cancel walks. What an end means for the trip is the coordinator's.
 * Memory only; server-thread only.</p>
 */
final class VillagerMountainWalks {
    /** Where a walk goes. */
    enum Purpose { OUT, IN, HOME, DOWN, BACK }

    /**
     * A walk that ended.
     *
     * @param villageKey the trip's village
     * @param miner the walker
     * @param purpose where it went
     * @param arrived whether Core says it arrived
     * @param code Core's end code, or {@code timed_out}
     */
    record Ended(String villageKey, ActorId miner, Purpose purpose, boolean arrived, String code) {
    }

    private record Walk(ActorId miner, NavigationRequestId id, Purpose purpose, long deadline) {
    }

    private final NavigationService navigation;
    private final VillagerNavigationOutcomes outcomes;
    private final Consumer<ActorId> release;
    private final Map<String, Walk> walks = new HashMap<>();

    /**
     * @param navigation Core navigation
     * @param outcomes navigation ends learnt from Core's events
     * @param release ends a miner's patrol or stroll before its walk
     */
    VillagerMountainWalks(final NavigationService navigation, final VillagerNavigationOutcomes outcomes, final Consumer<ActorId> release) {
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.release = Objects.requireNonNull(release, "release");
    }

    /** @return whether a walk of the village's trip runs */
    boolean walking(final String villageKey) {
        return this.walks.containsKey(villageKey);
    }

    /**
     * Asks Core for a walk.
     *
     * @param villageKey the trip's village
     * @param miner the walker
     * @param purpose where it goes
     * @param target the goal
     * @param arrival where around the goal it may end
     * @param timeoutTicks how long it may run
     * @param tick server tick
     * @return Core's refusal code, empty when the walk runs
     */
    /**
     * How a walk travels: the long walk out and home as a trader's road does ({@link NavigationMode#SIMULATED_TRANSIT}: on
     * foot near players, carried on where none sees it), the short walk inside the tunnel on foot. Live 2026-12-01 on
     * the test server Greywell's miner walked out 248 blocks on foot, and Core ended it ({@code navigation_failed_planning_limit}):
     * the only dry way round a lake led away from the tunnel for over 260 blocks.
     *
     * @param purpose where it goes
     * @return the navigation mode
     */
    static NavigationMode mode(final Purpose purpose) {
        return purpose == Purpose.OUT || purpose == Purpose.HOME ? NavigationMode.SIMULATED_TRANSIT : NavigationMode.PHYSICAL;
    }

    Optional<String> walk(final String villageKey, final ActorId miner, final Purpose purpose, final Location target,
        final ArrivalEnvelope arrival, final long timeoutTicks, final long tick) {
        final NavigationConstraints route = purpose == Purpose.IN || purpose == Purpose.BACK
            ? VillagerNavigationRequests.DRY_VILLAGE_ROUTE.withSurfaceRoutePreference(SurfaceRoutePreference.DIRECT)
            : VillagerNavigationRequests.DRY_VILLAGE_ROUTE;
        return this.submit(villageKey, miner, purpose, new NavigationRequest(VillagerOwnership.PLUGIN_KEY,
            miner, VillagerWorldPositions.of(target), NavigationPriority.ROUTINE, mode(purpose), route, arrival,
            GroundGait.WALK), timeoutTicks, tick);
    }

    /**
     * Walks a miner down into a cave its tunnel met, placing blocks for a safe drop ({@link VillagerNavigationRequests#caveDescent}).
     *
     * @return Core's refusal code, or empty once the walk is under way
     */
    Optional<String> descend(final String villageKey, final ActorId miner, final ai.epic.core.api.actor.OwnerKey owner,
        final Location landing, final long timeoutTicks, final long tick) {
        return this.submit(villageKey, miner, Purpose.DOWN,
            VillagerNavigationRequests.caveDescent(miner, owner, landing, java.time.Instant.now()), timeoutTicks, tick);
    }

    private Optional<String> submit(final String villageKey, final ActorId miner, final Purpose purpose, final NavigationRequest request,
        final long timeoutTicks, final long tick) {
        this.release.accept(miner);
        final ApiResult<NavigationRequestId> submitted = this.navigation.submit(request);
        if (submitted.value().isEmpty()) {
            return Optional.of(submitted.code());
        }
        this.outcomes.watch(submitted.value().orElseThrow());
        this.walks.put(villageKey, new Walk(miner, submitted.value().orElseThrow(), purpose, tick + timeoutTicks));
        return Optional.empty();
    }

    /**
     * Takes every walk Core has ended, cancelling those overdue.
     *
     * @param tick server tick
     * @return the walks that ended
     */
    List<Ended> ended(final long tick) {
        final List<Ended> ended = new ArrayList<>();
        for (Map.Entry<String, Walk> entry : Map.copyOf(this.walks).entrySet()) {
            final Walk walk = entry.getValue();
            final Optional<VillagerNavigationOutcomes.Outcome> outcome = this.outcomes.outcome(walk.id());
            if (outcome.isEmpty() && tick < walk.deadline()) {
                continue;
            }
            if (outcome.isEmpty()) {
                this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, walk.miner(), walk.id());
            }
            this.outcomes.forget(walk.id());
            this.walks.remove(entry.getKey());
            ended.add(new Ended(entry.getKey(), walk.miner(), walk.purpose(),
                outcome.filter(VillagerNavigationOutcomes.Outcome::arrived).isPresent(),
                outcome.map(VillagerNavigationOutcomes.Outcome::code).orElse("timed_out")));
        }
        return ended;
    }

    /**
     * Cancels a miner's walk because another owner now has it.
     *
     * @param miner the walker
     * @return whether it had one
     */
    boolean preempt(final ActorId miner) {
        boolean cancelled = false;
        for (Map.Entry<String, Walk> entry : Map.copyOf(this.walks).entrySet()) {
            if (entry.getValue().miner().equals(miner)) {
                this.cancel(entry.getValue());
                this.walks.remove(entry.getKey());
                cancelled = true;
            }
        }
        return cancelled;
    }

    /** Cancels every walk. */
    void stop() {
        this.walks.values().forEach(this::cancel);
        this.walks.clear();
    }

    private void cancel(final Walk walk) {
        this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, walk.miner(), walk.id());
        this.outcomes.forget(walk.id());
    }
}
