package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.navigation.RoutingHealthSnapshot;
import ai.epic.core.api.navigation.NavigationStatus;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.bukkit.Location;

/**
 * Walks idle residents through itineraries of distinct shared village features.
 *
 * <p>An active resident that is neither on guard duty nor busy with another Villagers request
 * receives one Core request through up to {@link #ITINERARY_STOPS} role-ordered, unreserved,
 * recently-unvisited features: a finite goal sequence that pauses {@link #FEATURE_DWELL_TICKS}
 * at each stop (a single goal when only one feature is free). Each synchronous selection uses one
 * current catalog snapshot while keeping its sequence, exclusions and level checks per stop. Core ends the request at the
 * last stop without a pause, so the coordinator holds the resident there for the same dwell
 * after the {@code navigation_arrived} event and then lets it choose again. Every stop stays
 * reserved until the itinerary ends. An itinerary that has not arrived by its deadline
 * ({@link #ROAM_TIMEOUT_TICKS} per stop plus the intermediate pauses), or that fails, is
 * cancelled; the stops before the one Core was walking to count as visited and that stop
 * enters the resident's failure cooldown. The deadline does not run while Core has the
 * request suspended for a reflex episode. At most one new request is admitted per pass, and none while Core's planner
 * has requests waiting for a worker ({@link #plannerFree}),
 * rotating fairly across residents, and the host may {@link #preempt} an itinerary when a
 * conversation hold takes the resident. Request ends come from
 * {@link VillagerNavigationOutcomes}; Core is asked for a request's status only to learn
 * which stop it was walking to.</p>
 *
 * <p>A stroll keeps to its village's level ({@link VillagerLevelWay}; Minds, as director, 2026-11-15: a stroll took the
 * Stonewatch guard Georgia thirteen blocks below her mountain village into its lake, and she drowned). A stop is taken
 * only inside the village's defended radius, and only when it and the straight way to it from the stop before, or from
 * the resident, keep within {@link VillagerLevelWay#LEVEL_BLOCKS} of the village's height and wade no water deeper than
 * a body stands in; no stroll starts for a body already {@link VillagerLevelWay#OFF_LEVEL_BLOCKS} off that height, and one
 * under way is cancelled the moment its body is, said once. A stop so refused is said once a reason for each resident, and
 * so is a resident left with no stroll at all. A stop the resident already stands on is no stop: a walk to it goes
 * nowhere (live 2026-11-29 on the test server: with every other stop refused, the baker Gillian was sent to the stop she stood on
 * 72 times, six seconds apart; 197 of that window's 389 strolls were such repeats).</p>
 *
 * <p>An idle resident strolls or takes leisure ("Stroll and leisure"), and neither starts from more
 * than {@link VillagerLevelWay#LEVEL_BLOCKS} off the village's height, the bound of a way's first column. So one that
 * stands there idle, driven by no owner, is first walked back to its home door or its village's meeting place
 * ({@link VillagerLevelWalkBack}, which this owner runs before its strolls each pass: {@link #homeDoors},
 * {@link #cutOff} and {@link #drivenByOwners} bind what it reads). That walk is this owner's: it takes the pass's one
 * new request, counts among {@link #activeActorIds}, and ends with {@link #preempt} and {@link #stop}. Server-thread
 * only.</p>
 */
public final class VillagerFeatureRoamCoordinator {
    static final long RETRY_COOLDOWN_TICKS = 100L;
    static final long SUCCESSOR_RETRY_COOLDOWN_TICKS = 10L;
    static final int FEATURE_DWELL_TICKS = 80;
    static final long ROAM_TIMEOUT_TICKS = 1_200L;
    static final int ITINERARY_STOPS = 3;

    private final NavigationService navigation;
    private boolean plannerWasFree = true;
    /** Optional live pose read before admission, bound by the runtime and native fixtures. */
    private ai.epic.core.api.state.StateService physicalState;
    private final VillagerNavigationOutcomes outcomes;
    private final VillagerVillageFeatureCatalog catalog;
    private final VillagerFeatureVisitHistory visitHistory = new VillagerFeatureVisitHistory();
    private final Map<ActorId, VillagerFeatureRoamState> activeRoams = new HashMap<>();
    private final Map<ActorId, Long> nextEligibleTick = new HashMap<>();
    /** Walks an idle resident off its village's level back to it, before any stroll. */
    private final VillagerLevelWalkBack walksBack;
    /** The reason last said for each stop a resident's stroll passed over, by resident and stop key. */
    private final Map<ActorId, Map<String, String>> saidPassedOver = new HashMap<>();
    /** Why each resident was last said to take no stroll; forgotten when one starts. */
    private final Map<ActorId, String> saidNoStroll = new HashMap<>();
    private java.util.function.ToDoubleFunction<java.util.UUID> diligence=identity->ai.epic.villagers.api.VillagerDisposition.NEUTRAL;
    private java.util.function.DoubleSupplier random=()->java.util.concurrent.ThreadLocalRandom.current().nextDouble();
    private ActorId lastAdmissionCandidate;
    private long lastPassTick = Long.MIN_VALUE;
    private long sequence = System.currentTimeMillis();

    /**
     * Creates the coordinator.
     *
     * @param navigation Core navigation service
     * @param outcomes request ends learned from Core events
     * @param catalog shared village feature catalog
     */
    /** Whether a stop and the way to it keep to the village's level; none set, every stop is taken (tests only). */
    private VillagerLevelWay levelWay;

    /** Where a stroll's start is told (activity lines) and its end off the level (always); the class's own logger until set. */
    private java.util.logging.Logger logger = java.util.logging.Logger.getLogger(VillagerFeatureRoamCoordinator.class.getName());

    /** Binds the server-thread Core pose read used before a visit is admitted. */
    void physicalState(final ai.epic.core.api.state.StateService state) {
        this.physicalState = java.util.Objects.requireNonNull(state, "state");
    }

    /** @param logger the plugin's activity logger, through which a stroll's and a walk back's lines reach the plugin's log */
    public void logger(final java.util.logging.Logger logger) {
        this.logger = java.util.Objects.requireNonNull(logger, "logger");
        this.walksBack.logger(logger);
    }

    /** @param levelWay whether a stop and the way to it keep to the village's level */
    public void levelWay(final VillagerLevelWay levelWay) {
        this.levelWay = java.util.Objects.requireNonNull(levelWay, "levelWay");
    }

    /** @param homeDoors the cell outside each resident's own home door, to which one off the level walks back; empty for none known */
    void homeDoors(final java.util.function.Function<VillagerResidentView, Optional<Location>> homeDoors) {
        this.walksBack.homeDoors(homeDoors);
    }

    /** @param cutOff the residents cut off from where their walks go, shared with the other owners; it counts failed walks back */
    void cutOff(final VillagerCutOff cutOff) {
        this.walksBack.cutOff(cutOff);
    }

    /**
     * Names, before a pass, every resident an owner drives or keeps where it stands (the owners the off-level watch names,
     * and a miner between two quarry steps): a resident off the level is walked back only when it is none of them, nor
     * busy by the pass's own set.
     *
     * @param driven those residents, as of this pass
     */
    void drivenByOwners(final Set<ActorId> driven) {
        this.walksBack.drivenByOwners(driven);
    }

    public VillagerFeatureRoamCoordinator(
        final NavigationService navigation,
        final VillagerNavigationOutcomes outcomes,
        final VillagerVillageFeatureCatalog catalog
    ) {
        this.navigation = java.util.Objects.requireNonNull(navigation, "navigation");
        this.outcomes = java.util.Objects.requireNonNull(outcomes, "outcomes");
        this.catalog = java.util.Objects.requireNonNull(catalog, "catalog");
        this.walksBack = new VillagerLevelWalkBack(navigation, outcomes, catalog);
    }

    void diligence(final java.util.function.ToDoubleFunction<java.util.UUID> reader,final java.util.function.DoubleSupplier draws) {
        this.diligence=java.util.Objects.requireNonNull(reader,"reader");this.random=java.util.Objects.requireNonNull(draws,"draws");
    }

    /**
     * Runs one pass.
     *
     * @param currentTick server tick
     * @param capture latest resident capture
     * @param busy actors another coordinator currently drives
     * @param suspended actors whose request Core has suspended for an open reflex episode
     * @param submissionAllowed whether this pass may admit a new request
     * @return the pass summary
     */
    public RoamSummary tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<ActorId> busy,
        final Set<ActorId> suspended,
        final boolean submissionAllowed
    ) {
        return tick(currentTick, capture, busy, suspended, submissionAllowed, true);
    }

    /** A runtime pass can use the retained count for an unreported summary. Every selected stop
     * still resolves its current loaded-world standpoint in the ordinary admission path. */
    RoamSummary tick(
        final long currentTick, final VillagerResidentCapture capture, final Set<ActorId> busy,
        final Set<ActorId> suspended, final boolean submissionAllowed, final boolean reportFeatureCount
    ) {
        final long elapsed = this.lastPassTick == Long.MIN_VALUE
            ? 0L : Math.max(0L, currentTick - this.lastPassTick);
        this.lastPassTick = currentTick;
        if (!capture.complete()) {
            return RoamSummary.skipped(this.activeRoams.size(), this.catalog.featureCount());
        }
        int completed = 0;
        int arrived = 0;
        int cancelled = 0;
        int submitted = 0;
        int rejected = 0;
        String rejectionCode = "";
        String rejectionMessage = "";

        for (Map.Entry<ActorId, VillagerFeatureRoamState> entry :
            Map.copyOf(this.activeRoams).entrySet()) {
            final ActorId actorId = entry.getKey();
            VillagerFeatureRoamState active = entry.getValue();
            if (suspended.contains(actorId)) {
                active = active.postponedBy(elapsed);
                this.activeRoams.put(actorId, active);
            }
            final Optional<VillagerNavigationOutcomes.Outcome> outcome =
                this.outcomes.outcome(active.requestId());
            final VillagerResidentView view = capture.byActor(actorId).orElse(null);
            if (view == null || view.phase() != VillagerDailyPhase.ACTIVE || view.onDuty()
                || this.levelWay != null && VillagerLevelWay.offLevel(view)) {
                if (view != null && view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty()) {
                    VillagerActivityLogger.plain(this.logger).info(view.resident().identityName()
                        + "'s stroll ends: it stands more than " + VillagerLevelWay.OFF_LEVEL_BLOCKS + " blocks from its village's height at y "
                        + view.villageCenter().getBlockY() + "; its stops were " + worded(active.stops()) + ".");
                }
                if (outcome.isEmpty() && this.cancel(actorId, active)) {
                    cancelled++;
                }
                this.finish(actorId);
            } else if (outcome.isEmpty() && active.timedOut(currentTick)) {
                final int stop = this.currentStop(active);
                if (this.cancel(actorId, active)) {
                    this.rememberPartial(actorId, active, stop, currentTick);
                    this.finish(actorId);
                    this.nextEligibleTick.put(actorId, currentTick + SUCCESSOR_RETRY_COOLDOWN_TICKS);
                    cancelled++;
                } else {
                    rejected++;
                    rejectionCode = "feature_roam_timeout_cancel_failed";
                    rejectionMessage = "Core retained a timed-out feature itinerary.";
                }
            } else if (outcome.isPresent()) {
                if (outcome.orElseThrow().arrived()) {
                    if (!active.arrived()) {
                        this.activeRoams.put(actorId, active.withArrival(currentTick));
                        arrived++;
                    } else if (currentTick - active.arrivedTick() >= FEATURE_DWELL_TICKS) {
                        active.stops().forEach(stop -> this.visitHistory.remember(actorId, stop));
                        this.finish(actorId);
                        this.nextEligibleTick.put(
                            actorId, currentTick + SUCCESSOR_RETRY_COOLDOWN_TICKS
                        );
                        completed++;
                    }
                } else {
                    this.rememberPartial(actorId, active, this.currentStop(active), currentTick);
                    this.finish(actorId);
                    this.nextEligibleTick.put(actorId, currentTick + RETRY_COOLDOWN_TICKS);
                }
            }
        }

        this.walksBack.settle(currentTick, capture, suspended, elapsed);
        // One new request a pass: a walk back to the level comes before a stroll. No level rule set, none is asked (tests only).
        final boolean walkedBack = this.levelWay != null && this.walksBack.admit(currentTick, capture,
            actorId -> busy.contains(actorId) || this.activeRoams.containsKey(actorId) || this.asleep(actorId), submissionAllowed);
        final List<VillagerResidentView> candidates = this.admissionOrder(capture, busy);
        if (submissionAllowed && !walkedBack && this.plannerFree()) {
            for (VillagerResidentView candidate : candidates) {
                final ActorId actorId = candidate.actorId();
                if (this.activeRoams.containsKey(actorId)
                    || currentTick < this.nextEligibleTick.getOrDefault(actorId, 0L)
                    || this.physicalState != null && this.physicalState.physical(actorId).value()
                        .filter(body -> body.pose() != ai.epic.core.api.state.ActorPose.SLEEPING).isEmpty()) {
                    continue;
                }
                if (this.walksBack.walking(actorId) || this.levelWay != null && VillagerLevelWalkBack.offItsLevel(candidate)) {
                    // On its walk back, or where no way starts: every stop would be refused at its first column, and its
                    // walk back comes first.
                    continue;
                }
                this.lastAdmissionCandidate = actorId;
                final double chance=ai.epic.villagers.role.VillagerDispositionEffects.leisureChance(1.0D,
                    this.diligence.applyAsDouble(candidate.resident().identityId()));
                if(chance<1.0D && this.random.getAsDouble()>=chance) {
                    this.nextEligibleTick.put(actorId,currentTick+RETRY_COOLDOWN_TICKS);continue;
                }
                final List<VillagerVillageFeatureCatalog.Feature> stops =
                    this.selectItinerary(candidate, capture, currentTick);
                if (stops.isEmpty()) {
                    this.nextEligibleTick.put(actorId, currentTick + RETRY_COOLDOWN_TICKS);
                    continue;
                }
                final ApiResult<NavigationRequestId> result = this.navigation.submit(
                    request(actorId, stops)
                );
                if (result.outcome() == ApiOutcome.ACCEPTED || result.succeeded()) {
                    final NavigationRequestId requestId = result.value().orElseThrow();
                    this.outcomes.watch(requestId);
                    this.activeRoams.put(actorId, new VillagerFeatureRoamState(
                        requestId, stops, currentTick, currentTick + deadline(stops.size()), -1L
                    ));
                    this.visitHistory.reserve(actorId, stops);
                    this.nextEligibleTick.remove(actorId);
                    this.saidNoStroll.remove(actorId);
                    // Recorded so that a stroll that goes wrong can be traced to its goal (Georgia's, 2026-11-15, was not).
                    this.logger.info(candidate.resident().identityName()
                        + " strolls by " + worded(stops) + " (request " + requestId + ").");
                    submitted++;
                } else {
                    rejected++;
                    rejectionCode = result.code();
                    rejectionMessage = result.message();
                    this.nextEligibleTick.put(actorId, currentTick + RETRY_COOLDOWN_TICKS);
                }
                break;
            }
        }
        return new RoamSummary(
            candidates.size(),
            this.activeRoams.size(),
            reportFeatureCount ? this.catalog.featureCount() : this.catalog.retainedCount(),
            submitted,
            completed,
            arrived,
            cancelled,
            rejected,
            rejectionCode,
            rejectionMessage,
            false
        );
    }

    /** Cancels every active itinerary and forgets history. */
    public void stop() {
        for (Map.Entry<ActorId, VillagerFeatureRoamState> entry : this.activeRoams.entrySet()) {
            if (!this.outcomes.ended(entry.getValue().requestId())) {
                this.cancel(entry.getKey(), entry.getValue());
            }
            this.outcomes.forget(entry.getValue().requestId());
        }
        this.activeRoams.clear();
        this.walksBack.stop();
        this.saidPassedOver.clear();
        this.saidNoStroll.clear();
        this.nextEligibleTick.clear();
        this.visitHistory.clear();
        this.lastAdmissionCandidate = null;
        this.lastPassTick = Long.MIN_VALUE;
    }

    /** @return actors with an active itinerary, and those walking back to their village's level */
    public Set<ActorId> activeActorIds() {
        final Set<ActorId> active = new HashSet<>(this.activeRoams.keySet());
        active.addAll(this.walksBack.activeActorIds());
        return Set.copyOf(active);
    }

    /**
     * Reports the feature kind a resident is walking to or pausing at.
     *
     * <p>Reads the request's current goal from Core once per call, so it is meant for
     * on-demand activity reads rather than every pass.</p>
     *
     * @param actorId resident actor
     * @return the kind or empty when no itinerary is active
     */
    public Optional<VillagerVillageFeatureKind> activeVisitKind(final ActorId actorId) {
        final VillagerFeatureRoamState active = this.activeRoams.get(actorId);
        if (active == null) {
            return Optional.empty();
        }
        return Optional.of(active.stops().get(this.currentStop(active)).kind());
    }

    /**
     * Cancels a resident's active itinerary because another owner, such as a conversation
     * hold, now has the actor; the stops are released and the resident becomes eligible again
     * after the successor cooldown. Its walk back to the village's level is cancelled the same way.
     *
     * @param actorId resident actor
     * @param currentTick server tick
     * @return true when an active itinerary or walk back was cancelled
     */
    public boolean preempt(final ActorId actorId, final long currentTick) {
        if (this.walksBack.preempt(actorId)) {
            return true;
        }
        final VillagerFeatureRoamState active = this.activeRoams.get(actorId);
        if (active == null) {
            return false;
        }
        if (!this.outcomes.ended(active.requestId())) {
            this.cancel(actorId, active);
        }
        this.finish(actorId);
        this.nextEligibleTick.put(actorId, currentTick + SUCCESSOR_RETRY_COOLDOWN_TICKS);
        return true;
    }

    private static List<String> worded(final List<VillagerVillageFeatureCatalog.Feature> stops) {
        return stops.stream().map(stop -> stop.kind() + " " + stop.target().getBlockX() + "," + stop.target().getBlockY() + ","
            + stop.target().getBlockZ()).toList();
    }

    private List<VillagerVillageFeatureCatalog.Feature> selectItinerary(
        final VillagerResidentView candidate,
        final VillagerResidentCapture capture,
        final long currentTick
    ) {
        final ActorId actorId = candidate.actorId();
        final Set<String> unavailable = new HashSet<>(
            this.visitHistory.unavailableKeys(actorId, currentTick)
        );
        final Set<String> recent = new HashSet<>(this.visitHistory.recentKeys(actorId));
        VillagerVillageFeatureKind previousKind = this.visitHistory.previousKind(actorId);
        final List<VillagerVillageFeatureCatalog.Feature> stops = new ArrayList<>();
        Location from = candidate.position();
        final var valid = this.catalog.resolvedForSelection(candidate.villageKey());
        // The stop it stands on is no walk: left out, so a stroll never goes nowhere, alone or as its first stop.
        int stoodOn = 0;
        for (VillagerVillageFeatureCatalog.Feature feature : valid) {
            if (standsAt(candidate.position(), feature.target()) && unavailable.add(feature.key())) {
                stoodOn++;
            }
        }
        int passedOver = 0;
        for (int tried = 0; stops.size() < ITINERARY_STOPS && tried < ITINERARY_STOPS * 8; tried++) {
            final VillagerVillageFeatureCatalog.Feature feature = VillagerVillageFeatureCatalog.select(
                valid, actorId, candidate.professionId(), unavailable, recent,
                previousKind, ++this.sequence
            );
            if (feature == null) {
                break;
            }
            final Optional<Refusal> refusal = this.refusal(candidate, capture, from, feature.target());
            if (refusal.isPresent()) {
                // Off the village's level, beyond its defended area or across deep water: never a stop.
                unavailable.add(feature.key());
                passedOver++;
                this.sayPassedOver(candidate, feature, refusal.orElseThrow());
                continue;
            }
            from = feature.target();
            stops.add(feature);
            unavailable.add(feature.key());
            recent.add(feature.key());
            previousKind = feature.kind();
        }
        if (stops.isEmpty()) {
            final String why = valid.isEmpty() ? "its village has no stop to walk to yet"
                : passedOver > 0 ? "every stop free for it was passed over, as said of each"
                : stoodOn > 0 ? "the only stop free for it is the one it stands on"
                : "every stop is taken by another resident or was just not reached";
            if (!why.equals(this.saidNoStroll.put(actorId, why))) {
                this.logger.info(candidate.resident().identityName() + " takes no stroll: " + why + ".");
            }
        }
        return List.copyOf(stops);
    }

    /** Whether a resident already stands where a walk to a stop would arrive ({@link VillagerNavigationRequests#VILLAGE_ARRIVAL}). */
    private static boolean standsAt(final Location at, final Location stop) {
        return at != null && stop != null && java.util.Objects.equals(at.getWorld(), stop.getWorld())
            && Math.hypot(at.getX() - stop.getX(), at.getZ() - stop.getZ()) <= VillagerNavigationRequests.VILLAGE_ARRIVAL.horizontalRadius()
            && Math.abs(at.getY() - stop.getY()) <= VillagerNavigationRequests.VILLAGE_ARRIVAL.verticalRadius();
    }

    /** Why a stop is none for a resident, and where on the way that was read ({@code x,z}), empty when it has no place. */
    private record Refusal(String reason, String where) {
    }

    /**
     * Says once a reason, for each resident and stop, why its stroll passes the stop over. The place is no part of the
     * reason, so a way refused at another column as the resident moves is not said again.
     */
    private void sayPassedOver(final VillagerResidentView candidate, final VillagerVillageFeatureCatalog.Feature stop, final Refusal refusal) {
        final Map<String, String> said = this.saidPassedOver.computeIfAbsent(candidate.actorId(), ignored -> new HashMap<>());
        if (!refusal.reason().equals(said.put(stop.key(), refusal.reason()))) {
            this.logger.info(candidate.resident().identityName() + "'s stroll passes over " + worded(List.of(stop)).getFirst() + ": "
                + refusal.reason() + (refusal.where().isEmpty() ? "" : " (at " + refusal.where() + ")") + ".");
        }
    }

    /**
     * Why a stop is none for a resident: outside the village's defended radius, or it or the way to it off the village's
     * level ({@link VillagerLevelWay#refused}); empty for a stop it may walk to.
     */
    private Optional<Refusal> refusal(final VillagerResidentView candidate, final VillagerResidentCapture capture, final Location from,
        final Location target) {
        if (this.levelWay == null) {
            return Optional.empty();
        }
        if (from == null || target == null || target.getWorld() == null || !target.getWorld().equals(candidate.world())) {
            return Optional.of(new Refusal("it or the resident is in no world they share", ""));
        }
        final double radius = java.util.Optional.ofNullable(capture.villages().get(candidate.villageKey()))
            .map(village -> village.defendedArea().radiusBlocks()).orElse(0.0D);
        if (Math.hypot(target.getX() - candidate.villageCenter().getX(), target.getZ() - candidate.villageCenter().getZ()) > radius) {
            return Optional.of(new Refusal("it lies outside the village's defended area", ""));
        }
        return this.levelWay.refused(candidate.world(), candidate.villageCenter().getY(), from, target)
            .map(refused -> new Refusal(refused.why().words(), refused.x() + "," + refused.z()));
    }

    /** Whether Core reads a resident's body as lying asleep, or not at all; with no pose read bound, none is. */
    private boolean asleep(final ActorId actorId) {
        return this.physicalState != null && this.physicalState.physical(actorId).value()
            .filter(body -> body.pose() != ai.epic.core.api.state.ActorPose.SLEEPING).isEmpty();
    }

    private static NavigationRequest request(
        final ActorId actorId,
        final List<VillagerVillageFeatureCatalog.Feature> stops
    ) {
        if (stops.size() == 1) {
            return VillagerNavigationRequests.visit(
                actorId, stops.getFirst().target(), NavigationPriority.ROUTINE
            );
        }
        final List<Location> targets = stops.stream()
            .map(VillagerVillageFeatureCatalog.Feature::target)
            .toList();
        return VillagerNavigationRequests.itinerary(
            actorId, targets, FEATURE_DWELL_TICKS, NavigationPriority.ROUTINE
        );
    }

    private static long deadline(final int stops) {
        return stops * ROAM_TIMEOUT_TICKS + (stops - 1L) * FEATURE_DWELL_TICKS;
    }

    /**
     * Finds the stop Core is walking to from the request's current goal, falling back to the
     * first stop when Core no longer reports the request or the goal matches no stop.
     */
    private int currentStop(final VillagerFeatureRoamState active) {
        if (active.stops().size() == 1) {
            return 0;
        }
        final WorldPosition goal = this.navigation.status(active.requestId()).value()
            .map(NavigationStatus::target)
            .orElse(null);
        if (goal == null) {
            return 0;
        }
        for (int index = 0; index < active.stops().size(); index++) {
            final Location stop = active.stops().get(index).target();
            if (stop.getBlockX() == (int) Math.floor(goal.x())
                && stop.getBlockY() == (int) Math.floor(goal.y())
                && stop.getBlockZ() == (int) Math.floor(goal.z())) {
                return index;
            }
        }
        return 0;
    }

    private void rememberPartial(
        final ActorId actorId,
        final VillagerFeatureRoamState active,
        final int failedStop,
        final long currentTick
    ) {
        for (int index = 0; index < failedStop; index++) {
            this.visitHistory.remember(actorId, active.stops().get(index));
        }
        this.visitHistory.rememberFailure(actorId, active.stops().get(failedStop), currentTick);
    }

    private boolean cancel(final ActorId actorId, final VillagerFeatureRoamState active) {
        return this.navigation.cancel(
            VillagerOwnership.PLUGIN_KEY, actorId, active.requestId()
        ).succeeded();
    }

    private void finish(final ActorId actorId) {
        final VillagerFeatureRoamState removed = this.activeRoams.remove(actorId);
        if (removed != null) {
            this.outcomes.forget(removed.requestId());
        }
        this.visitHistory.release(actorId);
        this.nextEligibleTick.remove(actorId);
    }

    private List<VillagerResidentView> admissionOrder(
        final VillagerResidentCapture capture,
        final Set<ActorId> busy
    ) {
        final List<VillagerResidentView> ordered = capture.residents().stream()
            .filter(view -> view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty())
            .filter(view -> !busy.contains(view.actorId()))
            // No stroll starts for a body already off its village's level (Minds, as director, 2026-11-15).
            .filter(view -> this.levelWay == null || !VillagerLevelWay.offLevel(view))
            .sorted(Comparator.comparing(view -> view.actorId().toString()))
            .toList();
        if (this.lastAdmissionCandidate == null || ordered.size() < 2) {
            return ordered;
        }
        int previous = -1;
        for (int index = 0; index < ordered.size(); index++) {
            if (ordered.get(index).actorId().equals(this.lastAdmissionCandidate)) {
                previous = index;
                break;
            }
        }
        if (previous < 0) {
            return ordered;
        }
        final ArrayList<VillagerResidentView> rotated = new ArrayList<>(ordered.size());
        for (int offset = 1; offset <= ordered.size(); offset++) {
            rotated.add(ordered.get((previous + offset) % ordered.size()));
        }
        return List.copyOf(rotated);
    }

    /**
     * One pass's outcome.
     *
     * @param roamers residents eligible for an itinerary this pass
     * @param activeVisits itineraries in progress after the pass
     * @param knownFeatures features catalogued across every village
     * @param submitted new itineraries accepted
     * @param completed itineraries whose final pause ended
     * @param arrived arrivals at a last stop observed
     * @param cancelled itineraries cancelled
     * @param rejected submissions or cancellations Core rejected
     * @param rejectionCode last rejection code
     * @param rejectionMessage last rejection message
     * @param skipped whether the pass skipped because the capture was incomplete
     */
    public record RoamSummary(
        int roamers,
        int activeVisits,
        int knownFeatures,
        int submitted,
        int completed,
        int arrived,
        int cancelled,
        int rejected,
        String rejectionCode,
        String rejectionMessage,
        boolean skipped
    ) {
        static RoamSummary skipped(final int active, final int features) {
            return new RoamSummary(0, active, features, 0, 0, 0, 0, 0, "", "", true);
        }

        /** @return whether anything changed this pass */
        public boolean changed() {
            return this.submitted > 0 || this.completed > 0 || this.arrived > 0
                || this.cancelled > 0 || this.rejected > 0;
        }
    }

    /**
     * Whether Core's planner has room for a stroll: no request waiting in its queue ({@link NavigationService#routingHealth}).
     * A stroll is leisure, so none is asked while work waits for a planner worker (live 2026-12-03 on the test server: about a thousand
     * strolls in two hours shared Core's four saturated workers with repairs and quarry walks, and requests timed out still
     * queued). An unreadable health is read as room, as before this check. Said once each time strolls stop or start again.
     */
    private boolean plannerFree() {
        final int queued = this.navigation.routingHealth().value().map(RoutingHealthSnapshot::queuedRequests).orElse(0);
        final boolean free = queued == 0;
        if (free != this.plannerWasFree) {
            this.plannerWasFree = free;
            this.logger.info(free ? "Strolls start again: Core's planner has no request waiting."
                : "Strolls wait: Core's planner has " + queued + " requests waiting for a worker.");
        }
        return free;
    }
}
