package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.bukkit.Location;

/**
 * Owns on-duty guard patrol intent while Core owns every route and step.
 *
 * <p>A guard inside its shift window walks one cyclic goal sequence along the village's streets
 * ({@link VillagerPathWaypoints}; patrols stay loosely around the path blocks), or,
 * in a village without streets, through its catalogued features other than homes whose stand points
 * are outdoors ({@link #openSky}: no workstation or chest inside a building), in nearest-neighbour
 * order from where it stands, that lie inside the area it defends
 * ({@link VillagerGuardAreas}, its village's {@link VillagerDefendedArea}), so a patrol never takes it
 * away from the village it guards; it halts {@link #POST_DWELL_TICKS} at each post, refreshed every
 * {@link #PATROL_REFRESH_TICKS} so new features join the round. A patrol's end is learned from
 * {@link VillagerNavigationOutcomes}. Leaving the shift cancels the patrol, as does being missing from
 * the capture for {@link #UNSEEN_TICKS}; a failed patrol waits
 * {@link #RETRY_COOLDOWN_TICKS}. A village with a single post inside the area makes the patrol one
 * walk to it; once that walk ends, arrived or not, the guard waits {@link #SINGLE_POST_HOLD_TICKS}
 * before walking again.
 * At most one new patrol is admitted per pass, and the host may
 * {@link #preempt} one when a conversation hold takes the guard.</p>
 *
 * <p>After a hostile death the latest observed location can replace one available guard's routine
 * patrol with one ordinary physical visit inside its defended area. A post-death roster must
 * confirm the selected guard is bound, in that world and on duty. Nobody is sent to an unloaded
 * site. Reports and accepted visits expire after one minute of server ticks. Walking to the
 * location assigns no attacker or combat intent. The host's combat, shelter and engagement
 * owners retain priority. Rest or shutdown clears this transient report. Server-thread only.</p>
 */
public final class VillagerGuardPatrolCoordinator {
    static final long RETRY_COOLDOWN_TICKS = 100L;
    static final long SINGLE_POST_HOLD_TICKS = 600L;
    static final long PATROL_REFRESH_TICKS = 6_000L;
    static final int MAX_WAYPOINTS = 16;
    static final int POST_DWELL_TICKS = 60;
    /** How long a patrolling guard may be missing from the capture before its patrol is cancelled. */
    static final long UNSEEN_TICKS = 1_200L;

    /**
     * Reports whether a stand point is under open sky, so a guard's patrol keeps outside the houses
     * (guards patrol only outside, not going inside buildings).
     *
     * @param point a stand point in a loaded world
     * @return true when no block other than leaves stands over it; false in an unloaded chunk
     */
    public static boolean openSky(final Location point) {
        final org.bukkit.World world = point.getWorld();
        return world != null && world.isChunkLoaded(point.getBlockX() >> 4, point.getBlockZ() >> 4)
            && world.getHighestBlockYAt(point.getBlockX(), point.getBlockZ(), org.bukkit.HeightMap.MOTION_BLOCKING_NO_LEAVES)
                < point.getBlockY();
    }

    private final NavigationService navigation;
    private final VillagerNavigationOutcomes outcomes;
    private final VillagerVillageFeatureCatalog catalog;
    private final Map<ActorId, ActivePatrol> activePatrols = new HashMap<>();
    private final Map<ActorId, Long> nextEligibleTick = new HashMap<>();
    private final Map<ActorId, Long> seenTick = new HashMap<>();
    private final java.util.function.Predicate<Location> outdoors;
    private final VillagerPathWaypoints streets;
    private final Map<ActorId, DeathReport> deaths = new java.util.LinkedHashMap<>();
    private final java.util.function.Consumer<String> activity;

    /**
     * Creates the coordinator.
     *
     * @param navigation Core navigation service
     * @param outcomes request ends learned from Core events
     * @param catalog shared village feature catalog
     */
    public VillagerGuardPatrolCoordinator(
        final NavigationService navigation,
        final VillagerNavigationOutcomes outcomes,
        final VillagerVillageFeatureCatalog catalog
    ) {
        this(navigation, outcomes, catalog, point -> true, null, ignored -> { });
    }

    /**
     * Creates the coordinator with the test for a post open to the sky.
     *
     * @param navigation Core navigation service
     * @param outcomes request ends learned from Core events
     * @param catalog shared village feature catalog
     * @param outdoors whether a stand point is outdoors, under open sky ({@link #openSky})
     * @param streets the village's patrol points along its streets, or null to patrol its features only
     * @param activity records the start and outcome of a guard's visit to a reported death
     */
    public VillagerGuardPatrolCoordinator(
        final NavigationService navigation,
        final VillagerNavigationOutcomes outcomes,
        final VillagerVillageFeatureCatalog catalog,
        final java.util.function.Predicate<Location> outdoors,
        final VillagerPathWaypoints streets,
        final java.util.function.Consumer<String> activity
    ) {
        this.activity = java.util.Objects.requireNonNull(activity, "activity");
        this.outdoors = java.util.Objects.requireNonNull(outdoors, "outdoors");
        this.streets = streets;
        this.navigation = java.util.Objects.requireNonNull(navigation, "navigation");
        this.outcomes = java.util.Objects.requireNonNull(outcomes, "outcomes");
        this.catalog = java.util.Objects.requireNonNull(catalog, "catalog");
    }

    /**
     * Runs one pass.
     *
     * @param currentTick server tick
     * @param capture latest resident capture
     * @param busy actors another coordinator currently drives
     * @param submissionAllowed whether this pass may admit a new patrol
     * @return the pass summary
     */
    public PatrolSummary tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<ActorId> busy,
        final boolean submissionAllowed
    ) {
        if (!capture.complete()) {
            return new PatrolSummary(0, this.activePatrols.size(), 0, 0, 0, true);
        }
        int completed = 0;
        int cancelled = 0;
        int submitted = 0;
        final List<VillagerResidentView> guards = capture.residents().stream()
            .filter(VillagerResidentView::onDuty)
            .sorted(Comparator.comparing(view -> view.actorId().toString()))
            .toList();
        final Set<ActorId> onDuty = new HashSet<>();
        guards.forEach(view -> onDuty.add(view.actorId()));
        final Map<String, VillagerResidentCapture.Village> villages = capture.villages();

        for (Map.Entry<ActorId, ActivePatrol> entry : Map.copyOf(this.activePatrols).entrySet()) {
            final ActorId actorId = entry.getKey();
            final ActivePatrol active = entry.getValue();
            final boolean terminal = this.outcomes.ended(active.requestId());
            final boolean seen = capture.byActor(actorId).isPresent();
            if (seen || !this.seenTick.containsKey(actorId)) {
                this.seenTick.put(actorId, currentTick);
            }
            // A guard briefly missing from the capture (its body rebinding as a chunk reloads) keeps its patrol
            // (live 2026-10-27: such passes cancelled a night guard's patrol three times at a door).
            final boolean gone = !seen && currentTick >= this.seenTick.getOrDefault(actorId, currentTick) + UNSEEN_TICKS;
            final boolean visitOver = active.deathVillage() != null && (busy.contains(actorId)
                || currentTick - active.startedTick() >= UNSEEN_TICKS
                || capture.byActor(actorId).filter(guard -> !active.deathVillage().equals(guard.villageKey())).isPresent());
            if (seen && !onDuty.contains(actorId) || gone || visitOver) {
                if (!terminal && this.cancel(actorId, active)) {
                    cancelled++;
                }
                this.forget(actorId);
                this.nextEligibleTick.put(actorId, currentTick + RETRY_COOLDOWN_TICKS);
            } else if (terminal) {
                if (active.deathVillage() != null) {
                    this.outcomes.outcome(active.requestId()).ifPresent(outcome -> this.activity.accept(
                        "Guard visit to a reported death in " + active.deathVillage() + " ended: " + outcome.code()
                            + " (guard " + actorId + ", request " + active.requestId().value() + ")."));
                }
                completed++;
                this.forget(actorId);
                this.nextEligibleTick.put(
                    actorId, currentTick + (active.singlePost() ? SINGLE_POST_HOLD_TICKS : RETRY_COOLDOWN_TICKS)
                );
            } else if (currentTick - active.startedTick() >= PATROL_REFRESH_TICKS) {
                if (this.cancel(actorId, active)) {
                    cancelled++;
                    this.forget(actorId);
                }
            }
        }

        this.deaths.values().removeIf(report -> currentTick - report.tick() >= UNSEEN_TICKS);
        if (submissionAllowed && !this.deaths.isEmpty()) {
            for (var entry : List.copyOf(this.deaths.entrySet())) {
                final DeathReport report = entry.getValue();
                final String key = report.village();
                final var village = villages.get(key);
                if (currentTick < report.notBeforeTick() || capture.capturedTick() <= report.tick()
                    || village == null || !village.defendedArea().contains(report.at())
                    || !village.world().isChunkLoaded(report.at().getBlockX() >> 4, report.at().getBlockZ() >> 4)
                    || this.activePatrols.values().stream().anyMatch(patrol -> key.equals(patrol.deathVillage()))) {
                    continue;
                }
                final var responder = guards.stream().filter(guard -> key.equals(guard.villageKey()) && guard.position() != null
                    && ai.epic.villagers.behavior.VillagerRolePolicyCatalog.isGuardRole(guard.professionId())
                    && guard.snapshot().bindingAvailable() && !guard.actorId().equals(entry.getKey()) && !busy.contains(guard.actorId())
                    && village.world().equals(guard.position().getWorld())
                    && guard.position().distanceSquared(report.at()) <= VillagerGuardResponseCoordinator.RESPONSE_RADIUS_BLOCKS
                        * VillagerGuardResponseCoordinator.RESPONSE_RADIUS_BLOCKS)
                    .min(Comparator.comparingDouble(guard -> guard.position().distanceSquared(report.at())));
                if (responder.isEmpty()) {
                    continue;
                }
                final var guard = responder.orElseThrow();
                final var actor = guard.actorId();
                final ActivePatrol old = this.activePatrols.get(actor);
                if (old != null) {
                    if (!this.cancel(actor, old)) {
                        continue;
                    }
                    this.forget(actor);
                    cancelled++;
                }
                this.deaths.remove(entry.getKey());
                final var result = this.navigation.submit(VillagerNavigationRequests.visit(actor, report.at(), NavigationPriority.ROUTINE));
                if (result.outcome() == ApiOutcome.ACCEPTED || result.succeeded()) {
                    final var request = result.value().orElseThrow();
                    this.outcomes.watch(request);
                    this.activePatrols.put(actor, new ActivePatrol(request, currentTick, false, key));
                    this.nextEligibleTick.remove(actor);
                    submitted++;
                    this.activity.accept("Guard " + guard.resident().identityName() + " goes to the last observed location of a resident killed in "
                        + key + " at " + report.at().getBlockX() + "," + report.at().getBlockY() + "," + report.at().getBlockZ()
                        + " (request " + request.value() + ").");
                } else {
                    this.nextEligibleTick.put(actor, currentTick + RETRY_COOLDOWN_TICKS);
                    if (VillagerMutations.paused(result.code())) {
                        this.deaths.put(entry.getKey(), new DeathReport(key, report.at(), report.tick(), currentTick + RETRY_COOLDOWN_TICKS));
                    }
                }
                return new PatrolSummary(guards.size(), this.activePatrols.size(), submitted, completed, cancelled, false);
            }
        }

        for (VillagerResidentView guard : guards) {
            final ActorId actorId = guard.actorId();
            if (this.activePatrols.containsKey(actorId) || busy.contains(actorId)
                || currentTick < this.nextEligibleTick.getOrDefault(actorId, 0L)) {
                continue;
            }
            if (!submissionAllowed) {
                break;
            }
            final Location start = guard.position() == null
                ? guard.villageCenter()
                : guard.position();
            final VillagerResidentCapture.Village village = villages.get(guard.villageKey());
            final VillagerDefendedArea area = village == null
                ? VillagerDefendedArea.around(guard.villageCenter(), List.of())
                : village.defendedArea();
            final List<Location> street = this.streets == null || village == null ? List.of()
                : this.streets.points(guard.villageKey(), village.world(), village.center(), currentTick).stream()
                    .filter(area::contains).toList();
            final List<Location> waypoints = !street.isEmpty() ? tour(street, start, MAX_WAYPOINTS)
                : this.catalog.patrolWaypoints(guard.villageKey(), start, MAX_WAYPOINTS,
                    point -> area.contains(point) && this.outdoors.test(point));
            if (waypoints.isEmpty()) {
                this.nextEligibleTick.put(actorId, currentTick + RETRY_COOLDOWN_TICKS);
                continue;
            }
            final NavigationRequest request = waypoints.size() >= 2
                ? VillagerNavigationRequests.patrol(
                    actorId, waypoints, POST_DWELL_TICKS, NavigationPriority.ROUTINE
                )
                : VillagerNavigationRequests.visit(
                    actorId, waypoints.getFirst(), NavigationPriority.ROUTINE
                );
            final ApiResult<NavigationRequestId> result = this.navigation.submit(request);
            if (result.outcome() == ApiOutcome.ACCEPTED || result.succeeded()) {
                final NavigationRequestId requestId = result.value().orElseThrow();
                this.outcomes.watch(requestId);
                this.activePatrols.put(actorId, new ActivePatrol(requestId, currentTick, waypoints.size() < 2, null));
                this.nextEligibleTick.remove(actorId);
                submitted++;
            } else {
                this.nextEligibleTick.put(actorId, currentTick + RETRY_COOLDOWN_TICKS);
            }
            break;
        }
        return new PatrolSummary(
            guards.size(), this.activePatrols.size(), submitted, completed, cancelled, false
        );
    }

    /**
     * Lists the points a village's patrols are drawn from now, without starting or keeping anything:
     * its street points inside the defended area, or, when it has none, its outdoor features inside
     * the area, the same choice {@link #tick} makes for a guard.
     *
     * @param village the village
     * @return each candidate stand point with its kind, {@code patrol street point} or
     *     {@code patrol feature}
     */
    public List<Map.Entry<String, Location>> goals(final VillagerResidentCapture.Village village) {
        final VillagerDefendedArea area = village.defendedArea();
        final List<Location> street = this.streets == null ? List.of()
            : this.streets.peek(village.key(), village.world(), village.center()).stream().filter(area::contains).toList();
        final List<Location> features = !street.isEmpty() ? List.of()
            : this.catalog.patrolWaypoints(village.key(), village.center(), Integer.MAX_VALUE,
                point -> area.contains(point) && this.outdoors.test(point));
        return candidates(street, features);
    }

    /**
     * The patrol's rule for where its points come from: the streets when the village has any inside
     * its area, otherwise its features.
     *
     * @param street street points inside the defended area
     * @param features outdoor feature stand points inside the area
     * @return the points patrols are drawn from, each with its kind
     */
    static List<Map.Entry<String, Location>> candidates(final List<Location> street, final List<Location> features) {
        final String kind = street.isEmpty() ? "patrol feature" : "patrol street point";
        return (street.isEmpty() ? features : street).stream().map(point -> Map.entry(kind, point)).toList();
    }

    /** Records the last observed location of a resident whose hostile death the host just received. */
    void reportDeath(final VillagerResidentView victim, final long currentTick) {
        final Location at = victim.position();
        if (at != null && victim.snapshot().bindingAvailable() && victim.world().equals(at.getWorld())) {
            this.deaths.put(victim.actorId(), new DeathReport(victim.villageKey(), at.clone(), currentTick, currentTick));
        }
    }

    /** Last known position of one victim, held only for the brief visit window. */
    private record DeathReport(String village, Location at, long tick, long notBeforeTick) { }


    /** Cancels every active patrol. */
    public void stop() {
        for (Map.Entry<ActorId, ActivePatrol> entry : this.activePatrols.entrySet()) {
            if (!this.outcomes.ended(entry.getValue().requestId())) {
                this.cancel(entry.getKey(), entry.getValue());
            }
            this.outcomes.forget(entry.getValue().requestId());
        }
        this.activePatrols.clear();
        this.deaths.clear();
        this.seenTick.clear();
        this.nextEligibleTick.clear();
    }

    /** @return actors with an active patrol */
    public Set<ActorId> activeActorIds() {
        return Set.copyOf(this.activePatrols.keySet());
    }

    /**
     * Cancels a guard's active patrol because another owner, such as a conversation hold, now
     * has the actor; the guard resumes after the retry cooldown once it is free again.
     *
     * @param actorId guard actor
     * @param currentTick server tick
     * @return true when an active patrol was cancelled
     */
    public boolean preempt(final ActorId actorId, final long currentTick) {
        final ActivePatrol active = this.activePatrols.get(actorId);
        if (active == null) {
            return false;
        }
        if (!this.outcomes.ended(active.requestId())) {
            this.cancel(actorId, active);
        }
        this.forget(actorId);
        this.nextEligibleTick.put(actorId, currentTick + RETRY_COOLDOWN_TICKS);
        return true;
    }

    /** Orders points as a nearest-neighbour tour from a start, at most a limit of them. */
    static List<Location> tour(final List<Location> points, final Location from, final int limit) {
        final List<Location> remaining = new java.util.ArrayList<>(points);
        final List<Location> tour = new java.util.ArrayList<>();
        Location cursor = from;
        while (!remaining.isEmpty() && tour.size() < limit) {
            final Location here = cursor;
            final Location next = here == null ? remaining.getFirst() : remaining.stream()
                .min(Comparator.comparingDouble(point -> Math.pow(point.getX() - here.getX(), 2) + Math.pow(point.getZ() - here.getZ(), 2)))
                .orElseThrow();
            remaining.remove(next);
            tour.add(next);
            cursor = next;
        }
        return List.copyOf(tour);
    }

    private void forget(final ActorId actorId) {
        this.seenTick.remove(actorId);
        final ActivePatrol removed = this.activePatrols.remove(actorId);
        if (removed != null) {
            this.outcomes.forget(removed.requestId());
        }
    }

    private boolean cancel(final ActorId actorId, final ActivePatrol active) {
        return this.navigation.cancel(
            VillagerOwnership.PLUGIN_KEY, actorId, active.requestId()
        ).succeeded();
    }

    /** The one Core walk owned for a guard. A death visit records its village until Core ends that walk. */
    private record ActivePatrol(NavigationRequestId requestId, long startedTick, boolean singlePost, String deathVillage) {
    }

    /**
     * One pass's outcome.
     *
     * @param guards guards on duty this pass
     * @param activePatrols patrols in progress after the pass
     * @param submitted new patrols accepted
     * @param completed patrols that ended on their own
     * @param cancelled patrols cancelled
     * @param skipped whether the pass skipped because the capture was incomplete
     */
    public record PatrolSummary(
        int guards,
        int activePatrols,
        int submitted,
        int completed,
        int cancelled,
        boolean skipped
    ) {
        /** @return whether anything changed this pass */
        public boolean changed() {
            return this.submitted > 0 || this.completed > 0 || this.cancelled > 0;
        }
    }
}
