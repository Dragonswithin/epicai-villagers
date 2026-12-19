package ai.epic.villagers.runtime;

import ai.epic.core.api.navigation.FollowTarget;
import ai.epic.core.api.navigation.GroundGait;
import ai.epic.core.api.navigation.NavigationMode;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.api.VillagerRequestKind;
import ai.epic.villagers.api.VillagerResidentRequest;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.Location;

/**
 * The walks of resident requests, for {@link VillagerRequestRunner}, which submits them, follows their ends and ends the
 * requests: where a walk goes ({@link #route}: a go-to's or lead's place as {@link VillagerRequestPlaces} resolves it, or
 * the player, followed for a follow or defence), whether a lead's resident has walked on from where the lead arrived
 * ({@link #movedOn}), and the watch over a go-to, lead or come-here walk Core has sent no end for ({@link #stalled}, with
 * the per-walk {@link Watch}): once the resident has come no {@link #PROGRESS_BLOCKS} closer to its goal for
 * {@link #STALL_TICKS}, or came within reach of it ({@link #NEAR_GOAL_BLOCKS} across, {@link #NEAR_GOAL_RISE} up or down)
 * and has been carried back out of it for {@link #LEFT_GOAL_TICKS}, Core's own status decides: an end Core recorded is
 * taken as the walk's end, a route still waiting for a plan waits, and a route Core is still executing is cancelled and
 * counts as arrived if the resident ever came within reach, otherwise as {@code navigation_stalled}; while no progress is
 * made an activity line samples Core's status every {@link #SAMPLE_TICKS}. A walk Core itself ended {@code FAILED} first
 * is said in a warning ({@link #coreFailed}). It keeps no state of its own; the runner holds each walk's {@link Watch}.
 * Server-thread only.
 */
final class VillagerRequestWalks {
    /** How far the player may move from a follower before it walks again, in blocks. */
    static final double FOLLOW_FAR_BLOCKS = 4.0D;
    /** Arrival beside the player rather than on its cell. */
    static final ai.epic.core.api.navigation.ArrivalEnvelope PLAYER_ARRIVAL = new ai.epic.core.api.navigation.ArrivalEnvelope(2.5D, 2.0D, true);
    /** Kinds that walk to a place, whose walk is watched for a stall. */
    static final Set<VillagerRequestKind> TO_A_PLACE = EnumSet.of(VillagerRequestKind.GO_TO, VillagerRequestKind.LEAD);
    /**
     * How long a go-to or come-here walk may come no closer to its goal before Core's status is read,
     * in ticks: above Core's own no-progress end (1,200 applied ticks, {@code planning_limit}), so
     * Core ends a stalled walk first and this is the backstop for a route Core never ends (live
     * 2026-11-11: a far walk stood planning about 25 seconds before closing on its goal, which the
     * former 600 ticks would have called stalled).
     */
    static final long STALL_TICKS = 1_500L;
    /** How much closer to its goal, in blocks, counts as progress. */
    static final double PROGRESS_BLOCKS = 1.0D;
    /** Within this many blocks across of its goal, a stalled walk counts as arrived. */
    static final double NEAR_GOAL_BLOCKS = 6.0D;
    /** How far across the one a lead goes to may move from the walk's goal before the walk is aimed at it again. */
    static final double REAIM_BLOCKS = 3.0D;
    /** Within this many blocks up or down of its goal, a stalled walk counts as arrived (not on the roof). */
    static final double NEAR_GOAL_RISE = 2.0D;
    /** How long a walk that came within reach of its goal may carry the resident back out of reach, in ticks. */
    static final long LEFT_GOAL_TICKS = 200L;
    /** How often a walk making no progress logs Core's status as an activity line, in ticks. */
    static final long SAMPLE_TICKS = 200L;
    /** Core states in which a route is still waiting for a plan rather than walking. */
    private static final Set<ai.epic.core.api.navigation.NavigationState> WAITING_FOR_PLAN = EnumSet.of(
        ai.epic.core.api.navigation.NavigationState.QUEUED, ai.epic.core.api.navigation.NavigationState.CAPTURING,
        ai.epic.core.api.navigation.NavigationState.PLANNING
    );

    private final NavigationService navigation;
    private final VillagerRequestPlaces places;
    private final Logger logger;

    /**
     * @param navigation Core navigation, for a walk's status and its cancel
     * @param places go-to and lead place resolution
     * @param logger where stalls and Core's own failures are said
     */
    VillagerRequestWalks(final NavigationService navigation, final VillagerRequestPlaces places, final Logger logger) {
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.places = Objects.requireNonNull(places, "places");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Whether a lead to a resident ended where that resident no longer stands: it is now more than {@link #NEAR_GOAL_BLOCKS}
     * across from the goal the walk reached, and still within twelve blocks of its village's height, which a lead never
     * leaves (live 2026-11-15: a lead to Ivy took the place she stood when it began, and she had walked on by the time it
     * arrived).
     */
    boolean movedOn(
        final VillagerResidentRequest request, final VillagerResidentView view, final VillagerResidentCapture capture,
        final ai.epic.core.api.WorldPosition reached
    ) {
        return reached != null && request.action() instanceof VillagerRequestAction.Lead lead
            && lead.place() instanceof ai.epic.villagers.api.VillagerRequestPlace.Resident
            && this.places.resolve(lead.place(), view, capture)
                .filter(now -> Math.abs(now.getY() - view.villageCenter().getY()) <= ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB)
                .map(now -> Math.hypot(now.getX() - reached.x(), now.getZ() - reached.z()) > NEAR_GOAL_BLOCKS).orElse(false);
    }

    /**
     * Whether a lead to a resident under way aims where that resident no longer stands: its grounded stance now lies more
     * than {@link #REAIM_BLOCKS} across from the walk's goal (Minds, as director, 2026-11-15: re-aim once the followed body
     * has moved more than a few blocks).
     *
     * @param request the request
     * @param view the resident leading
     * @param capture the residents now
     * @param goal the goal the walk under way was given
     * @return whether to cancel the walk and aim it again
     */
    boolean drifted(
        final VillagerResidentRequest request, final VillagerResidentView view, final VillagerResidentCapture capture,
        final ai.epic.core.api.WorldPosition goal
    ) {
        return goal != null && request.action() instanceof VillagerRequestAction.Lead lead
            && lead.place() instanceof ai.epic.villagers.api.VillagerRequestPlace.Resident
            && this.places.resolve(lead.place(), view, capture)
                .map(now -> Math.hypot(now.getX() - goal.x(), now.getZ() - goal.z()) > REAIM_BLOCKS).orElse(false);
    }

    /**
     * Watches a go-to or come-here walk Core has sent no end for: once the resident has come no
     * closer to its goal for {@link #STALL_TICKS}, Core's own status decides, as the class header
     * describes.
     *
     * @return the walk's end, or null while it is still under way
     */
    VillagerNavigationOutcomes.Outcome stalled(
        final VillagerRequestRegistry.Entry entry,
        final NavigationRequestId navigationId,
        final Watch watch,
        final VillagerResidentView view,
        final long currentTick
    ) {
        final VillagerRequestKind kind = entry.request().action().kind();
        final Location at = view.position();
        final ai.epic.core.api.WorldPosition goal = watch.goal;
        if (!TO_A_PLACE.contains(kind) && kind != VillagerRequestKind.COME_HERE || at == null || goal == null) {
            return null;
        }
        final double distance = Math.sqrt(square(goal.x() - at.getX()) + square(goal.y() - at.getY()) + square(goal.z() - at.getZ()));
        final boolean nearNow = Math.hypot(goal.x() - at.getX(), goal.z() - at.getZ()) <= NEAR_GOAL_BLOCKS
            && Math.abs(goal.y() - at.getY()) <= NEAR_GOAL_RISE;
        watch.reachedNear |= nearNow;
        if (distance <= watch.closest - PROGRESS_BLOCKS) {
            watch.closest = distance;
            watch.closestSince = currentTick;
            return null;
        }
        final long idle = currentTick - watch.closestSince;
        final boolean left = watch.reachedNear && !nearNow && idle >= LEFT_GOAL_TICKS;
        if (idle < STALL_TICKS && !left) {
            if (idle >= SAMPLE_TICKS && currentTick - watch.sampledTick >= SAMPLE_TICKS) {
                watch.sampledTick = currentTick;
                this.logger.info(String.format(Locale.ROOT, "Request %s %s: no progress for %d ticks; navigation %s at %.1f,%.1f,%.1f, Core reports %s.",
                    entry.status().requestId(), kind.name().toLowerCase(Locale.ROOT), idle, navigationId.value(),
                    at.getX(), at.getY(), at.getZ(), this.seen(navigationId)));
            }
            return null;
        }
        final Optional<ai.epic.core.api.navigation.NavigationStatus> status = this.navigation.status(navigationId).value();
        final ai.epic.core.api.navigation.NavigationState state = status
            .map(ai.epic.core.api.navigation.NavigationStatus::state).orElse(ai.epic.core.api.navigation.NavigationState.FAILED);
        final String seen = status.map(found -> found.state() + " " + found.detailCode()).orElse("no status");
        switch (state) {
            case ARRIVED, CANCELLED, FAILED -> {
                this.logger.warning("Request " + entry.status().requestId() + ": Core sent no end for its navigation "
                    + navigationId.value() + "; its status reads " + seen + ".");
                return new VillagerNavigationOutcomes.Outcome(state, status.map(found -> found.detailCode()).orElse("navigation_status_missing"),
                    status.flatMap(found -> found.failure()));
            }
            default -> {
                if (WAITING_FOR_PLAN.contains(state) && !left) {
                    return null;
                }
            }
        }
        this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, entry.request().actorId(), navigationId);
        final boolean arrived = watch.reachedNear;
        this.logger.warning(String.format(Locale.ROOT,
            "Request %s %s: navigation %s %s its goal cell %.1f,%.1f,%.1f (%d ticks without coming closer, closest %.1f blocks);"
                + " now at %.1f,%.1f,%.1f, %.1f blocks away, while Core reported %s; %s",
            entry.status().requestId(), kind.name().toLowerCase(Locale.ROOT), navigationId.value(),
            left ? "carried the resident away from" : "came no closer to", goal.x(), goal.y(), goal.z(), idle, watch.closest,
            at.getX(), at.getY(), at.getZ(), distance, seen,
            arrived ? "counted as arrived, since it came within reach of the goal." : "ended navigation_stalled."));
        return arrived
            ? new VillagerNavigationOutcomes.Outcome(ai.epic.core.api.navigation.NavigationState.ARRIVED, "arrived_near", Optional.empty())
            : new VillagerNavigationOutcomes.Outcome(ai.epic.core.api.navigation.NavigationState.FAILED, "navigation_stalled", Optional.empty());
    }

    /**
     * Logs a go-to or come-here walk Core itself ended {@code FAILED} before {@link #stalled} did
     * (such as Core's own no-progress end, {@code navigation_failed_planning_limit}), with Core's
     * detail, so the two ends can be told apart in the activity log.
     */
    void coreFailed(
        final VillagerRequestRegistry.Entry entry,
        final NavigationRequestId navigationId,
        final Watch watch,
        final VillagerResidentView view,
        final VillagerNavigationOutcomes.Outcome outcome,
        final long currentTick
    ) {
        final VillagerRequestKind kind = entry.request().action().kind();
        final Location at = view.position();
        final ai.epic.core.api.WorldPosition goal = watch.goal;
        if (!TO_A_PLACE.contains(kind) && kind != VillagerRequestKind.COME_HERE || at == null || goal == null) {
            return;
        }
        final double distance = Math.sqrt(square(goal.x() - at.getX()) + square(goal.y() - at.getY()) + square(goal.z() - at.getZ()));
        this.logger.warning(String.format(Locale.ROOT,
            "Request %s %s: Core ended navigation %s %s (%s) before Villagers' stall check (%d of %d ticks without coming closer,"
                + " closest %.1f blocks); now at %.1f,%.1f,%.1f, %.1f blocks from its goal cell %.1f,%.1f,%.1f.",
            entry.status().requestId(), kind.name().toLowerCase(Locale.ROOT), navigationId.value(), outcome.code(),
            this.seen(navigationId), currentTick - watch.closestSince, STALL_TICKS,
            watch.closest == Double.MAX_VALUE ? distance : watch.closest,
            at.getX(), at.getY(), at.getZ(), distance, goal.x(), goal.y(), goal.z()));
    }

    /** @return Core's state and detail for a navigation, for a log line */
    private String seen(final NavigationRequestId requestId) {
        return this.navigation.status(requestId).value().map(found -> found.state() + " " + found.detailCode()).orElse("no status");
    }

    private static double square(final double value) {
        return value * value;
    }

    Optional<NavigationRequest> route(
        final VillagerResidentRequest request,
        final VillagerResidentView view,
        final VillagerResidentCapture capture,
        final Optional<Location> player
    ) {
        if (request.action() instanceof VillagerRequestAction.GoTo goTo) {
            return this.places.resolve(goTo.place(), view, capture)
                .map(place -> VillagerNavigationRequests.visit(request.actorId(), place, NavigationPriority.INTERACTIVE));
        }
        if (request.action() instanceof VillagerRequestAction.Lead lead) {
            return this.places.resolve(lead.place(), view, capture)
                .map(place -> VillagerNavigationRequests.visit(request.actorId(), place, NavigationPriority.INTERACTIVE));
        }
        return player.map(at -> {
            final NavigationRequest toPlayer = new NavigationRequest(
                VillagerOwnership.PLUGIN_KEY, request.actorId(), VillagerWorldPositions.of(at),
                NavigationPriority.INTERACTIVE, NavigationMode.PHYSICAL, VillagerNavigationRequests.DRY_VILLAGE_ROUTE,
                PLAYER_ARRIVAL, GroundGait.WALK
            );
            return request.action().kind() == VillagerRequestKind.COME_HERE
                ? toPlayer
                : toPlayer.withFollow(new FollowTarget(request.playerId(), FOLLOW_FAR_BLOCKS));
        });
    }

    /** One walk's watch: its goal, its closest approach and since when, whether it came within reach, the last sample. */
    static final class Watch {
        ai.epic.core.api.WorldPosition goal;
        double closest;
        long closestSince;
        boolean reachedNear;
        long sampledTick;

        /** Starts watching a new walk to a goal. */
        void start(final ai.epic.core.api.WorldPosition target, final long currentTick) {
            this.goal = target;
            this.closest = Double.MAX_VALUE;
            this.closestSince = currentTick;
            this.reachedNear = false;
            this.sampledTick = currentTick;
        }
    }
}
