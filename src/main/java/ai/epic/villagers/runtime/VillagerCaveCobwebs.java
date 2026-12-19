package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.navigation.GroundGait;
import ai.epic.core.api.navigation.NavigationConstraints;
import ai.epic.core.api.navigation.NavigationMode;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.navigation.SurfaceRoutePreference;
import ai.epic.core.api.perception.PerceptionService;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.core.api.world.WorldSurveyService;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Sends one armed resident of a village into a nearby cave to cut a cobweb for its string, and back (
 * "Both, plus trade from fishing junk"; the bounds are villagers-review's reading of the design). The webs are
 * {@link VillagerCaveWebScan}'s; it reads current village protection when deciding which observed webs may be cut.
 * The gatherer is the one {@code VillagerPlantGathering}'s cobweb rule names (a resident
 * carrying a sword, a guard off duty among them, while its village wants a rod and holds fewer than two string).
 *
 * <p>A trip starts by day only, before {@link #START_BEFORE_TICK}, never in a thunderstorm, for a gatherer awake, off duty,
 * driven by no other owner (which keeps the starving, the eating and those at the hunger edge out), in a village not
 * alarmed, one trip a village at a time. Of its village's webs, the nearest not rested is taken only when: the stand
 * cell, and the columns every {@link VillagerLevelWay#STEP_BLOCKS} on the straight way to it, have light
 * {@link #LIGHT_LEAST} or more now (sky or block), so nobody is sent into the dark; Core sees no hostile within
 * {@link #HOSTILE_CLEAR_BLOCKS} of the gatherer; and Core's block log says no player changed blocks near the web
 * ({@link VillagerBlockLogAsk}; players set webs as traps and decoration). With no answer from the log the village rests a
 * day, said once; a player found there rests that web a day.</p>
 *
 * A committed web is rested so the old census cannot send a second visit. If the native string
 * leaves reach before pickup, a single retry uses the same break and item after 20 server ticks.
 *
 * <p>The way in is a Core walk to the stand cell on {@link #CAVE_ROUTE}: no water, no block changes, no emergency escape,
 * and no drop of more than one block, so every step is one a body can walk back up. Arrived, it cuts the web with its
 * sword in hand ({@code BREAK_BLOCK}, no approach) and picks the recorded original string up itself ({@code submitPickup}), so nobody else
 * is drawn into the cave by gleaning. On every end it walks back to the cell it set out from, on the same route, before
 * it is free: arrived and done, a refused or failed step, a hostile seen within {@link #HOSTILE_CLEAR_BLOCKS} at any
 * check, a thunderstorm, the hunger edge (going home is no work, and food is there), more than the band from its village's
 * height, two dark readings at the body on the way in, {@link #TRIP_TICKS} after the start, or the day reaching
 * {@link #HOME_BY_TICK}. Another owner taking it ({@link #preempt}), or its body going unseen a pass, cancels the trip;
 * it is walked back once it is seen and free again, within {@link #RETURN_TICKS}. A walk back
 * that fails is said once; the hole and perch exits, the call home and the off-level watch stand behind it. Each start
 * and end is logged. Memory only. Server-thread only.</p>
 *
 * <p>A cancellation refusal during the native string commit keeps the original
 * pickup and trip reserved on the server thread until Core settles the pickup.</p>
 */
final class VillagerCaveCobwebs {
    static final long CHECK_PERIOD_TICKS = 100L;
    /** The day time after which no trip starts. */
    static final long START_BEFORE_TICK = 11_000L;
    /** The day time by which a gatherer is walked back, whatever its trip has done. */
    static final long HOME_BY_TICK = 12_000L;
    /** How long a trip may take from its start to the start of its walk back, in ticks. */
    static final long TRIP_TICKS = 3_600L;
    /** How long a gatherer taken by another owner is waited for to be walked back, in ticks. */
    static final long RETURN_TICKS = 6_000L;
    /** The least light, sky or block, at the stand cell and on the way, for a trip. */
    static final int LIGHT_LEAST = 8;
    /** How near no hostile may be to a gatherer, in blocks. */
    static final double HOSTILE_CLEAR_BLOCKS = 16.0D;
    /** How long a web refused, failed or near a player's doing is not tried, and a village whose log gave no answer rests. */
    static final long REST_TICKS = 24_000L;
    static final String PURPOSE = "villagers_cave_string";
    private static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(10);
    /** A dry way that breaks and places nothing and drops at most one block, so each step can be walked back. */
    static final NavigationConstraints CAVE_ROUTE = new NavigationConstraints(true, false, false, false, false, false, 1.0D,
        SurfaceRoutePreference.PREFER_SURFACE, false);

    /** Reads the light of a cell where its chunk is loaded. */
    @FunctionalInterface
    interface Light {
        OptionalInt at(World world, int x, int y, int z);
    }

    /** One settling retry follows a definite reach refusal on the original string. */
    private static final long STRING_SETTLE_TICKS = 20L;

    private enum Stage { ASKING, IN, CUTTING, PICKING, SETTLING, BACK }

    private static final class Trip {
        /** The body that walks; a park or a replacement gives the character a new one ({@link #on}). */
        private ActorId gatherer;
        private final UUID identity;
        private final String who;
        private final String village;
        private final World world;
        private final VillagerCaveWebScan.Web web;
        private final Location start;
        private final long startedTick;
        private Stage stage = Stage.ASKING;
        private VillagerBlockLogAsk.Ask ask;
        private int darkReadings;
        private NavigationRequestId walk;
        private UUID action;
        private boolean returnWhenFree;
        private WorldActionRequestId webCut;
        private long retryStringAt;
        private String why;

        private Trip(final ActorId gatherer, final UUID identity, final String who, final String village, final World world,
            final VillagerCaveWebScan.Web web, final Location start, final long startedTick) {
            this.gatherer = gatherer;
            this.identity = identity;
            this.who = who;
            this.village = village;
            this.world = world;
            this.web = web;
            this.start = start;
            this.startedTick = startedTick;
        }
    }

    private final NavigationService navigation;
    private final WorldActionService worldActions;
    private final InventoryService inventory;
    private final PerceptionService perception;
    /** Asks Core's block log about a web before anybody is sent to it. */
    private final VillagerBlockLogAsk blockLog;
    private final VillagerNavigationOutcomes walks;
    private final VillagerWorkOutcomes actions;
    private final VillagerCaveWebScan scan;
    private final Light light;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private Function<String, BiPredicate<Integer, Integer>> keptClear = village -> (x, z) -> false;
    private Predicate<VillagerResidentView> gatherFor = view -> false;
    private Predicate<ActorId> atTheEdge = actorId -> false;
    /** Whether a world has a thunderstorm now; none until the host says ({@code World::isThundering}). */
    private Predicate<World> thundering = world -> false;
    private final Map<String, Trip> trips = new HashMap<>();
    /** Gatherers another owner took mid-trip, to be walked back once free, with the cell and the tick they were taken. */
    private final Map<UUID, Trip> owedReturns = new HashMap<>();
    private final Map<String, Long> restedWebs = new HashMap<>();
    private final Map<String, Long> restedVillages = new HashMap<>();
    private final java.util.Set<String> said = new java.util.HashSet<>();
    private long nextCheckTick = Long.MIN_VALUE;

    VillagerCaveCobwebs(
        final NavigationService navigation, final WorldActionService worldActions, final InventoryService inventory,
        final PerceptionService perception, final WorldSurveyService survey, final VillagerNavigationOutcomes walks,
        final VillagerWorkOutcomes actions, final VillagerCaveWebScan scan, final Light light, final Supplier<Instant> clock,
        final Logger logger
    ) {
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.perception = Objects.requireNonNull(perception, "perception");
        this.blockLog = new VillagerBlockLogAsk(Objects.requireNonNull(survey, "survey"));
        this.walks = Objects.requireNonNull(walks, "walks");
        this.actions = Objects.requireNonNull(actions, "actions");
        this.scan = Objects.requireNonNull(scan, "scan");
        this.light = Objects.requireNonNull(light, "light");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** @param keptClear the columns each village keeps clear */
    void keptClear(final Function<String, BiPredicate<Integer, Integer>> keptClear) {
        this.keptClear = Objects.requireNonNull(keptClear, "keptClear");
    }

    /** @param gatherFor who may cut webs for its village now: the cobweb rule's gatherer, carrying a sword */
    void gatherFor(final Predicate<VillagerResidentView> gatherFor) {
        this.gatherFor = Objects.requireNonNull(gatherFor, "gatherFor");
    }

    /** @param thundering whether a world has a thunderstorm now */
    void thundering(final Predicate<World> thundering) {
        this.thundering = Objects.requireNonNull(thundering, "thundering");
    }

    /** @param atTheEdge whether a body is at the hunger edge */
    void atTheEdge(final Predicate<ActorId> atTheEdge) {
        this.atTheEdge = Objects.requireNonNull(atTheEdge, "atTheEdge");
    }

    /** Reads the currently owned pickup without advancing the cave trip. */
    Optional<PickupRequestId> pendingStringPickup(String village) {
        var trip = this.trips.get(village);
        return trip == null || trip.stage != Stage.PICKING ? Optional.empty()
            : Optional.of(new PickupRequestId(trip.action));
    }

    /** @return residents on a cave trip, going, there or coming back */
    Set<ActorId> activeActorIds() {
        final java.util.Set<ActorId> active = new java.util.HashSet<>();
        this.trips.values().forEach(trip -> active.add(trip.gatherer));
        return Set.copyOf(active);
    }

    /**
     * Ends a gatherer's trip because another owner takes it; it is walked back once free again.
     *
     * @return whether it was on one
     */
    boolean preempt(final ActorId actorId, final long currentTick) {
        for (Map.Entry<String, Trip> entry : Map.copyOf(this.trips).entrySet()) {
            final Trip trip = entry.getValue();
            if (trip.gatherer.equals(actorId)) {
                if (!this.cancel(trip)) {
                    trip.returnWhenFree = true;
                    return true;
                }
                this.trips.remove(entry.getKey());
                if (trip.stage != Stage.ASKING) {
                    this.owedReturns.put(trip.identity, trip);
                }
                return true;
            }
        }
        return false;
    }

    /** Ends every trip; a walk under way is cancelled in Core. */
    void stop() {
        this.trips.values().forEach(trip -> {
            if (!this.cancel(trip)) this.actions.forget(trip.action);
        });
        this.trips.clear();
        this.owedReturns.clear();
    }

    /**
     * Follows every trip and, once a check is due, reads the caves and starts trips.
     *
     * @param currentTick server tick
     * @param capture the residents now
     * @param alarmed villages whose alarm is up
     * @param busy residents another owner drives
     */
    void tick(final long currentTick, final VillagerResidentCapture capture, final Set<String> alarmed, final Set<ActorId> busy) {
        if (!capture.complete()) {
            return;
        }
        this.restedWebs.values().removeIf(until -> until <= currentTick);
        this.restedVillages.values().removeIf(until -> until <= currentTick);
        for (Trip trip : List.copyOf(this.trips.values())) {
            this.follow(trip, capture.byActor(trip.gatherer).orElse(null), alarmed, currentTick);
        }
        for (Map.Entry<UUID, Trip> owed : Map.copyOf(this.owedReturns).entrySet()) {
            // Found by its character, so a body a park gave it anew is still walked back (villagers-review on 7f5941e).
            final VillagerResidentView view = capture.residents().stream()
                .filter(seen -> seen.resident().identityId().equals(owed.getKey())).findFirst().orElse(null);
            if (currentTick - owed.getValue().startedTick > TRIP_TICKS + RETURN_TICKS) {
                this.owedReturns.remove(owed.getKey());
            } else if (view != null && !busy.contains(view.actorId()) && !this.trips.containsKey(owed.getValue().village)) {
                this.owedReturns.remove(owed.getKey());
                owed.getValue().gatherer = view.actorId();
                this.trips.put(owed.getValue().village, owed.getValue());
                this.back(owed.getValue(), "it was taken by another owner and is free again", currentTick);
            }
        }
        if (currentTick < this.nextCheckTick) {
            return;
        }
        this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final World world = village.world();
            this.scan.step(village.key(), world, village.center().getBlockX(), village.center().getBlockY(), village.center().getBlockZ(),
                this.keptClear, world.getGameTime() / 24_000L);
            if (this.trips.containsKey(village.key()) || this.restedVillages.containsKey(village.key()) || alarmed.contains(village.key())
                || world.getTime() >= START_BEFORE_TICK || this.thundering.test(world)) {
                continue;
            }
            this.start(village, capture, busy, currentTick);
        }
    }

    private void start(final VillagerResidentCapture.Village village, final VillagerResidentCapture capture, final Set<ActorId> busy,
        final long currentTick) {
        final List<VillagerCaveWebScan.Web> webs = this.scan.webs(village.key()).stream()
            .filter(web -> !this.restedWebs.containsKey(webKey(village.world(), web))).toList();
        if (webs.isEmpty()) {
            return;
        }
        final Optional<VillagerResidentView> gatherer = capture.residents().stream()
            .filter(view -> view.villageKey().equals(village.key()) && view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty()
                && view.position() != null && VillagerGifts.atHome(view) && !busy.contains(view.actorId())
                && !this.atTheEdge.test(view.actorId()) && this.gatherFor.test(view) && this.sword(view.actorId()).isPresent())
            .min(Comparator.comparing(view -> view.actorId().toString()));
        if (gatherer.isEmpty()) {
            return;
        }
        final VillagerResidentView view = gatherer.orElseThrow();
        final Location from = new Location(view.world(), view.position().getBlockX() + 0.5D, view.position().getBlockY(),
            view.position().getBlockZ() + 0.5D);
        final Optional<VillagerCaveWebScan.Web> chosen = webs.stream()
            .sorted(Comparator.comparingDouble(web -> Math.hypot(web.x() - from.getX(), web.z() - from.getZ()) + 4.0D * Math.abs(web.y() - from.getY())))
            .filter(web -> this.lit(village.world(), from, web)).findFirst();
        if (chosen.isEmpty()) {
            this.sayOnce(village.key() + "|dark", "Village " + village.key() + " sends nobody for cave string: every web it knows lies"
                + " where the light is under " + LIGHT_LEAST + ".");
            return;
        }
        if (this.hostileNear(village.world(), from)) {
            return;
        }
        final Trip trip = new Trip(view.actorId(), view.resident().identityId(), view.resident().identityName(), village.key(), village.world(), chosen.orElseThrow(),
            from, currentTick);
        this.trips.put(village.key(), trip);
        this.ask(trip, currentTick);
    }

    private void follow(final Trip trip, final VillagerResidentView view, final Set<String> alarmed, final long currentTick) {
        if (trip.returnWhenFree || view == null) {
            // Unseen a pass (its chunk ticketless, or its body out for lag): the walk back is owed for when it is seen and
            // free again (villagers-review on ccb8d67).
            if (!this.cancel(trip)) {
                trip.returnWhenFree = true;
                return;
            }
            this.trips.remove(trip.village);
            if (trip.stage != Stage.ASKING && trip.stage != Stage.BACK) {
                this.owedReturns.put(trip.identity, trip);
            }
            return;
        }
        if (trip.stage == Stage.BACK) {
            final Optional<VillagerNavigationOutcomes.Outcome> back = this.walks.outcome(trip.walk);
            if (back.isPresent() || currentTick - trip.startedTick > TRIP_TICKS + RETURN_TICKS) {
                this.walks.forget(trip.walk);
                this.trips.remove(trip.village);
                if (back.isPresent() && back.orElseThrow().arrived()) {
                    this.logger.info(trip.who + " is back from the cave (" + trip.why + ").");
                } else {
                    this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, trip.gatherer, trip.walk);
                    this.logger.warning(trip.who + "'s walk back from the cave at " + trip.web.standX() + "," + trip.web.standY() + ","
                        + trip.web.standZ() + " did not arrive (" + back.map(VillagerNavigationOutcomes.Outcome::code).orElse("timed out")
                        + "); the hole and perch exits and the call home stand behind it.");
                }
            }
            return;
        }
        final String end = trip.why != null ? trip.why : this.endReason(trip, view, alarmed, currentTick);
        if (end != null) {
            if (!this.cancel(trip)) {
                trip.why = end;
                return;
            }
            if (trip.stage == Stage.ASKING) {
                this.trips.remove(trip.village);
            } else {
                this.back(trip, end, currentTick);
            }
            return;
        }
        switch (trip.stage) {
            case ASKING -> this.ask(trip, currentTick);
            case IN -> this.walkingIn(trip, view, currentTick);
            case CUTTING -> this.cutting(trip, currentTick);
            case PICKING -> this.picking(trip, currentTick);
            case SETTLING -> {
                if (currentTick >= trip.retryStringAt) this.pickString(trip, currentTick);
            }
            default -> { }
        }
    }

    /** Why a trip ends now, or null: the day, a storm, the alarm, the hunger edge, the band, its time, a hostile near. */
    private String endReason(final Trip trip, final VillagerResidentView view, final Set<String> alarmed, final long currentTick) {
        if (trip.world.getTime() >= HOME_BY_TICK) {
            return "the day is ending";
        }
        if (this.thundering.test(trip.world)) {
            return "a thunderstorm began";
        }
        if (alarmed.contains(trip.village)) {
            return "its village is alarmed";
        }
        if (this.atTheEdge.test(trip.gatherer)) {
            return "it is at the hunger edge, and food is at home";
        }
        if (view.position() == null || Math.abs(view.position().getY() - view.villageCenter().getY()) > VillagerCaveWebScan.BAND_BLOCKS) {
            return "it stands outside its village's height band";
        }
        if (currentTick - trip.startedTick > TRIP_TICKS) {
            return "its trip took too long";
        }
        if (trip.stage != Stage.ASKING && this.hostileNear(trip.world, view.position())) {
            return "a hostile came near";
        }
        if (trip.stage == Stage.IN) {
            // Core's route may turn through a dark side passage the straight line did not see: two dark readings at the body
            // send it back (villagers-review on ccb8d67).
            final int lightNow = this.light.at(trip.world, view.position().getBlockX(), view.position().getBlockY(),
                view.position().getBlockZ()).orElse(0);
            trip.darkReadings = lightNow < LIGHT_LEAST ? trip.darkReadings + 1 : 0;
            if (trip.darkReadings >= 2) {
                return "its way in turned dark";
            }
        }
        return null;
    }

    private void ask(final Trip trip, final long currentTick) {
        if (trip.ask == null) {
            trip.ask = this.blockLog.ask(VillagerWorldPositions.blockCenter(trip.world, trip.web.x(), trip.web.y(), trip.web.z()));
        }
        final VillagerBlockLogAsk.Result said = this.blockLog.follow(trip.ask, currentTick);
        switch (said.answer()) {
            case WAITING -> { }
            case NO_ANSWER -> this.unanswered(trip, said.why(), currentTick);
            case PLAYERS -> {
                this.restedWebs.put(webKey(trip.world, trip.web), currentTick + REST_TICKS);
                this.trips.remove(trip.village);
                this.logger.info("Village " + trip.village + " leaves the cave web at " + trip.web.x() + "," + trip.web.y() + "," + trip.web.z()
                    + ": " + said.player().orElse("a player") + " changed blocks near it.");
            }
            case CLEAR -> this.walkIn(trip, currentTick);
            default -> throw new IllegalStateException();
        }
    }

    private void unanswered(final Trip trip, final String why, final long currentTick) {
        this.trips.remove(trip.village);
        this.restedVillages.put(trip.village, currentTick + REST_TICKS);
        this.sayOnce(trip.village + "|log", "Village " + trip.village + " sends nobody for cave string: " + why
            + ", and without it nothing says no player set the webs there.");
    }

    private void walkIn(final Trip trip, final long currentTick) {
        final Optional<NavigationRequestId> walk = this.walk(trip.gatherer, new Location(trip.world, trip.web.standX() + 0.5D,
            trip.web.standY(), trip.web.standZ() + 0.5D));
        if (walk.isEmpty()) {
            this.restedWebs.put(webKey(trip.world, trip.web), currentTick + REST_TICKS);
            this.trips.remove(trip.village);
            return;
        }
        trip.walk = walk.orElseThrow();
        trip.stage = Stage.IN;
        this.logger.info(trip.who + " goes into a cave for string, to the web at " + trip.web.x() + "," + trip.web.y() + "," + trip.web.z()
            + " (request " + trip.walk.value() + ").");
    }

    private void walkingIn(final Trip trip, final VillagerResidentView view, final long currentTick) {
        final Optional<VillagerNavigationOutcomes.Outcome> in = this.walks.outcome(trip.walk);
        if (in.isEmpty()) {
            return;
        }
        this.walks.forget(trip.walk);
        if (!in.orElseThrow().arrived()) {
            this.restedWebs.put(webKey(trip.world, trip.web), currentTick + REST_TICKS);
            this.back(trip, "its way in ended " + in.orElseThrow().code(), currentTick);
            return;
        }
        final Optional<ItemKey> sword = this.sword(trip.gatherer);
        if (sword.isEmpty()
            || !this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, trip.gatherer, sword).succeeded()) {
            this.back(trip, "it holds no sword", currentTick);
            return;
        }
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()), trip.gatherer, WorldActionKind.BREAK_BLOCK,
            VillagerWorldPositions.blockCenter(trip.world, trip.web.x(), trip.web.y(), trip.web.z()), sword, VillagerCaveWebScan.COBWEB,
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, view.snapshot().ownerKey(), Set.of(WorldActionKind.BREAK_BLOCK),
                PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)),
            VillagerMutations.forAction(WorldActionKind.BREAK_BLOCK, VillagerCaveWebScan.COBWEB), false,
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()).withTrackedBreakDrops());
        if (submitted.value().isEmpty()) {
            this.restedWebs.put(webKey(trip.world, trip.web), currentTick + REST_TICKS);
            this.back(trip, "its cut was refused: " + submitted.code(), currentTick);
            return;
        }
        trip.action = submitted.value().orElseThrow().value();
        this.actions.watch(trip.action);
        trip.stage = Stage.CUTTING;
    }

    private void cutting(final Trip trip, final long currentTick) {
        final Optional<VillagerWorkOutcomes.Outcome> cut = this.actions.outcome(trip.action);
        if (cut.isEmpty()) {
            return;
        }
        final var origin = new WorldActionRequestId(trip.action);
        this.actions.forget(trip.action);
        trip.action = null;
        if (!cut.orElseThrow().completed()) {
            this.restedWebs.put(webKey(trip.world, trip.web), currentTick + REST_TICKS);
            this.back(trip, "its cut ended " + cut.orElseThrow().code(), currentTick);
            return;
        }
        this.restedWebs.put(webKey(trip.world, trip.web), currentTick + REST_TICKS);
        trip.webCut = origin;
        this.pickString(trip, currentTick);
    }

    private void pickString(final Trip trip, final long currentTick) {
        final ApiResult<PickupRequestId> pickup = VillagerWebString.pickup(this.worldActions, this.inventory,
            trip.gatherer, trip.webCut, VillagerWorldPositions.blockCenter(trip.world, trip.web.x(), trip.web.y(), trip.web.z()), 3.0D);
        if (pickup.value().isEmpty()) {
            this.back(trip, "it cut the web; the string was not picked up (" + pickup.code() + ")", currentTick);
            return;
        }
        trip.action = pickup.value().orElseThrow().value();
        this.actions.watch(trip.action);
        trip.stage = Stage.PICKING;
    }

    private void picking(final Trip trip, final long currentTick) {
        final Optional<VillagerWorkOutcomes.Outcome> picked = this.actions.outcome(trip.action);
        if (picked.isEmpty()) {
            return;
        }
        this.actions.forget(trip.action);
        trip.action = null;
        if (trip.retryStringAt == 0 && !picked.orElseThrow().completed()
                && "pickup_failed_item_out_of_reach".equals(picked.orElseThrow().code())) {
            trip.retryStringAt = currentTick + STRING_SETTLE_TICKS;
            trip.stage = Stage.SETTLING;
            return;
        }
        this.back(trip, picked.orElseThrow().completed() ? "it cut the web and has its string" : "it cut the web; the string was not"
            + " picked up (" + picked.orElseThrow().code() + ")", currentTick);
    }

    /** Walks a gatherer back to the cell it set out from, on the cave route. */
    private void back(final Trip trip, final String why, final long currentTick) {
        trip.why = why;
        final Optional<NavigationRequestId> walk = this.walk(trip.gatherer, trip.start);
        if (walk.isEmpty()) {
            this.trips.remove(trip.village);
            this.logger.warning(trip.who + " cannot be walked back from the cave (" + why + "): its walk was refused; the hole and perch"
                + " exits and the call home stand behind it.");
            return;
        }
        trip.walk = walk.orElseThrow();
        trip.stage = Stage.BACK;
        this.trips.put(trip.village, trip);
        this.logger.info(trip.who + " walks back from the cave: " + why + ".");
    }

    private Optional<NavigationRequestId> walk(final ActorId actorId, final Location to) {
        final NavigationRequest request = new NavigationRequest(VillagerOwnership.PLUGIN_KEY, actorId, VillagerWorldPositions.of(to),
            NavigationPriority.ROUTINE, NavigationMode.PHYSICAL, CAVE_ROUTE, VillagerNavigationRequests.VILLAGE_ARRIVAL, GroundGait.WALK);
        final Optional<NavigationRequestId> submitted = this.navigation.submit(request).value();
        submitted.ifPresent(this.walks::watch);
        return submitted;
    }

    /** Keeps an exact string pickup reserved while Core refuses cancellation during commit. */
    private boolean cancel(final Trip trip) {
        if (trip.walk != null && !this.walks.ended(trip.walk)) {
            this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, trip.gatherer, trip.walk);
        }
        if (trip.action != null) {
            if (trip.stage == Stage.CUTTING) {
                this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY, new WorldActionRequestId(trip.action));
            } else if (this.actions.outcome(trip.action).isEmpty()) {
                final var cancellation = this.inventory.cancelPickup(VillagerOwnership.PLUGIN_KEY, new PickupRequestId(trip.action));
                if (cancellation.outcome() == ai.epic.core.api.ApiOutcome.CONFLICT
                    && "pickup_committing".equals(cancellation.code())) return false;
            }
            this.actions.forget(trip.action);
            trip.action = null;
        }
        return true;
    }

    /** Whether the stand cell and the columns on the straight way to it from the start have light enough. */
    boolean lit(final World world, final Location from, final VillagerCaveWebScan.Web web) {
        final double length = Math.hypot(web.standX() + 0.5D - from.getX(), web.standZ() + 0.5D - from.getZ());
        final int steps = Math.max(1, (int) Math.ceil(length / VillagerLevelWay.STEP_BLOCKS));
        for (int step = 0; step <= steps; step++) {
            final double share = step / (double) steps;
            final int x = (int) Math.floor(from.getX() + (web.standX() + 0.5D - from.getX()) * share);
            final int y = (int) Math.floor(from.getY() + (web.standY() - from.getY()) * share);
            final int z = (int) Math.floor(from.getZ() + (web.standZ() + 0.5D - from.getZ()) * share);
            if (this.light.at(world, x, y, z).orElse(0) < LIGHT_LEAST) {
                return false;
            }
        }
        return true;
    }

    private boolean hostileNear(final World world, final Location at) {
        return this.perception.hostilesNear(VillagerWorldPositions.of(at), HOSTILE_CLEAR_BLOCKS, 1).value()
            .map(found -> !found.hostiles().isEmpty() || !found.complete()).orElse(true);
    }

    /** The first sword the gatherer carries, empty for none or an unreadable bag. Reads quantities only. */
    private Optional<ItemKey> sword(final ActorId actorId) {
        return this.inventory.aggregateCounts(actorId).value().flatMap(counts -> counts.entrySet().stream()
            .filter(entry -> entry.getKey().value().endsWith("_sword") && entry.getValue() > 0).map(Map.Entry::getKey).findFirst());
    }

    private void sayOnce(final String key, final String line) {
        if (this.said.add(key)) {
            this.logger.info(line);
        }
    }

    private static String webKey(final World world, final VillagerCaveWebScan.Web web) {
        return world.getUID() + ":" + web.x() + ":" + web.y() + ":" + web.z();
    }
}
