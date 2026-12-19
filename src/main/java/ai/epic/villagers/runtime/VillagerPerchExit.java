package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.navigation.NavigationConstraints;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.navigation.NavigationState;
import ai.epic.core.api.navigation.RouteMutationAuthorization;
import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.core.api.navigation.SurfaceRoutePreference;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.mining.VillagerMineBlocks;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.ToDoubleFunction;
import java.util.logging.Logger;
import org.bukkit.Location;

/**
 * Walks a resident down from a perch, the hole exit's twin (Minds, 2026-11-13, after Core's planner fault named two
 * residents standing on roofs with no way down inside their safe drop): a body with open air round it and no cell
 * it can step, jump or drop to gets one deeper drop, at most {@link VillagerPerch#MAX_DROP} blocks, which costs it
 * health and not its life. {@link VillagerPitExit} rightly takes no such body for one in a hole.
 *
 * <p>Mutating ascents and descents exclude the recorded village cells supplied by {@link VillagerOwnBlocks}.
 * <p>A resident is looked at only once {@link #FAILED_WALKS} walks of its own have ended, by Core's typed reason, with no
 * route, a planner fault, the planning limit or incomplete world data, a goal with no stance left out, since one last
 * arrived ({@link #onEvent}), or hand-overs to or from it refused for want of a stance that reaches it
 * ({@link #unreachable}), or once it has stood awake in one cell for {@link #STILL_TICKS}, read then again only after
 * as long again ({@code stillSince}), so nobody standing happily on a balcony is touched more than that. An actual
 * upright pose is required before this standing-geometry heuristic runs. Crawling or unread pose drops an old
 * unsubmitted perch reservation; an exact already-admitted route remains tracked until settled. A body trapped crawling where it stands
 * ({@link VillagerTrappedBodies#trappedActorIds}) is given no new walk down. One that Core
 * found no way off for while it stands is still read here, a perch reading so too. Every
 * {@link #CHECK_PERIOD_TICKS} such a resident, awake, is read with {@link VillagerPerch#read}: ground with a way on
 * clears its count and leaves it alone; a perch makes it nobody's errand, walk or work ({@link #perchedActorIds}),
 * whatever another owner had begun with it being ended first, a failed try included. Then, when no other owner
 * drives it:</p>
 * <ul>
 * <li>With a way down, and health enough that the fall leaves it above its retreat health (one health for each
 * block beyond three, none into water; Core's own rule, which Core applies again), it is sent to the landing by an
 * ordinary walk with {@code spendFallDamage} on and emergency terrain escape off; a water landing's arrival does not
 * require stable support, which is how Core admits a water stance. Core takes the deeper drop only
 * after its safe phases found no route.</li>
 * <li>With too little health, on a perch of natural ground (soil, stone, leaves or a path all about it), it is sent
 * up a stair it digs to ground above with a way on, breaking only natural ground and never a path ({@code BROKEN}) and placing under the
 * hole exit's limits, falling no more than the safe drop ({@code digUp}); a starving body is no exception, since a way out is no work. Otherwise it
 * waits, and the line says how much more health it needs.</li>
 * <li>With no landing within six but one within {@link VillagerPerch#PLACED_BLOCKS} more, and a block of
 * {@link #PLACED} in its pockets, the same walk carries leave to place up to that many of its own blocks; it breaks
 * nothing, a roof being somebody's building.</li>
 * <li>Otherwise, on natural ground with ground above it, it digs a stair up to it as above; else it waits, and the
 * line says it needs a block to stand on.</li>
 * </ul>
 *
 * <p>A way down or stair up whose walk Core has ended without arriving {@link #GOAL_FAILURES} times is not asked again
 * for {@link #WAIT_SAID_TICKS}: a failed drop is followed by the stair up where the ground allows one, and otherwise by a
 * wait (live 2026-11-28 on the test server: Hope, on lake-shore sand twelve below Firholt, was sent to the same water cell one
 * block off 36 times in two hours, each ended by Core with no route). Arriving anywhere, or a reading of ground with a way
 * on, clears these counts.</p>
 *
 * <p>A wait is said once in {@link #WAIT_SAID_TICKS} and looked at again every {@link #AFTER_FAILURE_TICKS}, since
 * health may mend. Nothing moves it and nobody can hand it food up there, so by the maintainer's rule on the stranded it may
 * starve there and be replaced. Lines that say a state taken up are plain. A walk still running after
 * {@link #WALK_TIMEOUT_TICKS} ({@link #STAIR_TIMEOUT_TICKS} for a stair up, of at most {@link #RISE_BLOCKS} and
 * {@link #STAIR_CHANGES} changed blocks) is cancelled; the host may {@link #preempt} one for a conversation hold. Perch readings are kept across a restart by {@link VillagerPerchedStore}; the rest is memory
 * only. A complete Core listing can omit an unbound or deferred resident. Its roster membership therefore keeps
 * the recorded hold until the same character is seen again. A death or replacement retires the old
 * character's route and counters. Actor-only legacy readings need fresh upright terrain before work.
 * Server-thread only.</p>
 */
final class VillagerPerchExit {
    static final long CHECK_PERIOD_TICKS = 100L;
    static final long WALK_TIMEOUT_TICKS = 1_200L;
    /**
     * How far above a perch the stair up looks for ground, in blocks (live 2026-11-23 on the test server: four Stonefield residents
     * on ledges of a natural ravine 10 to 14 blocks below its rim waited there, the hole exit's six-block rim being
     * too short).
     */
    static final int RISE_BLOCKS = 16;
    /** The most blocks a stair up from a perch may change: Core's own ceiling, a stair up {@link #RISE_BLOCKS} cutting many. */
    static final int STAIR_CHANGES = RouteMutationAuthorization.MAXIMUM_CHANGED_BLOCKS;
    /** How long a stair up may run before it is cancelled and asked again, a block at a time by hand being slow. */
    static final long STAIR_TIMEOUT_TICKS = 6_000L;
    /** How long after a failed try or a wait a resident on a perch is looked at again. */
    static final long AFTER_FAILURE_TICKS = 600L;
    /** How often a wait is said, and how long a way down or stair up failed {@link #GOAL_FAILURES} times is left untried. */
    static final long WAIT_SAID_TICKS = 24_000L;
    /** How many times Core may end a walk to one landing or stair goal without arrival before that goal is left untried. */
    static final int GOAL_FAILURES = 2;
    /** Walks ended with no route, since one last arrived, before a resident is read for a perch. */
    static final int FAILED_WALKS = 2;
    /** How long an awake resident stands in one cell before it is read for a perch with no walk failed. */
    static final long STILL_TICKS = 6_000L;
    static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(10);
    static final String PURPOSE = "villagers_perch_exit";
    /** The blocks of its own a resident may stand at a landing's foot. */
    static final Set<ItemKey> PLACED = VillagerPitExit.PLACED;
    /**
     * The ground a perch must be all about it for a stair to be dug up from it: what the hole exit may break, which
     * holds nothing villages are built of, and a path, which Margaret's cliff ledge was. A path is never broken (the maintainer's
     * word, held to every errand: "just don't break the house or paths"), so the stair breaks only {@link #BROKEN}.
     */
    private static final Set<String> NATURAL = java.util.stream.Stream.concat(VillagerPitExit.BROKEN_IN_A_HOLE.stream(),
        java.util.stream.Stream.of("minecraft:dirt_path")).collect(java.util.stream.Collectors.toUnmodifiableSet());
    /**
     * Blocks that are natural ground beside a perch, never under its feet, unless they are a recorded village cell: generated under sand and in
     * lakes, but a village may build with them, so they are never broken (live 2026-11-23 on the test server: William stood two
     * blocks under the lake shore beside natural sandstone, and no stair up was asked).
     */
    private static final Set<String> NATURAL_UNLESS_BUILT = Set.of("minecraft:sandstone", "minecraft:red_sandstone", "minecraft:water");
    /** What the stair up from a perch may break: the hole exit's natural set, never a path. */
    private static final Set<String> BROKEN = VillagerPitExit.BROKEN_IN_A_HOLE;
    /** How far across from a perch the ground above it is looked for, in blocks. */
    static final int UP_REACH = 3;
    /** A dry way up that may break and place under the request's authorization, and falls no more than the safe drop. */
    private static final NavigationConstraints DIGGING = new NavigationConstraints(
        true, false, false, true, true, false, VillagerNavigationRequests.MAX_SAFE_DROP_BLOCKS, SurfaceRoutePreference.PREFER_SURFACE,
        false);
    /**
     * Core's typed reasons a walk ends that may mean the body cannot get down (core-scout, 2026-11-14: reading the code
     * text missed every planning-limit and incomplete-world-data end); a goal whose column holds no stance never counts.
     */
    private static final Set<ai.epic.core.api.navigation.NavigationFailureReason> STUCK = java.util.EnumSet.of(
        ai.epic.core.api.navigation.NavigationFailureReason.NO_ROUTE, ai.epic.core.api.navigation.NavigationFailureReason.PLANNER_FAULT,
        ai.epic.core.api.navigation.NavigationFailureReason.PLANNING_LIMIT,
        ai.epic.core.api.navigation.NavigationFailureReason.INCOMPLETE_WORLD_DATA);

    /** Reads a block of a world; empty where its chunk is not loaded. */
    @FunctionalInterface
    interface Blocks {
        /** @return the block's namespaced key */
        Optional<String> key(org.bukkit.World world, int x, int y, int z);
    }

    private final NavigationService navigation;
    private final VillagerNavigationOutcomes walks;
    private final Blocks blocks;
    private final Function<ActorId, OptionalDouble> health;
    private final Function<ActorId, Optional<ai.epic.core.api.state.ActorPose>> pose;
    private final ToDoubleFunction<VillagerResidentView> retreatHealth;
    private final Function<ActorId, Map<ItemKey, Integer>> carried;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final Logger plain;
    private Consumer<ActorId> release = actorId -> { };
    private final Map<ActorId, Integer> failed = new HashMap<>();
    /** Each resident's ways down and stairs up that Core ended without arrival, by goal cell text. */
    private final Map<ActorId, Map<String, GoalFailure>> failedGoals = new HashMap<>();
    private final Set<ActorId> perched = new HashSet<>();
    private final Map<ActorId, UUID> occupants = new HashMap<>();
    private final Set<UUID> deadOnRoster = new HashSet<>();
    private final Set<ActorId> legacy = new HashSet<>();
    private VillagerPerchedStore store;
    private ai.epic.villagers.population.VillagerResidentRoster roster;
    private final Set<ActorId> awaitingFirstWorkPass = new HashSet<>();
    private final Map<ActorId, Walk> walking = new HashMap<>();
    private final Map<ActorId, Long> restUntil = new HashMap<>();
    private final Map<ActorId, Long> waitSaid = new HashMap<>();
    /** Where each awake resident has stood since when, for one that stands still on a perch no owner asks to walk. */
    private final Map<ActorId, Still> still = new HashMap<>();
    private VillagerResidentCapture prepared;
    private long nextCheckTick = Long.MIN_VALUE;
    private VillagerOwnBlocks ownBlocks = VillagerOwnBlocks.EMPTY;

    /**
     * Creates the owner.
     *
     * @param navigation Core navigation
     * @param walks walk ends learned from Core events
     * @param blocks block reads in loaded chunks
     * @param health a resident's health now, empty when Core cannot read it
     * @param pose actual Core pose; missing/unavailable never certifies a standing perch
     * @param retreatHealth the health at or below which Core refuses a drop for a resident
     * @param carried what a resident carries
     * @param clock wall clock for authorization expiry
     * @param logger the residents' activity log
     */
    VillagerPerchExit(
        final NavigationService navigation,
        final VillagerNavigationOutcomes walks,
        final Blocks blocks,
        final Function<ActorId, OptionalDouble> health,
        final Function<ActorId, Optional<ai.epic.core.api.state.ActorPose>> pose,
        final ToDoubleFunction<VillagerResidentView> retreatHealth,
        final Function<ActorId, Map<ItemKey, Integer>> carried,
        final Supplier<Instant> clock,
        final Logger logger
    ) {
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.walks = Objects.requireNonNull(walks, "walks");
        this.blocks = Objects.requireNonNull(blocks, "blocks");
        this.health = Objects.requireNonNull(health, "health");
        this.pose = Objects.requireNonNull(pose, "pose");
        this.retreatHealth = Objects.requireNonNull(retreatHealth, "retreatHealth");
        this.carried = Objects.requireNonNull(carried, "carried");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.plain = VillagerActivityLogger.plain(logger);
    }

    /** @param own a village's own barricades and plot frames, never a way out; without it none is known */
    void ownBlocks(final VillagerOwnBlocks own) {
        this.ownBlocks = Objects.requireNonNull(own, "own");
    }

    /**
     * Keeps the perch readings in {@code store} and holds every resident it remembers until its next read, so a restart
     * gives none of them other work first ("Remember across restart").
     *
     * @param store where the readings live
     * @param roster recorded characters, including those whose bodies are temporarily unbound
     */
    void remember(final VillagerPerchedStore store, final ai.epic.villagers.population.VillagerResidentRoster roster) {
        this.store = Objects.requireNonNull(store, "store");
        this.roster = Objects.requireNonNull(roster, "roster");
        final var saved = new HashMap<>(store.load());
        for (var resident : roster.all()) {
            final ActorId actor = resident.actorId();
            final UUID character = resident.identityId();
            this.occupants.put(actor, character);
            final var reading = saved.remove(actor);
            if (reading == null) continue;
            if (!reading.world().equals(resident.owner().worldUuid())
                || reading.character().isPresent() && !reading.character().get().equals(character)) {
                store.remove(actor);
            } else if (reading.character().isEmpty()) {
                this.legacy.add(actor);
            } else {
                this.perched.add(actor);
                this.awaitingFirstWorkPass.add(actor);
                this.plain.info("Restored perch hold actor=" + actor + " character=" + character
                    + " name=" + resident.identityName() + " before the first work pass.");
            }
        }
        saved.keySet().forEach(store::remove);
    }

    /** Clears the departing character's own route and observations. Its reused bed actor may already have another occupant. */
    void departed(final ActorId actor, final UUID identity, final String bedSlot) {
        if (identity.equals(this.occupants.get(actor))) {
            final Walk walk = this.walking.remove(actor);
            if (walk != null) {
                this.walks.forget(walk.request());
                this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, actor, walk.request());
            }
            this.forget(actor);
            this.failed.remove(actor);
            this.failedGoals.remove(actor);
            this.still.remove(actor);
            this.waitSaid.remove(actor);
            this.restUntil.remove(actor);
            this.occupants.remove(actor);
        }
        // A dead person's row deliberately remains until its replacement. A cached capture of that person
        // cannot read the new provider's geometry while the replacement ensure/roster write is in flight.
        if (this.roster != null && this.roster.byBedSlot(bedSlot).filter(r -> r.identityId().equals(identity)).isPresent()) {
            this.deadOnRoster.add(identity);
        } else {
            this.deadOnRoster.remove(identity);
        }
    }

    private boolean current(final VillagerResidentView view) {
        final var person = view.resident();
        return !this.deadOnRoster.contains(person.identityId()) && (this.roster == null
            || this.roster.byBedSlot(person.bedSlotKey()).filter(r -> r.identityId().equals(person.identityId())
                && r.actorId().equals(view.actorId())).isPresent());
    }

    /** Validates inherited state before any host reads work holders. An unbound body leaves a legacy hint pending. */
    void beforeWork(final VillagerResidentCapture capture) {
        if (this.prepared == capture) return;
        this.prepared = capture;
        for (var view : capture.residents()) {
            if (!this.current(view)) continue;
            final ActorId actor = view.actorId();
            final UUID character = view.resident().identityId();
            final UUID previous = this.occupants.get(actor);
            if (previous != null && !previous.equals(character)) {
                this.departed(actor, previous, view.resident().bedSlotKey());
            }
            this.occupants.put(actor, character);
            if (!this.legacy.contains(actor) || view.position() == null) continue;
            if (this.upright(actor) && this.read(view).perch()) {
                this.perched.add(actor);
                this.store.put(actor, view.world().getUID(), character);
                this.plain.info("Verified legacy perch from current ground actor=" + actor + " character=" + character
                    + " name=" + view.resident().identityName() + ".");
            } else {
                this.store.remove(actor);
            }
            this.legacy.remove(actor);
        }
    }

    /** Adds known perches to the host's actual patrol and work exclusions before the next terrain read. */
    void withholdFromWork(final Set<ActorId> withheld, final VillagerResidentCapture capture) {
        for (var view : capture.residents()) {
            final ActorId actor = view.actorId();
            if (!this.perched.contains(actor) || !view.resident().identityId().equals(this.occupants.get(actor))) continue;
            withheld.add(actor);
            if (this.awaitingFirstWorkPass.remove(actor)) {
                this.plain.info("First work pass withheld restored perch actor=" + actor
                    + " character=" + view.resident().identityId() + " name=" + view.resident().identityName() + ".");
            }
        }
    }

    /** @param release ends every other owner's work with a resident found on a perch */
    void releaseFromAPerch(final Consumer<ActorId> release) {
        this.release = Objects.requireNonNull(release, "release");
    }

    /**
     * Counts a resident's walks that end with no route, and forgets the count when one arrives.
     *
     * @param event a Core navigation event
     */
    void onEvent(final CoreEvent event) {
        if (event.actorId().isEmpty() || !(event.detail().orElse(null) instanceof CoreEventDetail.NavigationEnded ended)) {
            return;
        }
        final ActorId actorId = event.actorId().orElseThrow();
        if (this.roster != null && !this.occupants.containsKey(actorId)) return;
        if (ended.state() == NavigationState.ARRIVED) {
            this.failed.remove(actorId);
            this.failedGoals.remove(actorId);
        } else if (ended.state() == NavigationState.FAILED && !ended.detail().orElse("").contains(VillagerTrappedBodies.BAD_GOAL)
            && (ended.failure().map(STUCK::contains)
                // A status with no typed reason is read by its code, as before Core typed every end.
                .orElse(event.code().contains("no_route") || event.code().contains("planner_fault")))) {
            this.failed.merge(actorId, 1, Integer::sum);
        }
    }

    /**
     * Counts a hand-over Core refused for want of a stance that reaches this resident or from which it reaches the other,
     * as a walk with no route counts: a body marooned on a perch that no owner asks to walk is known by this alone (live
     * 2026-11-15: Fallowmere's Margaret stood thirty minutes on a lone path block six blocks up a cliff, asked no walk,
     * every hand-over to her refused {@code no_interaction_standpoint}).
     *
     * @param actorId the giver or the receiver
     */
    void unreachable(final ActorId actorId) {
        if (this.roster != null && !this.occupants.containsKey(actorId)) return;
        this.failed.merge(actorId, 1, Integer::sum);
    }

    /**
     * Ends finished walks and, once a check is due, reads whoever keeps failing to walk and sends it down.
     *
     * @param currentTick server tick
     * @param capture the resident capture
     * @param busy residents another owner drives now
     */
    void tick(final long currentTick, final VillagerResidentCapture capture, final Set<ActorId> busy) {
        for (Map.Entry<ActorId, Walk> entry : Map.copyOf(this.walking).entrySet()) {
            final Walk walk = entry.getValue();
            final Optional<VillagerNavigationOutcomes.Outcome> outcome = this.walks.outcome(walk.request());
            if (outcome.isEmpty() && currentTick < walk.startedTick() + (walk.stair() ? STAIR_TIMEOUT_TICKS : WALK_TIMEOUT_TICKS)) {
                continue;
            }
            if (outcome.isEmpty()) {
                this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, entry.getKey(), walk.request());
            }
            this.walks.forget(walk.request());
            this.walking.remove(entry.getKey());
            final boolean down = outcome.map(VillagerNavigationOutcomes.Outcome::arrived).orElse(false);
            if (down) {
                this.forget(entry.getKey());
                this.failed.remove(entry.getKey());
                this.waitSaid.remove(entry.getKey());
                this.plain.info(walk.who() + " is down at " + walk.landing() + this.health.apply(entry.getKey()).stream()
                    .mapToObj(left -> " with " + (int) Math.floor(left) + " health").findFirst().orElse("") + ".");
            } else {
                this.restUntil.put(entry.getKey(), currentTick + AFTER_FAILURE_TICKS);
                this.failedGoals.computeIfAbsent(entry.getKey(), actor -> new HashMap<>()).merge(walk.landing(),
                    new GoalFailure(1, currentTick), (before, now) -> new GoalFailure(before.count() + 1, now.lastTick()));
                this.plain.info(walk.who() + " did not get down: " + outcome.map(VillagerNavigationOutcomes.Outcome::code).orElse("timed_out")
                    + " (request " + walk.request().value() + ").");
            }
        }
        this.restUntil.values().removeIf(until -> until <= currentTick);
        if (!capture.complete() || currentTick < this.nextCheckTick) {
            return;
        }
        this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        final Set<ActorId> seen = new HashSet<>();
        for (VillagerResidentView view : capture.residents()) {
            final ActorId actorId = view.actorId();
            if (!this.current(view)) continue;
            seen.add(actorId);
            if (!this.upright(actorId)) {
                // Actual Louisa/Petra were crawling and Core-idle under a low roof, yet this
                // stillness reader held them for a standing perch. Do not wait for failed roots
                // which an unsubmitted perch reservation itself can prevent from ever starting.
                if (!this.walking.containsKey(actorId)) {
                    final boolean reserved=this.forget(actorId);
                    this.failed.remove(actorId);this.still.remove(actorId);this.waitSaid.remove(actorId);this.restUntil.remove(actorId);
                    if (reserved) { this.plain.info(view.resident().identityName()+" is no longer reserved as a standing perch: its pose is not known upright."); }
                }
                continue;
            }
            final boolean still = this.stillSince(view, currentTick);
            if (view.position() == null || !(view.onDuty() || view.phase() == VillagerDailyPhase.ACTIVE)
                || this.failed.getOrDefault(actorId, 0) < FAILED_WALKS && !this.perched.contains(actorId) && !still
                || this.walking.containsKey(actorId) || this.restUntil.containsKey(actorId)) {
                continue;
            }
            final VillagerPerch.Read read = this.read(view);
            if (!read.perch()) {
                // Ground with a way on, or ground not read: its walks fail for another reason, and it is read again
                // only after as many more of them, or as long again standing still.
                this.still.put(actorId, new Still(this.cell(view), currentTick));
                this.forget(actorId);
                this.failed.remove(actorId);
                this.failedGoals.remove(actorId);
                this.waitSaid.remove(actorId);
                continue;
            }
            final boolean found = this.perched.add(actorId);
            if (found && this.store != null) {
                this.store.put(actorId, view.world().getUID(), view.resident().identityId());
            }
            if (found && busy.contains(actorId)) {
                // Whatever another owner began with it before it was found here only fails: that is ended first.
                this.release.accept(actorId);
            }
            if (!busy.contains(actorId)) {
                this.down(view, read, currentTick);
            }
        }
        this.still.keySet().retainAll(seen);
        this.failed.keySet().retainAll(seen);
        this.failedGoals.keySet().retainAll(seen);
        this.waitSaid.keySet().retainAll(seen);
        if (!seen.containsAll(this.perched)) {
            // Core can finish listing the registry before a roster resident has a bound body to capture.
            if (this.roster != null) {
                this.roster.all().forEach(resident -> seen.add(resident.actorId()));
            }
            for (ActorId actorId : Set.copyOf(this.perched)) {
                if (!seen.contains(actorId)) {
                    this.forget(actorId);
                }
            }
        }
    }

    /** Forgets a resident's perch, in memory and in the store; @return whether it was held as perched */
    private boolean forget(final ActorId actorId) {
        final boolean held = this.perched.remove(actorId);
        this.awaitingFirstWorkPass.remove(actorId);
        final boolean hint = this.legacy.remove(actorId);
        if ((held || hint) && this.store != null) {
            this.store.remove(actorId);
        }
        return held;
    }

    private VillagerPerch.Read read(final VillagerResidentView view) {
        final Location at = view.position();
        final Location middle = view.villageCenter();
        return VillagerPerch.read((x, y, z) -> this.blocks.key(view.world(), x, y, z),
            at.getBlockX(), this.feet(view), at.getBlockZ(), middle == null ? at.getBlockX() : middle.getBlockX(),
            middle == null ? at.getBlockZ() : middle.getBlockZ());
    }

    private boolean upright(final ActorId actorId) {
        try {
            return this.pose.apply(actorId).filter(value -> value==ai.epic.core.api.state.ActorPose.STANDING
                ||value==ai.epic.core.api.state.ActorPose.CROUCHING).isPresent();
        } catch (RuntimeException unavailable) { return false; }
    }

    private void down(final VillagerResidentView view, final VillagerPerch.Read read, final long currentTick) {
        final ActorId actorId = view.actorId();
        final String who = view.resident().identityName();
        final Location at = view.position();
        final String where = at.getBlockX() + "," + at.getBlockY() + "," + at.getBlockZ();
        final String perch = who + " stands on a perch at " + where + " (" + read.places() + " places, lowest edge "
            + (read.lowestEdge() == 0 ? "over nothing it could land on" : read.lowestEdge() + " blocks up") + ") with no way down within "
            + VillagerPerch.SAFE_DROP;
        final Map<ItemKey, Integer> pockets = this.carried.apply(actorId);
        final boolean hasBlock = PLACED.stream().anyMatch(item -> pockets.getOrDefault(item, 0) > 0);
        final Optional<VillagerPerch.Landing> chosen = read.landing().or(() -> hasBlock ? read.beyond() : Optional.empty());
        if (chosen.isEmpty() && this.digUp(view, perch, "no drop reaches ground", currentTick)) {
            return;
        }
        if (chosen.isEmpty()) {
            this.waits(actorId, perch + " and none within " + VillagerPerch.MAX_DROP + ": it waits, and needs a block to stand on"
                + (read.beyond().isPresent() ? " (dirt or cobblestone in its pockets would do)" : "") + ".", currentTick);
            return;
        }
        final VillagerPerch.Landing landing = chosen.orElseThrow();
        final String landingAt = landing.x() + "," + landing.y() + "," + landing.z();
        final int landingFailures = this.failures(actorId, landingAt, currentTick);
        if (landingFailures >= GOAL_FAILURES) {
            final String spent = perch + ": its drop to " + landingAt + " ended in Core without arriving " + landingFailures + " times";
            if (this.digUp(view, spent, "that drop fails", currentTick)) {
                return;
            }
            this.waits(actorId, spent + ", and no stair up is open; it waits, and tries that drop again after a day.", currentTick);
            return;
        }
        final boolean placing = read.landing().isEmpty();
        // With blocks stood at its foot the fall is at most the deepest allowed.
        final int cost = placing ? VillagerPerch.MAX_DROP - VillagerPerch.SAFE_DROP : landing.cost();
        final OptionalDouble health = this.health.apply(actorId);
        final double retreat = this.retreatHealth.applyAsDouble(view);
        if (health.isPresent() && health.getAsDouble() - cost <= retreat) {
            if (this.digUp(view, perch, "the drop would cost it too much", currentTick)) {
                return;
            }
            this.waits(actorId, perch + ": the drop of " + landing.drop() + " would cost " + cost + " of its "
                + (int) Math.floor(health.getAsDouble()) + " health; it waits, and needs "
                + ((int) Math.floor(retreat + cost - health.getAsDouble()) + 1) + " more health.", currentTick);
            return;
        }
        final Location target = new Location(view.world(), landing.x() + 0.5D, landing.y(), landing.z() + 0.5D);
        final NavigationRequest visit = VillagerNavigationRequests.visit(actorId, target, NavigationPriority.ROUTINE);
        final NavigationConstraints constraints = new NavigationConstraints(
            true, landing.water(), false, false, placing, false, VillagerNavigationRequests.MAX_SAFE_DROP_BLOCKS,
            SurfaceRoutePreference.PREFER_SURFACE, false).withSpendFallDamage(true);
        // A water landing has no stable footing at its surface: Core admits a water stance only without that demand
        // (core-e5, 2026-11-28: Hope's two-deep water cell held no admissible arrival, goal_column_holds_no_stance).
        final ai.epic.core.api.navigation.ArrivalEnvelope arrival = landing.water()
            ? new ai.epic.core.api.navigation.ArrivalEnvelope(visit.arrival().horizontalRadius(), visit.arrival().verticalRadius(), false)
            : visit.arrival();
        NavigationRequest request = new NavigationRequest(
            visit.submitter(), visit.actorId(), visit.target(), visit.priority(), visit.mode(), constraints, arrival, visit.groundGait());
        if (placing) {
            final var own = this.ownBlocks.cells(view.world().getUID());
            if (own.isEmpty()) return;
            request = request.withRouteMutation(new RouteMutationAuthorization(
                new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, view.resident().owner().ownerKey(),
                    Set.of(WorldActionKind.PLACE_BLOCK), PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)),
                // Nothing may be broken: no block is named, and the dig time is the least Core's record allows.
                Set.of(), PLACED, VillagerPerch.PLACED_BLOCKS, 1, false).withExcludedCells(view.world().getUID(), own.orElseThrow()));
        }
        final ApiResult<NavigationRequestId> submitted = this.navigation.submit(request);
        if (submitted.value().isEmpty()) {
            this.restUntil.put(actorId, currentTick + AFTER_FAILURE_TICKS);
            this.plain.info(perch + "; its way down to " + landingAt + " was refused: " + submitted.code() + ".");
            return;
        }
        final NavigationRequestId id = submitted.value().orElseThrow();
        this.walks.watch(id);
        this.walking.put(actorId, new Walk(id, who, landingAt, currentTick, false));
        this.waitSaid.remove(actorId);
        this.plain.info(perch + ": it drops " + landing.drop() + " at " + landingAt + (landing.water() ? ", into water, which costs it nothing"
            : placing ? ", standing up to " + VillagerPerch.PLACED_BLOCKS + " of its own blocks at the foot first, which costs about " + cost
            : ", which costs about " + cost) + (health.isPresent() ? " of its " + (int) Math.floor(health.getAsDouble()) + " health" : "")
            + " (request " + id.value() + ").");
    }

    /**
     * Sends a resident on a perch of natural ground up a stair it digs to ground above with a way on, with no fall beyond
     * the safe drop, when the drop would cost it too much health, no drop reaches ground, or Core ended the walk to its
     * landing {@link #GOAL_FAILURES} times without arriving (Minds, as director,
     * 2026-11-15: Fallowmere's Margaret, on a lone path block six up a cliff face, starved there; by the maintainer's rule nothing
     * moves her, so she digs out). Core's climb-out cuts steps up and level openings, never down, and placing only on a
     * block below (core-opus, the same day), so the goal is the lowest standing place within {@link #RISE_BLOCKS}
     * above the body's feet and {@link #UP_REACH} across, not itself a perch (a ledge below it in the same column is passed
     * over), nearest the village's centre among equals.
     * Only a perch whose every solid block about it is soil, stone or leaves, or a path ({@link #NATURAL}), or, beside it but
     * not under its feet, sandstone, water or ore that is no recorded village cell ({@link #NATURAL_UNLESS_BUILT}): a roof is
     * somebody's building. Core plans the stair and may find none; a stair goal Core ended {@link #GOAL_FAILURES} times
     * without arriving is not asked again for {@link #WAIT_SAID_TICKS}.
     *
     * @param perch the line's opening, naming the perch
     * @param why why it climbs instead of dropping, for the line
     * @return whether a walk was asked
     */
    private boolean digUp(final VillagerResidentView view, final String perch, final String why, final long currentTick) {
        final var own = this.ownBlocks.cells(view.world().getUID());
        if (own.isEmpty() || !this.naturalGround(view, own.orElseThrow())) {
            return false;
        }
        final Optional<int[]> top = this.groundAbove(view);
        if (top.isEmpty()) {
            return false;
        }
        final ActorId actorId = view.actorId();
        final int[] to = top.orElseThrow();
        final String goal = to[0] + "," + to[1] + "," + to[2];
        if (this.failures(actorId, goal, currentTick) >= GOAL_FAILURES) {
            return false;
        }
        final Location target = new Location(view.world(), to[0] + 0.5D, to[1], to[2] + 0.5D);
        final NavigationRequest visit = VillagerNavigationRequests.visit(actorId, target, NavigationPriority.ROUTINE);
        final NavigationRequest request = new NavigationRequest(visit.submitter(), visit.actorId(), visit.target(), visit.priority(),
            visit.mode(), DIGGING, visit.arrival(), visit.groundGait()
        ).withRouteMutation(new RouteMutationAuthorization(
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, view.resident().owner().ownerKey(),
                Set.of(WorldActionKind.BREAK_BLOCK, WorldActionKind.PLACE_BLOCK), PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)),
            // Only natural ground is broken on the way up, never the blocks villages are built of (villagers-review, 2026-11-15:
            // a house wall within reach could be dug).
            BROKEN, PLACED, STAIR_CHANGES,
            VillagerPitExit.MAXIMUM_DIG_TICKS_IN_A_HOLE, false).withExcludedCells(view.world().getUID(), own.orElseThrow()));
        final ApiResult<NavigationRequestId> submitted = this.navigation.submit(request);
        if (submitted.value().isEmpty()) {
            this.restUntil.put(actorId, currentTick + AFTER_FAILURE_TICKS);
            this.plain.info(perch + "; its stair up to " + goal + " was refused: " + submitted.code() + ".");
            return true;
        }
        final NavigationRequestId id = submitted.value().orElseThrow();
        this.walks.watch(id);
        this.walking.put(actorId, new Walk(id, view.resident().identityName(), goal, currentTick, true));
        this.waitSaid.remove(actorId);
        this.plain.info(perch + ": " + why + ", so it digs a stair up to the ground at " + goal
            + " (request " + id.value() + ").");
        return true;
    }

    /** The lowest standing place above a body's feet near it with a way on from it, nearest its village's centre among equals. */
    private Optional<int[]> groundAbove(final VillagerResidentView view) {
        final Location at = view.position();
        final int feet = this.feet(view);
        final Location middle = view.villageCenter();
        final int nearX = middle == null ? at.getBlockX() : middle.getBlockX();
        final int nearZ = middle == null ? at.getBlockZ() : middle.getBlockZ();
        final VillagerPerch.Blocks read = (x, y, z) -> this.blocks.key(view.world(), x, y, z);
        int[] best = null;
        double bestDistance = Double.MAX_VALUE;
        for (int dx = -UP_REACH; dx <= UP_REACH; dx++) {
            for (int dz = -UP_REACH; dz <= UP_REACH; dz++) {
                final int x = at.getBlockX() + dx;
                final int z = at.getBlockZ() + dz;
                for (int y = feet + 1; y <= feet + RISE_BLOCKS && (best == null || y <= best[1]); y++) {
                    if (!this.standing(read, x, y, z)) {
                        continue;
                    }
                    if (!stairGoal(VillagerPerch.read(read, x, y, z, nearX, nearZ))) {
                        // Another ledge of the same wall: the ground with a way on may lie higher in this column (live
                        // 2026-11-23 on the test server: Penelope's ravine wall had a ledge in every column under its rim).
                        continue;
                    }
                    final double distance = Math.pow(x - nearX, 2) + Math.pow(z - nearZ, 2);
                    if (best == null || y < best[1] || distance < bestDistance) {
                        best = new int[] {x, y, z};
                        bestDistance = distance;
                    }
                    break;
                }
            }
        }
        return Optional.ofNullable(best);
    }

    /**
     * Whether ground read above a perch may end its stair up: ground with a way on, or a ledge whose landing is water,
     * which costs nothing and is swum from (live 2026-11-23 on the test server: the only ground within reach above Stonefield's
     * ravine ledges was a strip of lake shore, read as a perch for want of dry ground beyond it).
     *
     * @param read the ground's reading
     * @return true when the stair may end there
     */
    static boolean stairGoal(final VillagerPerch.Read read) {
        return !read.perch() || read.landing().filter(VillagerPerch.Landing::water).isPresent();
    }

    /** Whether a cell is a standing place: open at feet and head over a block that is not open, and no tree's. */
    private boolean standing(final VillagerPerch.Blocks read, final int x, final int y, final int z) {
        final Optional<String> under = read.key(x, y - 1, z);
        final Optional<String> low = read.key(x, y, z);
        final Optional<String> high = read.key(x, y + 1, z);
        return under.isPresent() && low.isPresent() && high.isPresent() && !VillagerBodyCells.passable(under.orElseThrow())
            && VillagerBodyCells.passable(low.orElseThrow()) && VillagerBodyCells.passable(high.orElseThrow())
            && !under.orElseThrow().endsWith("_log") && !under.orElseThrow().endsWith("_leaves");
    }

    private int feet(final VillagerResidentView view) {
        final Location at = view.position();
        return this.blocks.key(view.world(), at.getBlockX(), at.getBlockY(), at.getBlockZ())
            .map(block -> VillagerBodyCells.feetY(at.getBlockY(), block)).orElse(at.getBlockY());
    }

    /**
     * Recognizes the natural context for an ascent. Adjacent ore is geological evidence only;
     * the separate mutation allowlist grants no ore breaks.
     */
    private boolean naturalGround(final VillagerResidentView view, final Set<BlockCoordinate> own) {
        final Location at = view.position();
        final int feet = this.feet(view);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int y = feet - 1; y <= feet + 1; y++) {
                    final int x = at.getBlockX() + dx;
                    final int z = at.getBlockZ() + dz;
                    final Optional<String> key = this.blocks.key(view.world(), x, y, z);
                    if (key.isEmpty()) {
                        return false;
                    }
                    final String block = key.orElseThrow();
                    // What it stands on must be natural ground itself: a sandstone roof is somebody's building.
                    final boolean support = dx == 0 && dz == 0 && y == feet - 1;
                    if (VillagerBodyCells.passable(block) || NATURAL.contains(block)
                        || !support && (NATURAL_UNLESS_BUILT.contains(block)
                            || VillagerMineBlocks.kind(block) == VillagerMineBlocks.Kind.ORE)
                            && !own.contains(new BlockCoordinate(x, y, z))) {
                        continue;
                    }
                    return false;
                }
            }
        }
        return true;
    }


    /** @return how many times Core ended a walk to {@code goal} without arrival within the last {@link #WAIT_SAID_TICKS} */
    private int failures(final ActorId actorId, final String goal, final long currentTick) {
        final GoalFailure failure = this.failedGoals.getOrDefault(actorId, Map.of()).get(goal);
        return failure == null || currentTick >= failure.lastTick() + WAIT_SAID_TICKS ? 0 : failure.count();
    }

    private void waits(final ActorId actorId, final String line, final long currentTick) {
        this.restUntil.put(actorId, currentTick + AFTER_FAILURE_TICKS);
        if (currentTick >= this.waitSaid.getOrDefault(actorId, Long.MIN_VALUE)) {
            this.waitSaid.put(actorId, currentTick + WAIT_SAID_TICKS);
            this.plain.info(line);
        }
    }

    /** @return residents the last check found on a perch: nobody's errand, walk or work until they are down */
    Set<ActorId> perchedActorIds() {
        return Set.copyOf(this.perched);
    }

    /** @return residents whose way down runs in Core */
    Set<ActorId> activeActorIds() {
        return Set.copyOf(this.walking.keySet());
    }

    /**
     * Cancels a resident's way down because a conversation hold has it now.
     *
     * @return true when a walk was cancelled
     */
    boolean preempt(final ActorId actorId, final long currentTick) {
        final Walk walk = this.walking.remove(actorId);
        if (walk == null) {
            return false;
        }
        this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, actorId, walk.request());
        this.walks.forget(walk.request());
        this.logger.info(walk.who() + "'s way down to " + walk.landing() + " is cut short: another owner has it.");
        return true;
    }

    /** Releases each exact owned request before shutdown. Persisted character readings survive for the next enable. */
    void stop() {
        this.walking.forEach((actor, walk) -> {
            this.walks.forget(walk.request());
            this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, actor, walk.request());
        });
        this.walking.clear();
        this.occupants.clear();
        this.deadOnRoster.clear();
        this.legacy.clear();
        this.still.clear();
        this.restUntil.clear();
        this.perched.clear();
        this.awaitingFirstWorkPass.clear();
        this.failed.clear();
        this.failedGoals.clear();
        this.waitSaid.clear();
        this.prepared = null;
        this.nextCheckTick = Long.MIN_VALUE;
    }

    /**
     * Whether an awake resident has stood in one cell for {@link #STILL_TICKS}: such a body is read for a perch even with
     * no walk of its own failed, as one no owner asks to walk shows itself no other way (live 2026-11-15: after a restart
     * Margaret, on her ledge, was asked no walk and handed nothing for ten minutes).
     */
    private boolean stillSince(final VillagerResidentView view, final long currentTick) {
        if (view.position() == null || view.phase() != VillagerDailyPhase.ACTIVE && !view.onDuty()) {
            this.still.remove(view.actorId());
            return false;
        }
        final long cell = this.cell(view);
        final Still before = this.still.get(view.actorId());
        if (before == null || before.cell() != cell) {
            this.still.put(view.actorId(), new Still(cell, currentTick));
            return false;
        }
        return currentTick >= before.since() + STILL_TICKS;
    }

    private long cell(final VillagerResidentView view) {
        final Location at = view.position();
        return ((long) at.getBlockX() & 0x3FFFFFFL) << 38 | ((long) at.getBlockY() & 0xFFFL) << 26 | (long) at.getBlockZ() & 0x3FFFFFFL;
    }

    /** A resident's cell and the tick it was first seen there. */
    private record Still(long cell, long since) {
    }

    /** How many walks to one goal Core ended without arrival, and the tick of the last. */
    private record GoalFailure(int count, long lastTick) {
    }

    /** One way down: Core's request, who walks, the landing and when it began. */
    private record Walk(NavigationRequestId request, String who, String landing, long startedTick, boolean stair) {
    }
}
