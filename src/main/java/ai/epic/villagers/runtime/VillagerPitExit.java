package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.core.api.navigation.ArrivalEnvelope;
import ai.epic.core.api.navigation.GroundGait;
import ai.epic.core.api.navigation.SurfaceRoutePreference;
import ai.epic.core.api.navigation.NavigationState;
import ai.epic.core.api.navigation.RouteEstimate;
import ai.epic.core.api.navigation.RouteEstimateId;
import ai.epic.core.api.navigation.RouteEstimateRequest;
import ai.epic.core.api.navigation.RouteEstimateState;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.navigation.NavigationConstraints;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.navigation.RouteMutationAuthorization;
import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.villagers.mining.VillagerDirtPitLayout;
import ai.epic.villagers.mining.VillagerDirtPitStore;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.bukkit.Location;

/**
 * Walks a resident that stands down in a dirt pit out of it, digging its way where no way leads out (Minds,
 * 2026-11-12: Stonewatch's forester stood in its village's spent pit below a rise of two, and every walk of hers
 * ended with no route; the maintainer's rule for the stranded: it "walks, swims or digs its way home", nothing vanishes).
 *
 * <p>Every {@link #CHECK_PERIOD_TICKS} each resident no other owner drives whose feet are in the square of a pit of
 * its village ({@link VillagerDirtPitLayout#contains}) and at least {@link #DEEP_BLOCKS} below where one stands on
 * the ground beside it is sent to a point on that ground, two blocks off the pit's stepped side: onto the top
 * block of that column where it is read within {@link #GROUND_SLACK_BLOCKS} of the pit's rim, since a goal that
 * hangs over sloping ground makes every route harder to prove (Core, 2026-11-13), else one above the rim. The
 * walk carries
 * Core's route mutation (API 2.68): where no ordinary route leaves, the body may break the soil kinds a pit digs
 * and set a carried block of {@link #PLACED} as a step, at most {@link #MAXIMUM_CHANGES} blocks; Core never breaks
 * a block a player placed. With a way out it is an ordinary walk and changes nothing. A walk that does not arrive
 * leaves the resident alone for {@link #AFTER_FAILURE_TICKS}; each walk's start and end is logged with Core's
 * request id. The resident is driven until the walk ends or {@link #WALK_TIMEOUT_TICKS} pass, when it is cancelled;
 * {@link #preempt} cancels it for another owner. Whoever a check finds down in a pit, driven or not, is
 * {@link #standingActorIds standing in it}; the host keeps field work from those, since each failed field walk
 * left Stonewatch's forester on the far side from her way out (Core, 2026-11-13: the pit exit comes before any
 * other walk).</p>
 *
 * <p>A failed frontier approach also permits one loaded local bank estimate. Core checks a chosen
 * soil rim without moving the body. Only a current no-route answer for that rim can admit a short
 * break-only escape. The normal protected-cell and native provenance checks still apply.</p>
 *
 * <p>A hole of any making is left the same way (Minds, 2026-11-13, after Hollowmead's blacksmith stood a hundred
 * blocks from home in a natural hole with every cell round her two to four above, and failed 24 walks in 72
 * seconds): an awake resident with no cell round it that a body could step, drop or jump to ({@link #hole}; a door
 * counts as a way out; a body standing in leaves is the leaf escape's, not a hole's, unless the leaf escape leaves that
 * leaf standing as a player's, {@link #leafLeftFor}) is walked to the lowest standing place
 * within {@link #RIM_BLOCKS} above it on any side, with
 * the same leave and {@link #BROKEN_IN_A_HOLE}, which adds stone and its kin, natural ground only; a side whose wall holds
 * anything else, a house's cobblestone or sandstone among it, is no way out, except in a hole that cannot be anyone's
 * building ({@link VillagerWildWalls}), whose way out may break sandstone, terracotta and cobblestone too. A hole with
 * a village's own barricade or plot frame in its world excludes those exact cells from route
 * changes and placement attachment ({@link VillagerOwnBlocks}). With no such
 * place it says so once and
 * waits; nothing else moves it. Memory only. Server-thread only.</p>
 */
public final class VillagerPitExit {
    static final long CHECK_PERIOD_TICKS = 100L;
    static final long WALK_TIMEOUT_TICKS = 2_400L;
    static final long AFTER_FAILURE_TICKS = 1_200L;
    /** How far below the ground beside the pit a resident's feet are before it is walked out: a rise it may not jump. */
    static final int DEEP_BLOCKS = 2;
    /** Ticks an ended frontier stall may offer a fresh local bank check. */
    private static final long DEPRESSION_STALL_TICKS = 1_200L;
    private static final Set<String> DEPRESSION_SOIL = Set.of("minecraft:dirt", "minecraft:grass_block");
    private static final Set<String> DEPRESSION_LANDING_SUPPORT = Set.of(
        "minecraft:grass_block", "minecraft:dirt", "minecraft:coarse_dirt", "minecraft:rooted_dirt",
        "minecraft:podzol", "minecraft:mycelium", "minecraft:stone", "minecraft:cobblestone",
        "minecraft:mossy_cobblestone", "minecraft:andesite", "minecraft:diorite", "minecraft:granite",
        "minecraft:tuff", "minecraft:calcite", "minecraft:deepslate", "minecraft:cobbled_deepslate");
    private static final ArrivalEnvelope DEPRESSION_ARRIVAL = new ArrivalEnvelope(0.35, 0.5, true);
    static final int MAXIMUM_CHANGES = 12;
    /** How far above or below a pit's rim the ground two blocks off its stepped side may lie and still be the goal. */
    static final int GROUND_SLACK_BLOCKS = 3;
    /** Ticks one block may take to dig by hand; soil takes far less. */
    static final int MAXIMUM_DIG_TICKS = 200;
    static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(10);
    static final String PURPOSE = "villagers_pit_exit";
    /**
     * What a pit is dug in, which the way out may break. Snow lies in layers; a snow block is left out, since snowy
     * villages build with it (team-lead, 2026-11-15), and so is every way out that adds to this set.
     */
    static final Set<String> BROKEN = Set.of("minecraft:dirt", "minecraft:grass_block", "minecraft:coarse_dirt", "minecraft:podzol",
        "minecraft:mycelium", "minecraft:rooted_dirt", "minecraft:sand", "minecraft:red_sand", "minecraft:gravel", "minecraft:clay",
        "minecraft:mud", "minecraft:snow", "minecraft:short_grass", "minecraft:fern");
    /**
     * What a way out of a natural hole may break as well: stone and its kin, each by its exact key, as Core matches them,
     * and natural only. What villages are built of (sandstone, terracotta, cobblestone) is never in it, so no way out is
     * dug through a village's walls (team-lead, 2026-11-15, on 634478d: a resident crawl-trapped in a house could otherwise
     * be dug out through them). The dig-out and the perch's stair down break the same set.
     */
    static final Set<String> BROKEN_IN_A_HOLE = java.util.stream.Stream.concat(BROKEN.stream(), java.util.stream.Stream.of(
        "minecraft:stone", "minecraft:andesite", "minecraft:diorite", "minecraft:granite",
        "minecraft:tuff", "minecraft:calcite", "minecraft:deepslate", "minecraft:cobbled_deepslate",
        // Every kind of leaves: a hole under a tree has leaves for a rim (live 2026-11-13: all four sides refused for
        // minecraft:oak_leaves). A player's leaves stay, by Core's own check.
        "minecraft:oak_leaves", "minecraft:spruce_leaves", "minecraft:birch_leaves", "minecraft:jungle_leaves", "minecraft:acacia_leaves",
        "minecraft:dark_oak_leaves", "minecraft:mangrove_leaves", "minecraft:cherry_leaves", "minecraft:pale_oak_leaves",
        "minecraft:azalea_leaves", "minecraft:flowering_azalea_leaves"))
        .collect(java.util.stream.Collectors.toUnmodifiableSet());
    /**
     * Ticks one block of a hole's wall may take by bare hand: Core drops from the list, without a word, a block that
     * cannot be dug within the limit (Core, 2026-11-13: stone and its kin 150, cobblestone 200, deepslate 300).
     */
    static final int MAXIMUM_DIG_TICKS_IN_A_HOLE = 320;
    /** Blocks a way out of a hole may change: Core cuts up to three a step, so six deep takes eighteen. */
    static final int MAXIMUM_CHANGES_IN_A_HOLE = 24;
    /** How far above its feet a place to stand is looked for on each side of a resident in a hole. */
    static final int RIM_BLOCKS = 6;
    private static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
    /** What a resident may set down as a step, when it carries any. */
    static final Set<ItemKey> PLACED = Set.of(new ItemKey("minecraft:dirt"), new ItemKey("minecraft:cobblestone"),
        new ItemKey("minecraft:cobbled_deepslate"), new ItemKey("minecraft:stone"), new ItemKey("minecraft:andesite"),
        new ItemKey("minecraft:diorite"), new ItemKey("minecraft:granite"));
    /** A dry village route that may break and place under the request's authorization. */
    private static final NavigationConstraints CLIMBING = VillagerNavigationRequests.CLIMBING_ROUTE;

    private final NavigationService navigation;
    private final Function<RouteEstimateId, Optional<RouteEstimate>> estimateStatus;
    private final VillagerNavigationOutcomes walks;
    private final Supplier<Map<String, List<VillagerDirtPitStore.Pit>>> pits;
    private final VillagerQuarrySites.Ground ground;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final Set<ActorId> standing = new java.util.HashSet<>();
    /** Those of {@link #standing} in a hole that is no pit of the village's: nobody's work takes them there. */
    private final Set<ActorId> inHole = new java.util.HashSet<>();
    private java.util.function.Consumer<ActorId> release = actorId -> { };
    /** Residents whose hole with no rim in reach was said. */
    private final Set<ActorId> holeSaid = new java.util.HashSet<>();
    private final Map<ActorId, Walk> walking = new HashMap<>();
    private final Map<ActorId, Long> restUntil = new HashMap<>();
    private final Map<ActorId, Long> stalledApproaches = new HashMap<>();
    private final Map<ActorId, RimEstimate> rimEstimates = new HashMap<>();
    private long nextCheckTick = Long.MIN_VALUE;

    /**
     * Creates the owner.
     *
     * @param navigation Core navigation
     * @param walks walk ends learned from Core events
     * @param pits every village's pits, by village key
     * @param ground ground reads, for the height of the walk's goal
     * @param clock wall clock for authorization expiry
     * @param logger plugin logger
     */
    public VillagerPitExit(
        final NavigationService navigation,
        final VillagerNavigationOutcomes walks,
        final Supplier<Map<String, List<VillagerDirtPitStore.Pit>>> pits,
        final VillagerQuarrySites.Ground ground,
        final Supplier<Instant> clock,
        final Logger logger
    ) {
        this(navigation, walks, pits, ground, clock, logger, id -> navigation.estimateStatus(id).value());
    }

    /** Allows the guarded native fixture to inject an incomplete read for the same estimate identity. */
    VillagerPitExit(
        final NavigationService navigation,
        final VillagerNavigationOutcomes walks,
        final Supplier<Map<String, List<VillagerDirtPitStore.Pit>>> pits,
        final VillagerQuarrySites.Ground ground,
        final Supplier<Instant> clock,
        final Logger logger,
        final Function<RouteEstimateId, Optional<RouteEstimate>> estimateStatus
    ) {
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.estimateStatus = Objects.requireNonNull(estimateStatus, "estimateStatus");
        this.walks = Objects.requireNonNull(walks, "walks");
        this.pits = Objects.requireNonNull(pits, "pits");
        this.ground = Objects.requireNonNull(ground, "ground");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** Makes a recently stalled actor eligible to assess a nearby natural bank. */
    void onEvent(final CoreEvent event) {
        if (!(event.detail().orElse(null) instanceof CoreEventDetail.NavigationEnded ended) || event.actorId().isEmpty()) {
            return;
        }
        final ActorId actor = event.actorId().orElseThrow();
        if (ended.state() == NavigationState.ARRIVED) {
            this.stalledApproaches.remove(actor);
            this.rimEstimates.remove(actor);
        } else if (ended.state() == NavigationState.FAILED
            && ended.failure().filter(ai.epic.core.api.navigation.NavigationFailureReason.PLANNING_LIMIT::equals).isPresent()
            && ended.detail().filter(detail -> detail.startsWith("goal_approach_stalled_")).isPresent()) {
            this.stalledApproaches.put(actor, event.serverTick() + DEPRESSION_STALL_TICKS);
        }
    }

    /**
     * Ends finished walks and, once a check is due, sends out whoever stands down in a pit.
     *
     * @param currentTick server tick
     * @param capture the capture every coordinator reads
     * @param busy residents another owner drives now
     */
    public void tick(final long currentTick, final VillagerResidentCapture capture, final Set<ActorId> busy) {
        for (Map.Entry<ActorId, Walk> entry : Map.copyOf(this.walking).entrySet()) {
            final Walk walk = entry.getValue();
            final Optional<VillagerNavigationOutcomes.Outcome> outcome = this.walks.outcome(walk.request());
            if (outcome.isEmpty() && currentTick < walk.startedTick() + WALK_TIMEOUT_TICKS) {
                continue;
            }
            if (outcome.isEmpty()) {
                this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, entry.getKey(), walk.request());
            }
            this.walks.forget(walk.request());
            this.walking.remove(entry.getKey());
            final boolean out = outcome.map(VillagerNavigationOutcomes.Outcome::arrived).orElse(false);
            if (!out) {
                this.restUntil.put(entry.getKey(), currentTick + AFTER_FAILURE_TICKS);
            }
            this.logger.info(walk.who() + (out ? " is out of " : " did not get out of ") + walk.pit()
                + (out ? "" : ": " + outcome.map(VillagerNavigationOutcomes.Outcome::code).orElse("timed_out")) + " (request "
                + walk.request().value() + ").");
        }
        this.restUntil.values().removeIf(until -> until <= currentTick);
        this.stalledApproaches.values().removeIf(until -> until <= currentTick);
        this.rimEstimates.keySet().retainAll(this.stalledApproaches.keySet());
        if (!capture.complete() || currentTick < this.nextCheckTick) {
            return;
        }
        this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        final Map<String, List<VillagerDirtPitStore.Pit>> known = this.pits.get();
        this.standing.clear();
        this.inHole.clear();
        for (VillagerResidentView view : capture.residents()) {
            if (view.position() == null) {
                continue;
            }
            final Location at = view.position();
            final Optional<VillagerDirtPitStore.Pit> in = known.getOrDefault(view.villageKey(), List.of()).stream()
                .filter(pit -> pit.worldId().equals(view.world().getUID())
                    && VillagerDirtPitLayout.contains(pit.x(), pit.surfaceY(), pit.z(), at.getBlockX(), at.getBlockY(), at.getBlockZ())
                    && at.getBlockY() <= pit.surfaceY() + 1 - DEEP_BLOCKS)
                .findFirst();
            if (in.isEmpty()) {
                // No pit of ours: a hole of any making, with no cell round it that a body could step or jump to.
                if (view.onDuty() || view.phase() == ai.epic.villagers.api.VillagerDailyPhase.ACTIVE) {
                    this.hole(view, capture).ifPresentOrElse(rim -> {
                        this.standing.add(view.actorId());
                        // Not its own way out, which the same call would end.
                        if (this.inHole.add(view.actorId()) && busy.contains(view.actorId()) && !this.walking.containsKey(view.actorId())) {
                            // Whatever another owner began with it before it was found here only fails: that is ended, so
                            // the way out is the next thing asked of it (live 2026-11-13: a trade walk to a resident in a
                            // hole ran a minute before it was given up).
                            this.release.accept(view.actorId());
                        }
                        if (!busy.contains(view.actorId()) && !this.walking.containsKey(view.actorId())
                            && !this.restUntil.containsKey(view.actorId())) {
                            this.digOut(view, rim, currentTick);
                        }
                    }, () -> {
                        this.holeSaid.remove(view.actorId());
                        if (!busy.contains(view.actorId()) && !this.walking.containsKey(view.actorId())
                            && !this.restUntil.containsKey(view.actorId())) {
                            this.assessDepressionBank(view, currentTick);
                        }
                    });
                }
                continue;
            }
            this.standing.add(view.actorId());
            if (!busy.contains(view.actorId()) && !this.walking.containsKey(view.actorId()) && !this.restUntil.containsKey(view.actorId())) {
                this.walkOut(view, in.orElseThrow(), currentTick);
            }
        }
    }

    /**
     * Uses a single asynchronous, no-mutation estimate on the chosen bank. Its result only
     * applies while the same resident stands in the same place and the same rim remains loaded.
     */
    private void assessDepressionBank(final VillagerResidentView view, final long currentTick) {
        final var actor = view.actorId();
        if (!this.stalledApproaches.containsKey(actor)) return;
        final var candidate = this.depressionBank(view);
        if (candidate.isEmpty()) {
            this.rimEstimates.remove(actor);
            return;
        }
        final var rim = candidate.orElseThrow();
        final var previous = this.rimEstimates.get(actor);
        if (previous == null || !previous.rim().equals(rim) || !previous.origin().getWorld().equals(view.world())
            || previous.origin().distanceSquared(view.position()) > 0.25D) {
            final var request = new RouteEstimateRequest(VillagerOwnership.PLUGIN_KEY, actor,
                new ai.epic.core.api.WorldPosition(view.world().getUID(), view.world().getKey().toString(),
                    rim.x() + 0.5D, rim.y(), rim.z() + 0.5D, 0, 0), GroundGait.WALK);
            this.rimEstimates.remove(actor);
            this.navigation.estimate(request).value().ifPresent(id -> {
                this.rimEstimates.put(actor, new RimEstimate(id, view.position().clone(), rim, currentTick));
                this.standing.add(actor);
                this.inHole.add(actor);
            });
            return;
        }
        final boolean current = currentTick - previous.requestedTick() <= 2 * CHECK_PERIOD_TICKS;
        final var estimate = this.estimateStatus.apply(previous.id());
        if (current && estimate.filter(answer -> answer.state() == RouteEstimateState.PLANNING).isPresent()) {
            this.standing.add(actor);
            this.inHole.add(actor);
            return;
        }
        this.stalledApproaches.remove(actor);
        this.rimEstimates.remove(actor);
        final var answer = estimate.filter(result -> result.actorId().equals(actor));
        this.logger.info(view.resident().identityName() + " assessed soil rim "
            + rim.x() + "," + rim.y() + "," + rim.z() + " (estimate " + previous.id().value()
            + ", " + (current ? answer.map(result -> result.state() + "/" + result.detailCode()).orElse("missing") : "expired")
            + ").");
        if (!current || answer.filter(result -> result.state() == RouteEstimateState.NO_ROUTE
            && result.detailCode().equals("no_route_in_known_world")).isEmpty()) return;
        final var own = this.ownBlocks.cells(view.world().getUID());
        if (own.isEmpty()) return;
        final var excluded = new java.util.HashSet<>(own.orElseThrow());
        excluded.add(new BlockCoordinate(rim.x(), rim.y() - 1, rim.z()));
        final Location out = new Location(view.world(), rim.x() + 0.5D, rim.y(), rim.z() + 0.5D);
        final var plain = VillagerNavigationRequests.visit(actor, out, NavigationPriority.ROUTINE);
        final var request = new NavigationRequest(plain.submitter(), actor, plain.target(), plain.priority(),
            plain.mode(), CLIMBING.withSurfaceRoutePreference(SurfaceRoutePreference.DIRECT), DEPRESSION_ARRIVAL,
            plain.groundGait()).withRouteMutation(new RouteMutationAuthorization(
                new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, view.resident().owner().ownerKey(),
                    Set.of(WorldActionKind.BREAK_BLOCK), PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)),
                DEPRESSION_SOIL, Set.of(), 3, MAXIMUM_DIG_TICKS_IN_A_HOLE, false)
                    .withExcludedCells(view.world().getUID(), excluded));
        final var submitted = this.navigation.submit(request);
        submitted.value().ifPresent(id -> {
            this.walks.watch(id);
            this.walking.put(actor, new Walk(id, view.resident().identityName(), "a natural bank", currentTick));
            this.standing.add(actor);
            this.inHole.add(actor);
            this.logger.info(view.resident().identityName() + " takes a bounded escape toward the soil bank at "
                + rim.x() + "," + rim.y() + "," + rim.z() + " (request " + id.value() + ").");
        });
    }

    /** Recognizes a dry, three-dimensional bank beside a lower floor with more than one steep face. */
    private Optional<BlockCoordinate> depressionBank(final VillagerResidentView view) {
        final Location at = view.position();
        final int y = at.getBlockY();
        final var own = this.ownBlocks.local(view.world().getUID());
        if (own.isEmpty() || this.ground.key(view.world(), at.getBlockX(), y, at.getBlockZ())
            .filter(key -> open(key) && !water(key)).isEmpty()) return Optional.empty();
        BlockCoordinate best = null;
        int faces = 0;
        for (int side = 0; side < 4; side++) {
            final int x = at.getBlockX() + SIDES[side][0];
            final int z = at.getBlockZ() + SIDES[side][1];
            for (int rise = 0; rise <= RIM_BLOCKS; rise++) {
                final int stand = y + rise;
                final var low = this.ground.key(view.world(), x, stand, z);
                final var high = this.ground.key(view.world(), x, stand + 1, z);
                if (low.isEmpty() || high.isEmpty() || water(low.orElseThrow()) || water(high.orElseThrow())) {
                    return Optional.empty();
                }
                if (!open(low.orElseThrow()) || !open(high.orElseThrow())) continue;
                if (rise >= DEEP_BLOCKS && java.util.stream.IntStream.range(y - 1, stand)
                        .allMatch(depth -> this.ground.key(view.world(), x, depth, z).filter(DEPRESSION_SOIL::contains).isPresent()
                            && !own.orElseThrow().test(new BlockCoordinate(x, depth, z)))) {
                    faces++;
                    final int dx = SIDES[side][0];
                    final int dz = SIDES[side][1];
                    for (int edge : new int[]{-1, 1}) {
                        final var landing = this.bankLanding(view, x + edge * dz, z - edge * dx, stand);
                        if (landing.isPresent() && (best == null || landing.orElseThrow().y() < best.y())) {
                            best = landing.orElseThrow();
                        }
                    }
                }
                break;
            }
        }
        return faces >= 2 ? Optional.ofNullable(best) : Optional.empty();
    }

    /** Finds a dry stance beside the bank on an independent, full-height support cell. */
    private Optional<BlockCoordinate> bankLanding(final VillagerResidentView view, final int x, final int z, final int bankY) {
        final int minimum = Math.max(view.position().getBlockY() + DEEP_BLOCKS, bankY - 1);
        for (int y = minimum; y <= bankY + 1; y++) {
            if (this.ground.key(view.world(), x, y - 1, z).filter(DEPRESSION_LANDING_SUPPORT::contains).isPresent()
                && this.ground.key(view.world(), x, y, z).filter(VillagerBodyCells::passable).isPresent()
                && this.ground.key(view.world(), x, y + 1, z).filter(VillagerBodyCells::passable).isPresent()) {
                return Optional.of(new BlockCoordinate(x, y, z));
            }
        }
        return Optional.empty();
    }

    /**
     * Reads whether a resident stands in a hole: none of the eight cells round it can be stepped or jumped to, each
     * being closed at the body's height and opening only {@link #DEEP_BLOCKS} or more above its feet. A cell open at
     * the body's height is no wall, whatever lies below it, so a body on a pillar, a roof or a cliff's edge is in no
     * hole. A door counts as a way out, so a body shut in a room is not in a hole. A crop or a flower is no wall, and a
     * body on farmland or a path has its feet above it ({@link VillagerBodyCells}). Water is open space a body swims
     * through, never a wall: a body with water beside its feet and head swims away as from open air, and a puddle on a
     * hole's floor leaves the hole a hole, its walls read as before (live 2026-11-15: Sandwall's Eric, swimming thirteen
     * blocks down a lake at -2665,55,816, was read as in a hole with no place to stand; villagers-review on 79c0c9a: water
     * at any depth must not hide a real hole).
     *
     * @return the feet cell's y and the rise from it to each of the eight cells' first standing place, empty when one of
     *     them is a way out or the ground round it is not loaded; a rise of 0 is a cell beside it at its own level whose
     *     leaves, broken, let it walk out on ground that is no tree's (unless the leaf escape leaves a player's leaf
     *     standing for it); a rise of -1 is a cell with no standing place within
     *     {@link #RIM_BLOCKS}, or whose first one stands on a tree's log or leaves, which a felling may take away
     */
    private Optional<Hole> hole(final VillagerResidentView view, final VillagerResidentCapture capture) {
        final Location at = view.position();
        final Optional<String> standsIn = this.ground.key(view.world(), at.getBlockX(), at.getBlockY(), at.getBlockZ());
        if (standsIn.isEmpty()) {
            return Optional.empty();
        }
        final int feet = VillagerBodyCells.feetY(at.getBlockY(), standsIn.orElseThrow());
        // A body standing in leaves is the leaf escape's, which breaks the leaves it stands in: leaves round it are no hole's
        // walls (live 2026-11-15, 18:43:08: Elsa, at the foot of an oak she was felling, was said to stand in a hole with no
        // place to stand within six blocks, and in the same second broke the leaf at her head and was out).
        final Optional<String> head = this.ground.key(view.world(), at.getBlockX(), feet + 1, at.getBlockZ());
        if ((standsIn.orElseThrow().endsWith("_leaves") || head.filter(block -> block.endsWith("_leaves")).isPresent())
            && !this.leafLeft.test(view.actorId())) {
            // But a leaf the leaf escape leaves standing, a player having placed it, is a wall like any (villagers-review
            // on c48c61e): a body shut in by it and rock is read as in a hole and digs out.
            return Optional.empty();
        }
        final int[] rises = new int[SIDES.length];
        java.util.function.Predicate<BlockCoordinate> own = null;
        Set<String> broken = BROKEN_IN_A_HOLE;
        boolean wildRead = false;
        for (int side = 0; side < SIDES.length; side++) {
            final int x = at.getBlockX() + SIDES[side][0];
            final int z = at.getBlockZ() + SIDES[side][1];
            rises[side] = -1;
            // Open air beside the body, at its feet and its head, is no wall: there is a floor to step or drop to, or a
            // drop too deep to take, as beside a pillar, a roof's edge or a cliff. Either way this is no hole.
            final Optional<String> besideFeet = this.ground.key(view.world(), x, feet, z);
            final Optional<String> besideHead = this.ground.key(view.world(), x, feet + 1, z);
            if (besideFeet.isEmpty() || besideHead.isEmpty() || open(besideFeet.orElseThrow()) && open(besideHead.orElseThrow())) {
                return Optional.empty();
            }
            // Leaves beside it at its own level, on ground that is no tree's, are a way out through them: a rise of 0
            // (live 2026-11-15, 20:06: Elsa, boxed in by the fallen canopy of the oak she had felled, with every rim on its
            // leaves, was said to have no place to stand and waited).
            final Optional<String> besideFloor = this.ground.key(view.world(), x, feet - 1, z);
            if (!this.leafLeft.test(view.actorId()) && leafOrOpen(besideFeet.orElseThrow()) && leafOrOpen(besideHead.orElseThrow())
                && besideFloor.isPresent()
                && !open(besideFloor.orElseThrow()) && !tree(besideFloor.orElseThrow())) {
                if (own == null) own = this.ownBlocks.local(view.world().getUID()).orElse(null);
                if (own == null) return Optional.of(blocked(feet));
                if (!ownedSolid(own, x, feet, z, besideFeet.orElseThrow())
                    && !ownedSolid(own, x, feet + 1, z, besideHead.orElseThrow())) rises[side] = 0;
                continue;
            }
            // A place to stand at feet - 3 to feet + 1 is a way out by a walk, a drop or a jump.
            for (int stand = feet - 3; stand <= feet + RIM_BLOCKS; stand++) {
                final Optional<String> under = this.ground.key(view.world(), x, stand - 1, z);
                final Optional<String> low = this.ground.key(view.world(), x, stand, z);
                final Optional<String> high = this.ground.key(view.world(), x, stand + 1, z);
                if (under.isEmpty() || low.isEmpty() || high.isEmpty()) {
                    return Optional.empty();
                }
                if (low.orElseThrow().endsWith("_door")) {
                    return Optional.empty();
                }
                if (!open(under.orElseThrow()) && open(low.orElseThrow()) && open(high.orElseThrow())) {
                    if (stand <= feet + 1) {
                        return Optional.empty();
                    }
                    if (own == null) own = this.ownBlocks.local(view.world().getUID()).orElse(null);
                    if (own == null) return Optional.of(blocked(feet));
                    if (!breakable(view, x, z, feet, stand, broken, own)) {
                        // Sandstone, terracotta or cobblestone may be dug where no building can be (VillagerWildWalls).
                        if (!wildRead && this.wildWalls != null) {
                            wildRead = true;
                            if (this.wildWalls.wild(view.world(), at.getBlockX(), feet, at.getBlockZ(), capture.villages().values())) {
                                broken = VillagerWildWalls.BROKEN_IN_A_WILD_HOLE;
                            }
                        }
                        if (!breakable(view, x, z, feet, stand, broken, own)) {
                            // A wall the way out may not break, a house's or any built one: no stair is cut toward it.
                            rises[side] = -1;
                            break;
                        }
                    }
                    // A rim on a tree's log or leaves is no goal: a felling may take it from under the stair (live
                    // 2026-11-15: Benedict, in a half-felled oak, was sent to stand on a log that was gone, over air).
                    rises[side] = tree(under.orElseThrow()) ? -1 : stand - feet;
                    break;
                }
            }
        }
        return Optional.of(new Hole(feet, rises, broken));
    }

    private static Hole blocked(final int feet) {
        final int[] rises = new int[SIDES.length];
        java.util.Arrays.fill(rises, -1);
        return new Hole(feet, rises, BROKEN_IN_A_HOLE);
    }

    private static boolean ownedSolid(final java.util.function.Predicate<BlockCoordinate> own,
                                      final int x, final int y, final int z, final String block) {
        return !open(block) && own.test(new BlockCoordinate(x, y, z));
    }

    /** Whether the wall on one side, from the body's feet to the head room over the rim, is open or what the way out may break. */
    private boolean breakable(final VillagerResidentView view, final int x, final int z, final int feet, final int stand,
        final Set<String> broken, final java.util.function.Predicate<BlockCoordinate> own) {
        for (int y = feet; y <= stand + 1; y++) {
            final String block = this.ground.key(view.world(), x, y, z).orElse("minecraft:bedrock");
            if (!open(block) && (!broken.contains(block)
                || y < stand - 1 && ownedSolid(own, x, y, z, block))) {
                return false;
            }
        }
        return true;
    }

    /** Whether a body passes through a block, or through it once its leaves are broken. */
    private static boolean leafOrOpen(final String block) {
        return open(block) || block.endsWith("_leaves");
    }

    /** Whether a block is part of a tree, which a felling may take away. */
    private static boolean tree(final String block) {
        return block.endsWith("_log") || block.endsWith("_wood") || block.endsWith("_stem") || block.endsWith("_hyphae")
            || block.endsWith("_leaves");
    }

    /** Whether a block is water a body swims in, a bubble column among it. */
    private static boolean water(final String block) {
        return "minecraft:water".equals(block) || "minecraft:bubble_column".equals(block);
    }

    /** Whether a body passes through a block: what it walks through, or water it swims through. */
    private static boolean open(final String block) {
        return VillagerBodyCells.passable(block) || water(block);
    }

    /**
     * Walks a resident out of a hole toward the lowest of its rims, with the pit exit's leave to break and place, stone
     * and its kin added since a natural hole is not always soil. With no rim in reach it says so once and waits.
     */
    private void digOut(final VillagerResidentView view, final Hole hole, final long currentTick) {
        final Location at = view.position();
        final int[] rises = hole.rises();
        final int feet = hole.feet();
        final String who = view.resident().identityName();
        final String where = at.getBlockX() + "," + at.getBlockY() + "," + at.getBlockZ();
        // The lowest rim whose wall is whole from her floor up to it: a side with open air in its wall has a drop or a
        // cave behind it, which no stair is cut toward (live 2026-11-13: the side first chosen had a thirty-block drop
        // beside it). With no whole wall on any side, the lowest rim of all.
        int best = -1;
        boolean bestWhole = false;
        for (int side = 0; side < rises.length; side++) {
            if (rises[side] < 0) {
                continue;
            }
            boolean whole = true;
            for (int y = feet - 2; y < feet + rises[side] && whole; y++) {
                whole = !open(this.ground.key(view.world(), at.getBlockX() + SIDES[side][0], y, at.getBlockZ() + SIDES[side][1]).orElse("minecraft:air"));
            }
            if (best < 0 || whole && !bestWhole || whole == bestWhole && rises[side] < rises[best]) {
                best = side;
                bestWhole = whole;
            }
        }
        if (best < 0) {
            if (this.holeSaid.add(view.actorId())) {
                this.logger.warning(who + " stands in a hole at " + where + " with no place to stand within " + RIM_BLOCKS
                    + " blocks above it on any side that it can reach without disturbing village property: it cannot dig out and waits.");
            }
            return;
        }
        final Location out = new Location(view.world(), at.getBlockX() + SIDES[best][0] + 0.5D, feet + rises[best],
            at.getBlockZ() + SIDES[best][1] + 0.5D);
        final NavigationRequest plain = VillagerNavigationRequests.visit(view.actorId(), out, NavigationPriority.ROUTINE);
        final var own = this.ownBlocks.cells(view.world().getUID());
        if (own.isEmpty()) return;
        final NavigationRequest request = new NavigationRequest(
            plain.submitter(), plain.actorId(), plain.target(), plain.priority(), plain.mode(), CLIMBING, plain.arrival(), plain.groundGait()
        ).withRouteMutation(new RouteMutationAuthorization(
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, view.resident().owner().ownerKey(),
                Set.of(WorldActionKind.BREAK_BLOCK, WorldActionKind.PLACE_BLOCK), PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)),
            hole.broken(), PLACED, MAXIMUM_CHANGES_IN_A_HOLE, MAXIMUM_DIG_TICKS_IN_A_HOLE, false).withExcludedCells(view.world().getUID(), own.orElseThrow()));
        final ApiResult<NavigationRequestId> submitted = this.navigation.submit(request);
        if (submitted.value().isEmpty()) {
            this.restUntil.put(view.actorId(), currentTick + AFTER_FAILURE_TICKS / 2);
            this.logger.info(who + " stands in a hole at " + where + "; its way out was refused: " + submitted.code() + ".");
            return;
        }
        final NavigationRequestId id = submitted.value().orElseThrow();
        this.walks.watch(id);
        this.walking.put(view.actorId(), new Walk(id, who, "the hole at " + where, currentTick));
        this.logger.info(who + (rises[best] == 0 ? " is boxed in by leaves" : " stands in a hole " + rises[best] + " deep") + " at "
            + where + " and digs out toward " + out.getBlockX() + ","
            + out.getBlockY() + "," + out.getBlockZ() + ", breaking only what a stair out needs (request " + id.value() + ").");
    }

    private void walkOut(final VillagerResidentView view, final VillagerDirtPitStore.Pit pit, final long currentTick) {
        // Beyond the stepped side: the row of lowest z keeps its step longest.
        final int outX = pit.x() + VillagerDirtPitLayout.SIDE / 2;
        final int outZ = pit.z() - 2;
        final int standY = this.ground.surface(view.world(), outX, outZ)
            .filter(top -> Math.abs(top - pit.surfaceY()) <= GROUND_SLACK_BLOCKS).map(top -> top + 1).orElse(pit.surfaceY() + 1);
        final Location out = new Location(view.world(), outX + 0.5D, standY, outZ + 0.5D);
        final NavigationRequest plain = VillagerNavigationRequests.visit(view.actorId(), out, NavigationPriority.ROUTINE);
        final var own = this.ownBlocks.cells(view.world().getUID());
        if (own.isEmpty()) return;
        final NavigationRequest request = new NavigationRequest(
            plain.submitter(), plain.actorId(), plain.target(), plain.priority(), plain.mode(), CLIMBING, plain.arrival(), plain.groundGait()
        ).withRouteMutation(new RouteMutationAuthorization(
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, view.resident().owner().ownerKey(),
                Set.of(WorldActionKind.BREAK_BLOCK, WorldActionKind.PLACE_BLOCK), PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)),
            BROKEN, PLACED, MAXIMUM_CHANGES, MAXIMUM_DIG_TICKS, false).withExcludedCells(view.world().getUID(), own.orElseThrow()));
        final String where = pit.x() + "," + pit.surfaceY() + "," + pit.z();
        final String who = view.resident().identityName();
        final ApiResult<NavigationRequestId> submitted = this.navigation.submit(request);
        if (submitted.value().isEmpty()) {
            this.restUntil.put(view.actorId(), currentTick + AFTER_FAILURE_TICKS / 2);
            this.logger.info(who + " stands down in the dirt pit at " + where + "; its walk out was refused: " + submitted.code() + ".");
            return;
        }
        final NavigationRequestId id = submitted.value().orElseThrow();
        this.walks.watch(id);
        this.walking.put(view.actorId(), new Walk(id, who, "the dirt pit at " + where, currentTick));
        this.logger.info(who + " stands down in the dirt pit at " + where + " and walks out, digging its way where none leads out (request "
            + id.value() + ").");
    }

    /** @return residents the last check found standing down in a pit of their village, whoever drives them */
    public Set<ActorId> standingActorIds() {
        return Set.copyOf(this.standing);
    }

    /** @param left residents whose leaf the leaf escape leaves standing, a player having placed it */
    public void leafLeftFor(final java.util.function.Predicate<ActorId> left) {
        this.leafLeft = Objects.requireNonNull(left, "left");
    }

    /** @param own a village's own barricades and plot frames, never a way out; without it none is known */
    void ownBlocks(final VillagerOwnBlocks own) {
        this.ownBlocks = Objects.requireNonNull(own, "own");
    }

    /** @param walls what tells a hole whose walls cannot be anyone's building; without it every hole keeps the narrow set */
    void wildWalls(final VillagerWildWalls walls) {
        this.wildWalls = Objects.requireNonNull(walls, "walls");
    }

    private java.util.function.Predicate<ActorId> leafLeft = actorId -> false;
    private VillagerWildWalls wildWalls;
    private VillagerOwnBlocks ownBlocks = VillagerOwnBlocks.EMPTY;

    /** @param release ends every other owner's work with a resident found in a hole */
    public void releaseFromAHole(final java.util.function.Consumer<ActorId> release) {
        this.release = Objects.requireNonNull(release, "release");
    }

    /**
     * @return residents the last check found in a hole that is no pit: they are nobody's errand, walk or work until
     *     they are out, a failed try at the way out included. One down in its village's pit may be its digger.
     */
    public Set<ActorId> inHoleActorIds() {
        return Set.copyOf(this.inHole);
    }

    /** @return residents whose walk out of a pit runs in Core */
    public Set<ActorId> activeActorIds() {
        return Set.copyOf(this.walking.keySet());
    }

    /**
     * Cancels a resident's walk out because another owner has it now.
     *
     * @param actorId resident actor
     * @param currentTick server tick
     * @return true when a walk was cancelled
     */
    public boolean preempt(final ActorId actorId, final long currentTick) {
        final Walk walk = this.walking.remove(actorId);
        if (walk == null) {
            return false;
        }
        this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, actorId, walk.request());
        this.walks.forget(walk.request());
        this.logger.info(walk.who() + "'s walk out of the dirt pit at " + walk.pit() + " is cut short: another owner has it.");
        return true;
    }

    /** Forgets every walk; one already submitted finishes in Core. */
    public void stop() {
        this.walking.values().forEach(walk -> this.walks.forget(walk.request()));
        this.walking.clear();
        this.restUntil.clear();
        this.standing.clear();
        this.inHole.clear();
        this.holeSaid.clear();
        this.stalledApproaches.clear();
        this.rimEstimates.clear();
        this.nextCheckTick = Long.MIN_VALUE;
    }

    /** A hole read round a body: the cell its feet are in, and the rise from it to each side's first standing place. */
    private record Hole(int feet, int[] rises, Set<String> broken) {
    }

    /** Start and bank recorded together for one Core estimate. */
    private record RimEstimate(RouteEstimateId id, Location origin, BlockCoordinate rim, long requestedTick) {}

    /** One walk out: Core's request, who walks, the pit's corner and when it began. */
    private record Walk(NavigationRequestId request, String who, String pit, long startedTick) {
    }
}
