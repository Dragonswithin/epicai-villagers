package ai.epic.villagers.runtime;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.ArrivalEnvelope;
import ai.epic.core.api.navigation.GoalSequence;
import ai.epic.core.api.navigation.GroundGait;
import ai.epic.core.api.navigation.NavigationConstraints;
import ai.epic.core.api.navigation.NavigationMode;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.SurfaceRoutePreference;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.List;
import org.bukkit.Location;

/**
 * Builds the Core navigation requests Villagers submits: single-goal walks, finite itineraries
 * with a pause at each stop, and cyclic patrols that halt at their posts.
 *
 * <p>Every village route is dry: doors may be used, water, portals, block mutation, and
 * emergency terrain escape may not, drops are capped at {@link #MAX_SAFE_DROP_BLOCKS}, and the
 * captured surface is preferred so residents follow village ground rather than cut corners.
 * Arrival is a grounded stance in the target block ({@link #beside}: up to two above or below it). Core still chooses every route. The one exception is
 * {@link #wading}: the same walk with water allowed, asked once of a resident cut off from home, shelter or food
 * ({@link VillagerCutOff}).</p>
 */
public final class VillagerNavigationRequests {
    static final double MAX_SAFE_DROP_BLOCKS = 3.0D;
    static final NavigationConstraints DRY_VILLAGE_ROUTE = new NavigationConstraints(
        true, false, false, false, false, false, MAX_SAFE_DROP_BLOCKS,
        SurfaceRoutePreference.PREFER_SURFACE, false
    );
    static final ArrivalEnvelope VILLAGE_ARRIVAL = new ArrivalEnvelope(1.0D, 1.0D, true);
    /**
     * Arrival beside a block column whose ground level is unread: the target cell's column, up to two blocks above or
     * below. No more, since Core's catalog also takes a stance whose footprint rests on a neighbouring higher surface,
     * and a wall's or a light post's top is three or more above its foot.
     */
    static final ArrivalEnvelope BESIDE_ARRIVAL = new ArrivalEnvelope(1.0D, 2.0D, true);
    /** A dry village route that may break and place under a request's route mutation authorization. */
    static final NavigationConstraints CLIMBING_ROUTE = new NavigationConstraints(
        true, false, false, true, true, false, MAX_SAFE_DROP_BLOCKS, SurfaceRoutePreference.PREFER_SURFACE, false
    );
    /** The purpose a resident cut off from home or shelter digs its way out under. */
    static final String DIGGING_OUT = "villagers_cut_off";
    /** How long such a way out's authorization lasts. */
    static final java.time.Duration DIGGING_OUT_LIFETIME = java.time.Duration.ofMinutes(10);
    /** A village route that may swim, for a resident cut off from home, shelter or food: nothing else differs. */
    static final NavigationConstraints WADING_ROUTE = new NavigationConstraints(
        true, true, false, false, false, false, MAX_SAFE_DROP_BLOCKS,
        SurfaceRoutePreference.PREFER_SURFACE, false
    );

    private VillagerNavigationRequests() {
    }

    /**
     * Builds a single-goal walk to a stand point.
     *
     * @param actorId resident to move
     * @param target world-backed stand point
     * @param priority request priority
     * @return the request
     */
    public static NavigationRequest visit(
        final ActorId actorId,
        final Location target,
        final NavigationPriority priority
    ) {
        return new NavigationRequest(
            VillagerOwnership.PLUGIN_KEY,
            actorId,
            VillagerWorldPositions.of(target),
            priority,
            NavigationMode.PHYSICAL,
            DRY_VILLAGE_ROUTE,
            VILLAGE_ARRIVAL,
            GroundGait.WALK
        );
    }

    /**
     * Builds a walk to ground beside a column of blocks that holds no stance itself, such as a wall under construction.
     * The target is the cell beside the column at the level of its foot; the ground there is not known when its chunk
     * is unloaded, so arrival takes the nearest grounded stance in that cell's column up to
     * {@link #BESIDE_ARRIVAL}'s vertical radius above or below.
     *
     * @param actorId resident to move
     * @param target the cell beside the column, world-backed
     * @param priority request priority
     * @return the request
     */
    static NavigationRequest beside(final ActorId actorId, final Location target, final NavigationPriority priority) {
        return new NavigationRequest(VillagerOwnership.PLUGIN_KEY, actorId, VillagerWorldPositions.of(target), priority,
            NavigationMode.PHYSICAL, DRY_VILLAGE_ROUTE, BESIDE_ARRIVAL, GroundGait.WALK);
    }

    /** Targets the center of a known indoor guest cell. An adjacent door or outer wall is outside the arrival radius. */
    static NavigationRequest indoorGuest(ActorId actor, Location place, boolean wading) {
        var center = new Location(place.getWorld(), place.getBlockX() + 0.5D, place.getY(), place.getBlockZ() + 0.5D);
        return new NavigationRequest(VillagerOwnership.PLUGIN_KEY, actor, VillagerWorldPositions.of(center),
            NavigationPriority.ROUTINE, NavigationMode.PHYSICAL, wading ? WADING_ROUTE : DRY_VILLAGE_ROUTE,
            new ArrivalEnvelope(0.45D, 0.45D, true), GroundGait.WALK);
    }

    /**
     * Builds a single-goal walk to a stand point that may swim ({@link #WADING_ROUTE}), for a resident whose dry walk home,
     * to shelter or to food found no way ({@link VillagerCutOff.Verdict#WADE}).
     *
     * @param actorId resident to move
     * @param target world-backed stand point
     * @param priority request priority
     * @return the request
     */
    static NavigationRequest wading(final ActorId actorId, final Location target, final NavigationPriority priority) {
        return new NavigationRequest(
            VillagerOwnership.PLUGIN_KEY, actorId, VillagerWorldPositions.of(target), priority, NavigationMode.PHYSICAL,
            WADING_ROUTE, VILLAGE_ARRIVAL, GroundGait.WALK
        );
    }

    /**
     * Builds a single-goal walk that may dig its way where no way leads ({@link #CLIMBING_ROUTE} under Core's route
     * mutation, API 2.68), to the nearest ground above a resident whose dry walk and walk with water allowed home or to
     * shelter both found no way ({@link VillagerCutOff.Verdict#DIG}, {@link VillagerDigOutGoal}). It breaks only natural
     * ground ({@link VillagerPitExit#BROKEN_IN_A_HOLE}: soil, stone and its kin, leaves, never what villages are built of),
     * places only a carried plain block as a step, at most Core's own ceiling of changed blocks, since the ground above may
     * lie {@link VillagerDigOutGoal#RIM_BLOCKS} up and Core cuts up to three a step; Core never breaks a block a player placed. With a way that needs no change it is an ordinary walk.
     *
     * @param actorId resident to move
     * @param owner its Core owner key, for the authorization
     * @param target world-backed stand point
     * @param now when the authorization starts
     * @return the request
     */
    static NavigationRequest diggingOut(
        final ActorId actorId, final ai.epic.core.api.actor.OwnerKey owner, final Location target, final java.time.Instant now
    ) {
        return new NavigationRequest(
            VillagerOwnership.PLUGIN_KEY, actorId, VillagerWorldPositions.of(target), NavigationPriority.ROUTINE, NavigationMode.PHYSICAL,
            CLIMBING_ROUTE, VILLAGE_ARRIVAL, GroundGait.WALK
        ).withRouteMutation(new ai.epic.core.api.navigation.RouteMutationAuthorization(
            new ai.epic.core.api.world.WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, owner,
                java.util.Set.of(ai.epic.core.api.world.WorldActionKind.BREAK_BLOCK, ai.epic.core.api.world.WorldActionKind.PLACE_BLOCK),
                DIGGING_OUT, now.plus(DIGGING_OUT_LIFETIME)),
            VillagerPitExit.BROKEN_IN_A_HOLE, VillagerPitExit.PLACED,
            ai.epic.core.api.navigation.RouteMutationAuthorization.MAXIMUM_CHANGED_BLOCKS,
            VillagerPitExit.MAXIMUM_DIG_TICKS_IN_A_HOLE, false));
    }

    /** The purpose a miner descends into a cave its tunnel met under. */
    static final String CAVE_DESCENT = "villagers_cave_descent";

    /**
     * Builds a miner's walk down into a cave its mountain tunnel met ("The miner should place blocks for a
     * safe drop into the cave"): {@link #CLIMBING_ROUTE} under a route mutation that may only place, so Core builds its way
     * down a drop deeper than the safe one with carried plain blocks ({@link VillagerPitExit#PLACED}) where no ordinary way
     * reaches the landing (Core API 3.53), and breaks nothing. With a way that needs no block it is an ordinary walk.
     *
     * @param actorId the miner
     * @param owner its Core owner key, for the authorization
     * @param target the landing on the cave floor
     * @param now when the authorization starts
     * @return the request
     */
    static NavigationRequest caveDescent(
        final ActorId actorId, final ai.epic.core.api.actor.OwnerKey owner, final Location target, final java.time.Instant now
    ) {
        return new NavigationRequest(
            VillagerOwnership.PLUGIN_KEY, actorId, VillagerWorldPositions.of(target), NavigationPriority.ROUTINE, NavigationMode.PHYSICAL,
            CLIMBING_ROUTE.withSurfaceRoutePreference(ai.epic.core.api.navigation.SurfaceRoutePreference.DIRECT), VILLAGE_ARRIVAL,
            GroundGait.WALK
        ).withRouteMutation(new ai.epic.core.api.navigation.RouteMutationAuthorization(
            new ai.epic.core.api.world.WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, owner,
                java.util.Set.of(ai.epic.core.api.world.WorldActionKind.PLACE_BLOCK), CAVE_DESCENT, now.plus(DIGGING_OUT_LIFETIME)),
            java.util.Set.of(), VillagerPitExit.PLACED,
            // Core takes a dig time of 1..1200 ticks even when nothing may be broken (live on the test server 2026-12-03 a 0 here threw
            // in every coordination pass); with no breakable block it is never used.
            ai.epic.core.api.navigation.RouteMutationAuthorization.MAXIMUM_CHANGED_BLOCKS, 1, false));
    }

    /**
     * Builds a cyclic patrol through at least two stand points that halts at each post.
     *
     * @param actorId resident to move
     * @param waypoints ordered world-backed stand points, two or more in one world
     * @param dwellTicks server ticks to stand at each post, 0 to walk through
     * @param priority request priority
     * @return the request walking the waypoints until cancelled
     */
    public static NavigationRequest patrol(
        final ActorId actorId,
        final List<Location> waypoints,
        final int dwellTicks,
        final NavigationPriority priority
    ) {
        return visit(actorId, waypoints.getFirst(), priority)
            .withGoalSequence(new GoalSequence(positions(waypoints), 0, true, dwellTicks));
    }

    /**
     * Builds a finite itinerary through at least two stand points with a pause at each stop.
     *
     * <p>Core stands the actor at every stop but the last for {@code dwellTicks} and ends the
     * request {@code ARRIVED} at the last stop without a dwell, so the caller times the final
     * pause itself.</p>
     *
     * @param actorId resident to move
     * @param stops ordered world-backed stand points, two or more in one world
     * @param dwellTicks server ticks to stand at each intermediate stop
     * @param priority request priority
     * @return the request ending at the last stop
     */
    public static NavigationRequest itinerary(
        final ActorId actorId,
        final List<Location> stops,
        final int dwellTicks,
        final NavigationPriority priority
    ) {
        return visit(actorId, stops.getFirst(), priority)
            .withGoalSequence(new GoalSequence(positions(stops), 0, false, dwellTicks));
    }

    private static List<WorldPosition> positions(final List<Location> points) {
        return points.stream().map(VillagerWorldPositions::of).toList();
    }
}
