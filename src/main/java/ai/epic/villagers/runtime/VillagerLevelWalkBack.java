package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.navigation.NavigationState;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Logger;
import org.bukkit.Location;

/**
 * Walks an idle resident that stands off its village's level back to it, as the part of the stroll owner
 * ({@link VillagerFeatureRoamCoordinator}) that gets a resident to where a stroll or an outing can start.
 *
 * <p>An idle resident strolls or takes leisure ("Stroll and leisure"), and neither starts from more than
 * {@link VillagerLevelWay#LEVEL_BLOCKS} off the village's height, the bound of a way's first column ({@link #offItsLevel}).
 * Nobody walked such a resident back before dusk (live 2026-11-29 on the test server: after an errand the forester Lila stood
 * sixteen below her village at 644,49,-1158 for four minutes, "driven by no owner"; Anton stood so for five). Here one
 * that has stood there idle for {@link #IDLE_TICKS} gets one Core walk ({@link VillagerNavigationRequests#beside}) to the
 * cell outside its own home door, or to its village's meeting place when it has no home door, when that door lies more
 * than {@link VillagerLevelWay#LEVEL_BLOCKS} from the village's height, or when it stands at that door already (Faye's
 * door lies 6.5 below Stonefield's height, Oren's 4.5 below); with neither to go to it stays, said once.</p>
 *
 * <p>Idle means placed, awake in its active phase, off duty, not taken by the stroll owner's pass ({@link #admit}'s
 * {@code taken}: busy, strolling or lying asleep) and named by no owner ({@link #drivenByOwners}: the owners the off-level
 * watch names, and a miner between two quarry steps). The stroll owner calls {@link #settle} and {@link #admit} each
 * pass, counts {@link #activeActorIds} among its own, and passes on {@link #preempt} and {@link #stop}. A walk ends
 * arrived, cancelled once its resident is no longer awake and off duty, overdue after {@link #TIMEOUT_TICKS} (which do
 * not run while Core has it suspended for a reflex), or failed. None is asked again before the resident has stood idle
 * {@link #IDLE_TICKS} once more, and one that found no way is counted by {@link VillagerCutOff} as a walk for free time,
 * which says the resident is cut off and backs the next one off. State lives in memory; server-thread only.</p>
 */
final class VillagerLevelWalkBack {
    /** How long a resident stands idle off its village's level before it is walked back to it, in ticks (30 seconds). */
    static final long IDLE_TICKS = 600L;
    /** How long a walk back may take before it is cancelled, in ticks (two minutes). */
    static final long TIMEOUT_TICKS = 2_400L;
    /** How near the goal of a walk back a resident stands for the goal to be none: it is there already, in blocks across. */
    static final double AT_GOAL_BLOCKS = 2.0D;

    /** A walk back under way: its request, where its body stood when asked, and its deadline. */
    private record Walk(NavigationRequestId requestId, Location from, long deadlineTick) {
    }

    private final NavigationService navigation;
    private final VillagerNavigationOutcomes outcomes;
    private final VillagerVillageFeatureCatalog catalog;
    private final Map<ActorId, Walk> walks = new HashMap<>();
    /** Since when each resident has stood idle off its village's level. */
    private final Map<ActorId, Long> idleSince = new HashMap<>();
    /** Residents off the level said to have nowhere to walk back to, until they are back on it. */
    private final Set<ActorId> saidNowhere = new HashSet<>();
    /** The cell outside each resident's own home door; none known until the host binds it. */
    private Function<VillagerResidentView, Optional<Location>> homeDoors = view -> Optional.empty();
    /** Residents some owner drives or keeps at its work as of this pass; empty until the host names them. */
    private Set<ActorId> drivenByOwners = Set.of();
    /** Counts walks back that found no way; its own until the host shares the owners' one. */
    private VillagerCutOff cutOff = new VillagerCutOff(Logger.getLogger(VillagerLevelWalkBack.class.getName()));
    private Logger logger = Logger.getLogger(VillagerLevelWalkBack.class.getName());

    /**
     * @param navigation Core navigation, for the walks
     * @param outcomes walk ends learned from Core events
     * @param catalog the villages' features, for a village's meeting place
     */
    VillagerLevelWalkBack(final NavigationService navigation, final VillagerNavigationOutcomes outcomes, final VillagerVillageFeatureCatalog catalog) {
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
    }

    /** @param logger where each walk back, and a resident with nowhere to walk back to, is said */
    void logger(final Logger logger) {
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** @param homeDoors the cell outside each resident's own home door, empty for one with no home door known */
    void homeDoors(final Function<VillagerResidentView, Optional<Location>> homeDoors) {
        this.homeDoors = Objects.requireNonNull(homeDoors, "homeDoors");
    }

    /** @param cutOff the residents cut off from where their walks go, shared with the other owners */
    void cutOff(final VillagerCutOff cutOff) {
        this.cutOff = Objects.requireNonNull(cutOff, "cutOff");
    }

    /**
     * Names, before a pass, every resident an owner drives or keeps where it stands: none of them is idle.
     *
     * @param driven those residents, as of this pass
     */
    void drivenByOwners(final Set<ActorId> driven) {
        this.drivenByOwners = Set.copyOf(driven);
    }

    /**
     * Whether a placed resident stands where no stroll or outing can start: more than {@link VillagerLevelWay#LEVEL_BLOCKS}
     * from its village's height, which the level rule refuses at a way's first column, the walker's own.
     */
    static boolean offItsLevel(final VillagerResidentView view) {
        return Math.abs(view.position().getY() - view.villageCenter().getY()) > VillagerLevelWay.LEVEL_BLOCKS;
    }

    /** @return residents walking back to their village's level */
    Set<ActorId> activeActorIds() {
        return Set.copyOf(this.walks.keySet());
    }

    /** @return whether a resident is walking back to its village's level */
    boolean walking(final ActorId actorId) {
        return this.walks.containsKey(actorId);
    }

    /**
     * Ends the walks back that are over: arrived, cancelled for a resident no longer awake and off duty, overdue, or failed.
     *
     * @param currentTick server tick
     * @param capture latest resident capture
     * @param suspended actors whose request Core has suspended for an open reflex episode
     * @param elapsed ticks since the pass before, by which a suspended walk's deadline moves
     */
    void settle(final long currentTick, final VillagerResidentCapture capture, final Set<ActorId> suspended, final long elapsed) {
        for (Map.Entry<ActorId, Walk> entry : Map.copyOf(this.walks).entrySet()) {
            final ActorId actorId = entry.getKey();
            // The deadline does not run while Core has the walk suspended for a reflex episode.
            final Walk walk = suspended.contains(actorId)
                ? new Walk(entry.getValue().requestId(), entry.getValue().from(), entry.getValue().deadlineTick() + elapsed) : entry.getValue();
            if (walk != entry.getValue()) {
                this.walks.put(actorId, walk);
            }
            final Optional<VillagerNavigationOutcomes.Outcome> outcome = this.outcomes.outcome(walk.requestId());
            final VillagerResidentView view = capture.byActor(actorId).orElse(null);
            final boolean free = view != null && view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty();
            if (outcome.isEmpty() && free && currentTick < walk.deadlineTick()) {
                continue;
            }
            if (outcome.isEmpty()) {
                this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, actorId, walk.requestId());
            } else if (outcome.orElseThrow().arrived()) {
                this.cutOff.clear(actorId, VillagerCutOff.Purpose.FREE_TIME);
            } else if (outcome.orElseThrow().state() == NavigationState.FAILED && view != null) {
                this.navigation.status(walk.requestId()).value().ifPresent(status -> this.cutOff.failed(
                    view.resident().identityName(), actorId, VillagerCutOff.Purpose.FREE_TIME, walk.from(), status, currentTick));
            }
            this.outcomes.forget(walk.requestId());
            this.walks.remove(actorId);
            // Still off the level, it stands idle a while again before another walk back is asked.
            this.idleSince.put(actorId, currentTick);
        }
    }

    /**
     * Notes who stands idle off its village's level, and asks one that has stood so for {@link #IDLE_TICKS} to walk back.
     *
     * @param currentTick server tick
     * @param capture latest resident capture
     * @param taken whether the stroll owner's pass has a resident busy, strolling or lying asleep
     * @param submissionAllowed whether this pass may admit a new request
     * @return whether a walk back was asked this pass
     */
    boolean admit(final long currentTick, final VillagerResidentCapture capture, final Predicate<ActorId> taken, final boolean submissionAllowed) {
        final Set<ActorId> idle = new HashSet<>();
        final Set<ActorId> off = new HashSet<>();
        VillagerResidentView due = null;
        for (VillagerResidentView view : capture.residents()) {
            final ActorId actorId = view.actorId();
            if (view.position() == null || !offItsLevel(view)) {
                continue;
            }
            off.add(actorId);
            if (view.phase() != VillagerDailyPhase.ACTIVE || view.onDuty() || this.drivenByOwners.contains(actorId)
                || this.walks.containsKey(actorId) || taken.test(actorId)) {
                continue;
            }
            idle.add(actorId);
            final long since = this.idleSince.computeIfAbsent(actorId, ignored -> currentTick);
            if (due == null && currentTick - since >= IDLE_TICKS && this.cutOff.mayAsk(actorId, VillagerCutOff.Purpose.FREE_TIME, currentTick)) {
                due = view;
            }
        }
        // A resident driven again, or back on the level, starts its idle while anew; one walking back keeps its own entry.
        this.idleSince.keySet().removeIf(actorId -> !idle.contains(actorId) && !this.walks.containsKey(actorId));
        this.saidNowhere.retainAll(off);
        return due != null && submissionAllowed && this.walkBack(due, currentTick);
    }

    /**
     * Cancels a resident's walk back because another owner now has the actor.
     *
     * @param actorId resident actor
     * @return true when a walk back was cancelled
     */
    boolean preempt(final ActorId actorId) {
        final Walk walk = this.walks.remove(actorId);
        if (walk == null) {
            return false;
        }
        this.end(actorId, walk);
        this.idleSince.remove(actorId);
        return true;
    }

    /** Cancels every walk back and forgets who stood idle. */
    void stop() {
        this.walks.forEach(this::end);
        this.walks.clear();
        this.idleSince.clear();
        this.saidNowhere.clear();
    }

    private void end(final ActorId actorId, final Walk walk) {
        if (!this.outcomes.ended(walk.requestId())) {
            this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, actorId, walk.requestId());
        }
        this.outcomes.forget(walk.requestId());
    }

    /** @return whether Core took the walk to the resident's home door or its village's meeting place */
    private boolean walkBack(final VillagerResidentView view, final long currentTick) {
        final ActorId actorId = view.actorId();
        final String name = view.resident().identityName();
        final Location at = view.position();
        final Optional<Location> door = this.homeDoors.apply(view).filter(goal -> this.goal(view, goal));
        final Optional<Location> goal = door.or(() -> this.catalog.nearest(view.villageKey(), VillagerVillageFeatureKind.MEETING_WELL, at)
            .map(VillagerVillageFeatureCatalog.Feature::target).filter(place -> this.goal(view, place)));
        // Whatever follows, the next look comes after another idle while.
        this.idleSince.put(actorId, currentTick);
        if (goal.isEmpty()) {
            if (this.saidNowhere.add(actorId)) {
                this.logger.info(name + " stands idle off its village's level at " + at.getBlockX() + "," + at.getBlockY() + "," + at.getBlockZ()
                    + " and is not walked back: neither its home door nor a meeting place of its village is known within "
                    + VillagerLevelWay.LEVEL_BLOCKS + " blocks of the village's height (y " + view.villageCenter().getBlockY()
                    + ") and away from where it stands.");
            }
            return false;
        }
        final ApiResult<NavigationRequestId> result = this.navigation.submit(
            VillagerNavigationRequests.beside(actorId, goal.orElseThrow(), NavigationPriority.ROUTINE));
        if (result.outcome() != ApiOutcome.ACCEPTED && !result.succeeded()) {
            return false;
        }
        final NavigationRequestId requestId = result.value().orElseThrow();
        this.outcomes.watch(requestId);
        this.walks.put(actorId, new Walk(requestId, at.clone(), currentTick + TIMEOUT_TICKS));
        this.logger.info(name + " stood idle off its village's level at " + at.getBlockX() + "," + at.getBlockY() + "," + at.getBlockZ()
            + " (village height y " + view.villageCenter().getBlockY() + ") and walks back to " + (door.isPresent() ? "its home door" : "the village's meeting place")
            + " at " + goal.orElseThrow().getBlockX() + "," + goal.orElseThrow().getBlockY() + "," + goal.orElseThrow().getBlockZ()
            + " (request " + requestId + ").");
        return true;
    }

    /**
     * Whether a place is a goal for a resident's walk back: in its world, within {@link VillagerLevelWay#LEVEL_BLOCKS} of its
     * village's height, and more than {@link #AT_GOAL_BLOCKS} across from where it stands, so one whose own home lies off the
     * level, or that arrived beside its goal and is still off it, is not walked to where it already is.
     */
    private boolean goal(final VillagerResidentView view, final Location place) {
        return place.getWorld() != null && place.getWorld().equals(view.world())
            && Math.abs(place.getY() - view.villageCenter().getY()) <= VillagerLevelWay.LEVEL_BLOCKS
            && Math.hypot(place.getX() - view.position().getX(), place.getZ() - view.position().getZ()) > AT_GOAL_BLOCKS;
    }
}
