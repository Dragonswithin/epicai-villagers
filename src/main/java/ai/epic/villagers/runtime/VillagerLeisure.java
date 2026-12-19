package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.ArrivalEnvelope;
import ai.epic.core.api.navigation.GroundGait;
import ai.epic.core.api.navigation.NavigationMode;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.perception.PerceptionService;
import ai.epic.core.api.perception.VisibleEntityFact;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerPastime;
import ai.epic.villagers.api.VillagerRelations;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.farm.VillagerFarmSites;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.DoubleSupplier;
import java.util.function.Function;
import java.util.logging.Logger;
import org.bukkit.Location;

/**
 * Gives a resident's free time to its friends and pastimes, as a consumer named them (Villagers API 3.3,
 * {@code VillagerRelationsService}; Minds, as director, 2026-11-14: residents that really live and interact). Villagers
 * alone decides when and whether; nothing waits on the consumer, and with nothing set a resident behaves as before.
 *
 * <p>Every {@link #CHECK_PERIOD_TICKS}, a resident is free for an outing when it is awake in its active phase, off duty,
 * within {@link VillagerLevelWay#OFF_LEVEL_BLOCKS} of its village's height ({@link VillagerLevelWay#offLevel}), in a village whose alarm is down, driven by
 * no other owner (the host passes hunger, duty, holds and every work as {@code busy}, so one that starves or is at the edge
 * of starving gets none) and past {@link #REST_TICKS} since its last outing. With a chance of {@link #CHANCE}, and one new
 * outing a village a check, it goes on one of those its relations allow, chosen at random: to a friend of its own village,
 * or a neighbour for {@link VillagerPastime#VISITING_NEIGHBOURS}, walked to where that one stands, and once arrived the two
 * stop as an ordinary encounter ({@code VillagerResidentEncounters#visited}); out across the village to the feature
 * farthest from it for {@link VillagerPastime#WALKING_OUT}; or to the bank of the village's known fishing water for
 * {@link VillagerPastime#SITTING_BY_WATER}. A walk-out or a sit stands {@link #DWELL_TICKS} once arrived. Every goal lies
 * inside the village's defended area, no margin beyond it, and at the village's level ({@link VillagerLevelWay}): the goal and the
 * ground of every column on the straight line from the resident to it, read in loaded chunks, within
 * {@link VillagerLevelWay#LEVEL_BLOCKS} of the village centre's height, and a column not read refuses the goal (Minds, as director,
 * 2026-11-15: a walk-out to a goal sixty-eight blocks from his bed and twelve below the village took the miner Quentin
 * off his mountain village, and he died of a fall; the sixteen-block margin beyond the wall went with it). Every walk is
 * dry. A free resident seeing someone it dislikes within ordinary meeting distance first tries a
 * short walk away inside that same area. Only actual sight and recorded standing justify this choice.
 * A running outing checks again at the ordinary encounter cadence and before visiting a partner.
 * Nobody visits a resident it dislikes or that dislikes it (API 3.8). {@link VillagerPastime#FISHING} and
 * {@link VillagerPastime#GARDENING} are not walked here: the fishing owner reads the first, and the second sends nobody
 * anywhere since the stand by the growing field was removed ("Stroll and leisure").</p>
 *
 * <p>An outing ends when Core ends its walk unarrived, after {@link #WALK_TIMEOUT_TICKS}, when its resident leaves its
 * active phase, goes on duty, is gone or its village is alarmed, the moment it stands more than {@link VillagerLevelWay#OFF_LEVEL_BLOCKS}
 * from its village centre's height, walking or standing (villagers-review on 1bbff95: by twelve, the height band's hard
 * line, a body is already where Quentin's walk went wrong), or when
 * another owner takes it ({@link #preempt}, which the host calls wherever it ends a stroll). Each start, and each outing
 * ended for height, is a plain line. Leisure is off unless {@code leisure.enabled} is set. Memory only.
 * Server-thread only.</p>
 */
final class VillagerLeisure {
    static final long CHECK_PERIOD_TICKS = 200L;
    /** The chance, a check, that a free resident with relations goes on an outing. */
    static final double CHANCE = 0.25D;
    /** How long after an outing a resident goes on no other, in ticks (five minutes). */
    static final long REST_TICKS = 6_000L;
    /** How long a walk-out or a sit by the water stands once arrived, in ticks. */
    static final long DWELL_TICKS = 600L;
    static final long WALK_TIMEOUT_TICKS = 1_200L;
    static final ArrivalEnvelope BESIDE = new ArrivalEnvelope(3.0D, 2.0D, true);

    /** What an outing is. */
    enum Outing { FRIEND, NEIGHBOUR, WALKING_OUT, BY_WATER, KEEP_AWAY }

    private record Running(Outing outing, NavigationRequestId walk, long startedTick, long dwellUntil, ActorId partner, Location goal) {
    }

    private record Choice(Outing outing, Location goal, ActorId partner, String about) {
    }

    private final NavigationService navigation;
    private final PerceptionService perception;
    private final VillagerQuarrySites.Ground ground;
    private final VillagerNavigationOutcomes outcomes;
    private final VillagerVillageFeatureCatalog catalog;
    private final Function<String, Optional<Location>> waterBank;
    /** Whether a goal and the way to it keep to the village's level ({@link VillagerLevelWay}). */
    private final VillagerLevelWay levelWay;
    private final DoubleSupplier random;
    private final Logger logger;
    private Function<UUID, VillagerRelations> relations = identity -> VillagerRelations.NONE;
    private java.util.function.ToDoubleFunction<UUID> diligence=identity->ai.epic.villagers.api.VillagerDisposition.NEUTRAL;
    private VisitSink visits = (visitor, visited) -> { };
    private final Map<ActorId, Running> running = new HashMap<>();
    private final Map<ActorId, Long> restUntil = new HashMap<>();
    private long nextCheckTick = Long.MIN_VALUE;
    private long nextSocialCheck = Long.MIN_VALUE;

    /** Hears that a resident has arrived beside the friend or neighbour it walked to see. */
    @FunctionalInterface
    interface VisitSink {
        /**
         * @param visitor the resident that came
         * @param visited the resident it came to see
         */
        void arrived(ActorId visitor, ActorId visited);
    }

    /**
     * @param navigation Core navigation, for the walks
     * @param perception Core sight of this same resident, for recorded dislikes
     * @param outcomes walk ends from Core events
     * @param catalog the villages' features, for a walk out
     * @param waterBank where a village's known fishing water is, by village key, empty when none is known
     * @param ground the ground's top, read in loaded chunks only
     * @param random uniform values in [0, 1)
     * @param logger where each outing's start is said
     */
    VillagerLeisure(
        final NavigationService navigation, final PerceptionService perception, final VillagerNavigationOutcomes outcomes, final VillagerVillageFeatureCatalog catalog,
        final Function<String, Optional<Location>> waterBank, final VillagerQuarrySites.Ground ground, final DoubleSupplier random,
        final Logger logger
    ) {
        this.ground = Objects.requireNonNull(ground, "ground");
        this.levelWay = new VillagerLevelWay(this.ground);
        this.perception = Objects.requireNonNull(perception, "perception");
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.waterBank = Objects.requireNonNull(waterBank, "waterBank");
        this.random = Objects.requireNonNull(random, "random");
        this.logger = VillagerActivityLogger.plain(Objects.requireNonNull(logger, "logger"));
    }

    /** @param relations each character's friends and pastimes, {@link VillagerRelations#NONE} when none are set */
    void relations(final Function<UUID, VillagerRelations> relations) {
        this.relations = Objects.requireNonNull(relations, "relations");
    }

    void diligence(final java.util.function.ToDoubleFunction<UUID> reader) { this.diligence=Objects.requireNonNull(reader,"reader"); }

    /** @param sink hears a visitor arrived beside the one it came to see */
    void onVisit(final VisitSink sink) {
        this.visits = Objects.requireNonNull(sink, "sink");
    }

    /**
     * Ends outings that are over and, once a check is due, starts new ones.
     *
     * @param currentTick server tick
     * @param capture the resident capture
     * @param alarmed villages whose alarm is up
     * @param busy residents another owner drives
     */
    void tick(final long currentTick, final VillagerResidentCapture capture, final Set<String> alarmed, final Set<ActorId> busy) {
        if (!capture.complete()) {
            return;
        }
        this.restUntil.values().removeIf(until -> until <= currentTick);
        final Set<String> startedIn = new HashSet<>();
        final boolean socialCheck = currentTick >= this.nextSocialCheck;
        if (socialCheck) {
            this.nextSocialCheck = currentTick + VillagerResidentEncounters.CHECK_PERIOD_TICKS;
        }
        for (Map.Entry<ActorId, Running> entry : Map.copyOf(this.running).entrySet()) {
            if (busy.contains(entry.getKey())) {
                this.end(entry.getKey(), entry.getValue(), currentTick);
            } else {
                this.settle(entry.getKey(), entry.getValue(), capture, alarmed, currentTick, socialCheck, startedIn);
            }
        }
        if (currentTick < this.nextCheckTick) {
            return;
        }
        this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        for (VillagerResidentView view : capture.residents()) {
            if (startedIn.contains(view.villageKey()) || !this.free(view, alarmed, busy)) {
                continue;
            }
            final VillagerRelations wanted = this.relations.apply(view.resident().identityId());
            if (wanted.empty()) {
                continue;
            }
            final var seen = VillagerSocialSpace.seen(view, wanted.standing(), capture, this.perception, currentTick);
            final double radius = capture.villages().get(view.villageKey()).defendedArea().radiusBlocks();
            if (VillagerSocialSpace.nearest(view.position(), seen) <= VillagerResidentEncounters.MEET_BLOCKS) {
                if (this.keepAway(view, seen, radius, currentTick)) {
                    startedIn.add(view.villageKey());
                }
                continue;
            }
            if (this.random.getAsDouble() >= ai.epic.villagers.role.VillagerDispositionEffects.leisureChance(
                CHANCE, this.diligence.applyAsDouble(view.resident().identityId()))) {
                continue;
            }
            final List<Choice> choices = this.choices(view, wanted, capture).stream()
                .filter(choice -> VillagerSocialSpace.clears(view.position(), choice.goal(), seen)).toList();
            if (choices.isEmpty()) {
                continue;
            }
            final Choice choice = choices.get((int) Math.min(choices.size() - 1, Math.floor(this.random.getAsDouble() * choices.size())));
            if (this.start(view, choice, currentTick)) {
                startedIn.add(view.villageKey());
            }
        }
    }

    /** @return residents on an outing, walking or standing */
    Set<ActorId> activeActorIds() {
        return Set.copyOf(this.running.keySet());
    }

    /**
     * Ends a resident's outing because another owner takes it.
     *
     * @param actorId the resident
     * @param currentTick server tick
     * @return whether it was on one
     */
    boolean preempt(final ActorId actorId, final long currentTick) {
        final Running current = this.running.remove(actorId);
        if (current == null) {
            return false;
        }
        this.cancel(actorId, current);
        this.restUntil.put(actorId, currentTick + REST_TICKS);
        return true;
    }

    /** Forgets every outing; a walk already submitted is cancelled in Core. */
    void stop() {
        this.running.forEach(this::cancel);
        this.running.clear();
        this.restUntil.clear();
        this.nextCheckTick = Long.MIN_VALUE;
        this.nextSocialCheck = Long.MIN_VALUE;
    }

    /** @return whether a resident with this pastime may take it up now, by the relations a consumer set */
    boolean likes(final VillagerResidentView view, final VillagerPastime pastime) {
        return this.relations.apply(view.resident().identityId()).pastimes().contains(pastime);
    }

    private boolean free(final VillagerResidentView view, final Set<String> alarmed, final Set<ActorId> busy) {
        return view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty() && view.position() != null && view.world() != null
            && !VillagerLevelWay.offLevel(view) && !alarmed.contains(view.villageKey()) && !busy.contains(view.actorId())
            && !this.running.containsKey(view.actorId()) && !this.restUntil.containsKey(view.actorId());
    }

    private List<Choice> choices(final VillagerResidentView view, final VillagerRelations wanted, final VillagerResidentCapture capture) {
        final List<Choice> choices = new ArrayList<>();
        final double radius = Optional.ofNullable(capture.villages().get(view.villageKey()))
            .map(village -> village.defendedArea().radiusBlocks()).orElse(0.0D);
        // Nobody it dislikes is visited, nor anybody who dislikes it (API 3.8; villagers-review, 2026-11-15).
        final List<VillagerResidentView> neighbours = capture.residents().stream()
            .filter(other -> other.villageKey().equals(view.villageKey()) && !other.actorId().equals(view.actorId())
                && other.position() != null && other.phase() == VillagerDailyPhase.ACTIVE && !other.onDuty()
                && this.within(view, other.position(), radius)
                && !wanted.standing().dislikedResidents().contains(other.resident().identityId())
                && !this.relations.apply(other.resident().identityId()).standing().dislikedResidents().contains(view.resident().identityId()))
            .toList();
        for (VillagerResidentView friend : neighbours) {
            // A resident it likes is called on as a friend is.
            if (wanted.friends().contains(friend.resident().identityId()) || wanted.standing().likedResidents().contains(friend.resident().identityId())) {
                // To its friend's grounded stance, never its live point (Minds, as director, 2026-11-15).
                VillagerBodyStance.of(friend.position()).ifPresent(stance ->
                    choices.add(new Choice(Outing.FRIEND, stance, friend.actorId(), "its friend " + friend.resident().identityName())));
            }
        }
        if (wanted.pastimes().contains(VillagerPastime.VISITING_NEIGHBOURS) && !neighbours.isEmpty()) {
            final VillagerResidentView neighbour = neighbours.get((int) Math.min(neighbours.size() - 1,
                Math.floor(this.random.getAsDouble() * neighbours.size())));
            choices.add(new Choice(Outing.NEIGHBOUR, neighbour.position(), neighbour.actorId(),
                "its neighbour " + neighbour.resident().identityName()));
        }
        if (wanted.pastimes().contains(VillagerPastime.WALKING_OUT)) {
            this.farthestFeature(view, radius).ifPresent(place -> choices.add(new Choice(Outing.WALKING_OUT, place, null, "a walk out across the village")));
        }
        if (wanted.pastimes().contains(VillagerPastime.SITTING_BY_WATER)) {
            this.waterBank.apply(view.villageKey()).filter(bank -> this.within(view, bank, radius))
                .ifPresent(bank -> choices.add(new Choice(Outing.BY_WATER, bank, null, "a sit by the water")));
        }
        return choices;
    }

    /** Eight possible short walks, two meeting radii away. Check the most distant safe stance first. */
    private boolean keepAway(final VillagerResidentView view, final List<VisibleEntityFact> seen, final double radius,
                             final long currentTick) {
        final var goals = new ArrayList<Location>(8);
        final double distance = 2 * VillagerResidentEncounters.MEET_BLOCKS;
        for (int direction = 0; direction < 8; direction++) {
            final double angle = direction * Math.PI / 4;
            final int x = (int) Math.floor(view.position().getX() + distance * Math.cos(angle));
            final int z = (int) Math.floor(view.position().getZ() + distance * Math.sin(angle));
            final var surface = this.ground.surface(view.world(), x, z);
            if (surface.isPresent()) {
                goals.add(new Location(view.world(), x + 0.5D, surface.orElseThrow() + 1, z + 0.5D));
            }
        }
        return goals.stream().sorted(Comparator.comparingDouble((Location goal) -> VillagerSocialSpace.nearest(goal, seen)).reversed())
            .filter(goal -> VillagerSocialSpace.clears(view.position(), goal, seen))
            .map(VillagerBodyStance::of).flatMap(Optional::stream)
            .filter(stance -> VillagerSocialSpace.clears(view.position(), stance, seen) && this.within(view, stance, radius))
            .findFirst().map(stance -> this.start(view, new Choice(Outing.KEEP_AWAY, stance, null,
                "some space away from someone it dislikes"), currentTick)).orElse(false);
    }

    /** The village feature farthest from the resident inside the bounds, for a walk out. */
    private Optional<Location> farthestFeature(final VillagerResidentView view, final double radius) {
        Location best = null;
        double bestDistance = -1.0D;
        for (VillagerVillageFeatureKind kind : VillagerVillageFeatureKind.values()) {
            for (VillagerVillageFeatureCatalog.Feature feature : this.catalog.features(view.villageKey(), kind)) {
                final Location target = feature.target();
                if (target == null || !this.within(view, target, radius)) {
                    continue;
                }
                final double distance = target.distanceSquared(view.position());
                if (distance > bestDistance) {
                    best = target;
                    bestDistance = distance;
                }
            }
        }
        return Optional.ofNullable(best);
    }

    /** Whether a goal lies in the resident's world, inside its village's defended radius and at its level all the way. */
    private boolean within(final VillagerResidentView view, final Location goal, final double radius) {
        return goal.getWorld() != null && goal.getWorld().equals(view.world())
            && Math.hypot(goal.getX() - view.villageCenter().getX(), goal.getZ() - view.villageCenter().getZ()) <= radius
            && this.level(view, goal);
    }

    /** Whether a goal and the straight way to it from the resident keep to its village's level ({@link VillagerLevelWay#level}). */
    boolean level(final VillagerResidentView view, final Location goal) {
        return this.levelWay.level(view.world(), view.villageCenter().getY(), view.position(), goal);
    }

    private boolean start(final VillagerResidentView view, final Choice choice, final long currentTick) {
        final NavigationRequest walk = new NavigationRequest(
            VillagerOwnership.PLUGIN_KEY, view.actorId(), VillagerWorldPositions.of(choice.goal()), NavigationPriority.ROUTINE,
            NavigationMode.PHYSICAL, VillagerNavigationRequests.DRY_VILLAGE_ROUTE, BESIDE, GroundGait.WALK);
        final Optional<NavigationRequestId> submitted = this.navigation.submit(walk).value();
        if (submitted.isEmpty()) {
            this.restUntil.put(view.actorId(), currentTick + REST_TICKS);
            return false;
        }
        this.outcomes.watch(submitted.orElseThrow());
        this.running.put(view.actorId(), new Running(choice.outing(), submitted.orElseThrow(), currentTick, -1L, choice.partner(), choice.goal()));
        this.logger.info(view.resident().identityName() + " has free time and goes for " + choice.about() + " at "
            + choice.goal().getBlockX() + "," + choice.goal().getBlockY() + "," + choice.goal().getBlockZ()
            + (choice.outing() == Outing.KEEP_AWAY ? " (social keep-away, actor=" + view.actorId()
                + " navigation=" + submitted.orElseThrow().value() + ")." : "."));
        return true;
    }

    private void settle(
        final ActorId actorId, final Running current, final VillagerResidentCapture capture, final Set<String> alarmed, final long currentTick,
        final boolean socialCheck, final Set<String> startedIn
    ) {
        final VillagerResidentView view = capture.byActor(actorId).orElse(null);
        if (view == null || view.phase() != VillagerDailyPhase.ACTIVE || view.onDuty() || alarmed.contains(view.villageKey())) {
            this.end(actorId, current, currentTick);
            return;
        }
        if (VillagerLevelWay.offLevel(view)) {
            // Off the village's level, walking or standing: the outing ends at once (Minds, as director, 2026-11-15), well
            // inside the twelve-block band's hard line.
            this.end(actorId, current, currentTick);
            this.logger.info(view.resident().identityName() + "'s outing ends: it stands more than " + VillagerLevelWay.OFF_LEVEL_BLOCKS
                + " blocks from its village's height.");
            return;
        }
        final var ended = this.outcomes.outcome(current.walk());
        if (socialCheck || (current.partner() != null && ended.isPresent())) {
            final var standing = this.relations.apply(view.resident().identityId()).standing();
            final var seen = VillagerSocialSpace.seen(view, standing, capture, this.perception, currentTick);
            final Location goal = current.dwellUntil() >= 0 || ended.isPresent() ? view.position() : current.goal();
            if (!VillagerSocialSpace.clears(view.position(), goal, seen)) {
                this.end(actorId, current, currentTick);
                this.logger.info(view.resident().identityName() + "'s voluntary outing ends for social distance (actor="
                    + actorId + " navigation=" + current.walk().value() + ").");
                if (!startedIn.contains(view.villageKey())
                    && VillagerSocialSpace.nearest(view.position(), seen) <= VillagerResidentEncounters.MEET_BLOCKS) {
                    final double radius = capture.villages().get(view.villageKey()).defendedArea().radiusBlocks();
                    if (this.keepAway(view, seen, radius, currentTick)) {
                        startedIn.add(view.villageKey());
                    }
                }
                return;
            }
        }
        if (current.dwellUntil() >= 0L) {
            if (currentTick >= current.dwellUntil()) {
                this.end(actorId, current, currentTick);
            }
            return;
        }
        if (ended.isEmpty()) {
            if (currentTick - current.startedTick() >= WALK_TIMEOUT_TICKS) {
                this.end(actorId, current, currentTick);
            }
            return;
        }
        this.outcomes.forget(current.walk());
        if (!ended.orElseThrow().arrived()) {
            this.running.remove(actorId);
            this.restUntil.put(actorId, currentTick + REST_TICKS);
            return;
        }
        if (current.partner() != null) {
            this.visits.arrived(actorId, current.partner());
            this.running.remove(actorId);
            this.restUntil.put(actorId, currentTick + REST_TICKS);
            return;
        }
        this.running.put(actorId, new Running(current.outing(), current.walk(), current.startedTick(), currentTick + DWELL_TICKS, null, current.goal()));
    }

    private void end(final ActorId actorId, final Running current, final long currentTick) {
        this.running.remove(actorId);
        this.cancel(actorId, current);
        this.restUntil.put(actorId, currentTick + REST_TICKS);
    }

    private void cancel(final ActorId actorId, final Running current) {
        if (current.dwellUntil() < 0L && !this.outcomes.ended(current.walk())) {
            this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, actorId, current.walk());
        }
        this.outcomes.forget(current.walk());
    }
}
