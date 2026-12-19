package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.ArrivalEnvelope;
import ai.epic.core.api.navigation.GroundGait;
import ai.epic.core.api.navigation.NavigationFailureReason;
import ai.epic.core.api.navigation.NavigationMode;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.navigation.NavigationStatus;
import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Walks a forester toward a chosen tree whose ground is not all loaded (the base's chunk, or one within
 * {@link VillagerForestWorkCoordinator#STAND_MARGIN} blocks of it), with one durable Core navigation goal, so
 * that the felling can be asked once the forester stands by it.
 *
 * <p>Core's tree service refuses a felling whose base chunk is not loaded
 * ({@code target_not_loaded}) and walks nobody there. Live 2026-11-29 on the test server: 43 such refusals
 * in two hours, 37 of them for one forester standing at its bed; one of those bases, 871,68,617,
 * was refused five times and felled later, once the forester happened to stand near. With the base's
 * chunk loaded and a neighbour not, Core's felling finds no stand point beside the trunk and fails at
 * once ({@code no_interaction_standpoint}; live 2026-11-30, 30 of 39 fellings).</p>
 *
 * <p>{@link VillagerForestWorkCoordinator} owns the choice of tree, what a walk's end means and
 * the report of the walking forester as driven by forest work; this owner holds the one request
 * for each forester. {@link #start} submits a routine dry village walk whose goal is the base
 * cell, which is a log and no place to stand, with {@link #NEAR_BASE} as its arrival. {@link #poll}
 * reads Core's status and never moves the body itself: it cancels the request when the forester
 * is not free for forest work or the walk is overdue, and reports a walk Core has not yet
 * confirmed ended as still {@link State#WALKING}. A walk Core failed, or one cancelled as overdue
 * after {@link #WALK_TIMEOUT_TICKS}, is {@link State#FAILED}; one cancelled for another owner, or
 * that Core no longer knows, is {@link State#ENDED} and says nothing about the tree.</p>
 *
 * <p>Server thread only. Walks are in memory; the coordinator cancels each one when
 * its forester is preempted and all of them when it stops.</p>
 */
final class VillagerTreeApproach {
    /** A walk still running after this long is cancelled, as a farmer's walk to a far plot is. */
    static final long WALK_TIMEOUT_TICKS = 2_400L;
    /**
     * Where the walk may end: a place to stand within three blocks of the base, up to two above or
     * below it, as a farmer's walk to water it cannot stand in. Core's own felling approach takes
     * the forester the rest of the way.
     */
    static final ArrivalEnvelope NEAR_BASE = new ArrivalEnvelope(3.0D, 2.0D, true);

    /** What a walk did on one pass. */
    enum State { NONE, WALKING, ARRIVED, FAILED, ENDED }

    /** One forester's walk and the tree it was chosen for. */
    record Walk(NavigationRequestId id, UUID identity, UUID world, BlockCoordinate base, Set<BlockCoordinate> logs, long deadline) {
        Walk {
            logs = Set.copyOf(logs);
        }
    }

    /** A pass's result: the walk it concerns, absent for {@link State#NONE}, and Core's code for a failure. */
    record Result(State state, Walk walk, String code) {}

    private static final Result NONE = new Result(State.NONE, null, "");
    private final NavigationService navigation;
    private final Map<ActorId, Walk> walks = new HashMap<>();

    VillagerTreeApproach(final NavigationService navigation) {
        this.navigation = navigation;
    }

    /** @return whether the forester has a walk this owner still follows */
    boolean walking(final ActorId actor) {
        return this.walks.containsKey(actor);
    }

    /** @return the foresters with a walk this owner still follows */
    Set<ActorId> actors() {
        return Set.copyOf(this.walks.keySet());
    }

    /**
     * Submits the walk toward the intent's base. The intent is only the plan of the tree: it is
     * not saved, and the felling is planned again once the forester stands there.
     *
     * @param view the forester, free for forest work
     * @param intent the chosen tree
     * @param tick the current server tick
     * @return Core's answer; the walk is followed when it holds a request
     */
    ApiResult<NavigationRequestId> start(final VillagerResidentView view, final VillagerTreeFellingIntent intent, final long tick) {
        final BlockCoordinate base = intent.base();
        final ApiResult<NavigationRequestId> submitted = this.navigation.submit(new NavigationRequest(
            VillagerOwnership.PLUGIN_KEY, view.actorId(),
            new WorldPosition(intent.topology().world(), intent.topology().worldKey(), base.x() + 0.5D, base.y(), base.z() + 0.5D, 0.0F, 0.0F),
            NavigationPriority.ROUTINE, NavigationMode.PHYSICAL, VillagerNavigationRequests.DRY_VILLAGE_ROUTE, NEAR_BASE, GroundGait.WALK));
        submitted.value().ifPresent(id -> this.walks.put(view.actorId(), new Walk(id, view.resident().identityId(),
            intent.topology().world(), base, intent.topology().logs(), tick + WALK_TIMEOUT_TICKS)));
        return submitted;
    }

    /**
     * Reads the forester's walk, or cancels it when the forester may not go on or the walk is overdue.
     *
     * @param actor the forester
     * @param view its current view, or null when it is absent
     * @param free whether it is free for forest work on this pass
     * @param tick the current server tick
     * @return what the walk did
     */
    Result poll(final ActorId actor, final VillagerResidentView view, final boolean free, final long tick) {
        final Walk walk = this.walks.get(actor);
        if (walk == null) {
            return NONE;
        }
        final boolean mayWalk = free && view != null && view.resident().identityId().equals(walk.identity())
            && view.world().getUID().equals(walk.world());
        final boolean overdue = tick >= walk.deadline();
        final ApiResult<NavigationStatus> read = mayWalk && !overdue ? this.navigation.status(walk.id())
            : this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, actor, walk.id());
        if (read.value().isEmpty()) {
            if (read.outcome() != ApiOutcome.NOT_FOUND) {
                return new Result(State.WALKING, walk, read.code());
            }
            this.walks.remove(actor);
            return new Result(State.ENDED, walk, read.code());
        }
        final NavigationStatus status = read.value().orElseThrow();
        switch (status.state()) {
            case ARRIVED -> {
                this.walks.remove(actor);
                return new Result(State.ARRIVED, walk, status.detailCode());
            }
            case FAILED -> {
                this.walks.remove(actor);
                return new Result(State.FAILED, walk, status.failure().map(NavigationFailureReason::name)
                    .map(name -> name.toLowerCase(Locale.ROOT)).orElse(status.detailCode()));
            }
            case CANCELLED -> {
                this.walks.remove(actor);
                return mayWalk && overdue ? new Result(State.FAILED, walk, "timed_out") : new Result(State.ENDED, walk, status.detailCode());
            }
            default -> {
                return new Result(State.WALKING, walk, status.detailCode());
            }
        }
    }
}
