package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.ArrivalEnvelope;
import ai.epic.core.api.navigation.GroundGait;
import ai.epic.core.api.navigation.NavigationMode;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.navigation.NavigationState;
import ai.epic.core.api.navigation.NavigationStatus;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.mining.VillagerDirtPitLayout;
import ai.epic.villagers.mining.VillagerDirtPitStore;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.bukkit.World;

/**
 * Walks a village's chosen digger to its dirt pit while the pit's next cell lies in a chunk that is not loaded, with
 * one durable Core navigation goal, so that {@link VillagerDirtPit} can read that cell and ask for its dig once the
 * digger stands there.
 *
 * <p>Core keeps loaded only the chunks round resident bodies, and the pit reads a cell's block before it asks Core to
 * break it, so a pit beyond its village's houses was dug only while some resident happened to stand near. Live
 * 2026-11-30 on the test server: in two hours Firholt and Stonefield said 142 times that their pit's next cell was not loaded and
 * dug four cells between them, while Firholt lacked 130 dirt to mend its ground; Firholt's pit lay about 90 blocks from
 * its houses, Stonefield's about 50.</p>
 *
 * <p>{@link VillagerDirtPit} owns who digs, when a village is short, what a walk's end means (the dig on arrival, the
 * pit's rest and every line said) and the report of the walking digger as driven by the pit; this owner holds the one
 * request of each village, since a village has one digger at a time. {@link #start} submits a routine dry village walk
 * to the ground beside the middle of the pit's stepped side, the side its layers walk out by, at the level of its rim
 * ({@link #rim}), with {@link #AT_THE_RIM} as its arrival. The place comes from the pit's own corner and surface height
 * ({@link VillagerDirtPitStore.Pit}), so nothing is read from the ground that is not loaded. {@link #follow} reads
 * Core's status and never moves the body itself: a walk still running after {@link #WALK_TIMEOUT_TICKS} is cancelled in
 * Core, and a walk Core failed, cancelled for somebody else or no longer knows is reported with Core's own reason; a
 * status Core could not give for another cause leaves the walk running until it is overdue. {@link #release} cancels a
 * village's walk in Core for the pit, and {@link #stop} cancels them all. Core accepts a request submitted for the
 * digger after a cancel and starts it once the cancelled walk has come to a safe stop. Without a navigation service
 * ({@link #navigation}) nobody is walked ({@link #bound}).</p>
 *
 * <p>Server-thread only. Walks are in memory: after a restart the pit's next check asks for a new one.</p>
 */
final class VillagerDirtPitWalks {
    /** A walk still running after this long is cancelled, as a farmer's walk to a far field is. */
    static final long WALK_TIMEOUT_TICKS = 2_400L;
    /**
     * Where the walk may end: a place to stand within three blocks of the rim's cell, up to two above or below it, as a
     * forester's walk to a root that is not loaded ends by its tree. The ground beside a pit is level with it to within
     * a block and may hold a tree, and the pit's own steps are places to stand too; Core's approach to the dig takes
     * the digger the rest of the way.
     */
    static final ArrivalEnvelope AT_THE_RIM = VillagerTreeApproach.NEAR_BASE;

    /** What a walk did on one pass. */
    enum State { WALKING, ARRIVED, FAILED }

    /**
     * One village's walk.
     *
     * @param id Core's request
     * @param digger the resident walking
     * @param name its name, for what the pit says
     * @param pit the pit as it was when the walk began
     * @param cell the pit's next cell, which was not loaded
     * @param deadline the tick from which the walk is overdue
     */
    record Walk(
        NavigationRequestId id, ActorId digger, String name, VillagerDirtPitStore.Pit pit, VillagerDirtPitLayout.Cell cell,
        long deadline
    ) {
    }

    /**
     * A pass's result.
     *
     * @param state what the walk did
     * @param why for {@link State#FAILED}, why the walk did not get its digger there; empty otherwise
     */
    record Result(State state, String why) {
    }

    private static final Result WALKING = new Result(State.WALKING, "");
    private NavigationService navigation;
    /** Each village's walk, by village key. */
    private final Map<String, Walk> walks = new LinkedHashMap<>();

    /** @param navigation Core navigation, for the walks; nobody is walked before it is bound */
    void navigation(final NavigationService navigation) {
        this.navigation = Objects.requireNonNull(navigation, "navigation");
    }

    /** @return whether a digger can be walked at all */
    boolean bound() {
        return this.navigation != null;
    }

    /** @return the villages with a walk this owner still follows */
    Set<String> villages() {
        return Set.copyOf(this.walks.keySet());
    }

    /**
     * @param village village cluster key
     * @return the village's walk, empty when it has none
     */
    Optional<Walk> walk(final String village) {
        return Optional.ofNullable(this.walks.get(village));
    }

    /**
     * @param digger a resident
     * @return the village whose walk carries it, empty when none does
     */
    Optional<String> villageOf(final ActorId digger) {
        return this.walks.entrySet().stream().filter(entry -> entry.getValue().digger().equals(digger)).map(Map.Entry::getKey)
            .findFirst();
    }

    /** @return the diggers a walk still carries */
    Set<ActorId> actors() {
        return this.walks.values().stream().map(Walk::digger).collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Where a walk to a pit goes: the cell beside the middle of the pit's stepped side, feet on the ground at the pit's
     * surface height. A pit's layers leave their first rows of z standing as steps ({@link VillagerDirtPitLayout}), so
     * the side of lowest z is the one its digger walks in and out by.
     *
     * @param world the pit's world
     * @param pit the pit
     * @return the stance's centre
     */
    static WorldPosition rim(final World world, final VillagerDirtPitStore.Pit pit) {
        return VillagerWorldPositions.blockCenter(world, pit.x() + VillagerDirtPitLayout.SIDE / 2, pit.surfaceY() + 1, pit.z() - 1);
    }

    /**
     * Submits a village's walk to its pit. The caller ends the digger's patrol or feature visit first, since Core takes
     * one navigation request an actor.
     *
     * @param village village cluster key, with no walk under way
     * @param digger the chosen digger, in the pit's world
     * @param pit the pit
     * @param cell its next cell, which is not loaded
     * @param tick the current server tick
     * @return Core's answer; the walk is followed when it holds a request
     */
    ApiResult<NavigationRequestId> start(
        final String village, final VillagerResidentView digger, final VillagerDirtPitStore.Pit pit, final VillagerDirtPitLayout.Cell cell,
        final long tick
    ) {
        final ApiResult<NavigationRequestId> submitted = this.navigation.submit(new NavigationRequest(
            VillagerOwnership.PLUGIN_KEY, digger.actorId(), rim(digger.world(), pit), NavigationPriority.ROUTINE, NavigationMode.PHYSICAL,
            VillagerNavigationRequests.DRY_VILLAGE_ROUTE, AT_THE_RIM, GroundGait.WALK));
        submitted.value().ifPresent(id -> this.walks.put(village,
            new Walk(id, digger.actorId(), digger.resident().identityName(), pit, cell, tick + WALK_TIMEOUT_TICKS)));
        return submitted;
    }

    /**
     * Reads a village's walk, and cancels it in Core when it is overdue.
     *
     * @param village a village with a walk
     * @param tick the current server tick
     * @return that it still walks, that it arrived, or why it did not; an ended walk is forgotten
     */
    Result follow(final String village, final long tick) {
        final Walk walk = this.walks.get(village);
        final ApiResult<NavigationStatus> read = this.navigation.status(walk.id());
        final Optional<NavigationStatus> status = read.value();
        final NavigationState state = status.map(NavigationStatus::state).orElse(null);
        if (state == NavigationState.ARRIVED) {
            this.walks.remove(village);
            return new Result(State.ARRIVED, "");
        }
        final boolean ended = state == NavigationState.FAILED || state == NavigationState.CANCELLED
            || status.isEmpty() && read.outcome() == ApiOutcome.NOT_FOUND;
        if (!ended && tick < walk.deadline()) {
            return WALKING;
        }
        if (!ended) {
            // Core keeps walking a request nobody follows, holding the digger's one route: an overdue walk is cancelled.
            this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, walk.digger(), walk.id());
        }
        this.walks.remove(village);
        return new Result(State.FAILED, !ended ? "it ran longer than " + WALK_TIMEOUT_TICKS / 20L + " s"
            : status.flatMap(NavigationStatus::failure).map(reason -> reason.name().toLowerCase(Locale.ROOT))
                .orElse(status.map(NavigationStatus::detailCode).orElse("the walk is no longer known to Core")));
    }

    /**
     * Ends a village's walk for the pit: it is cancelled in Core and forgotten.
     *
     * @param village village cluster key
     * @return whether it had a walk
     */
    boolean release(final String village) {
        final Walk walk = this.walks.remove(village);
        if (walk != null) {
            this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, walk.digger(), walk.id());
        }
        return walk != null;
    }

    /** Ends every walk, cancelling it in Core. */
    void stop() {
        Set.copyOf(this.walks.keySet()).forEach(this::release);
    }
}
