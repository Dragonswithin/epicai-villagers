package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.navigation.NavigationStatus;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerEngagementRequest;
import ai.epic.villagers.api.VillagerEngagementState;
import ai.epic.villagers.api.VillagerEngagementStatus;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerVisit;
import ai.epic.villagers.api.VillagerVisitId;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.population.VillagerTraderTripStore;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.ToIntFunction;
import java.util.logging.Logger;
import org.bukkit.Location;

/**
 * Sends each village's trader to the nearest other village and back (Villagers API 2.15; the maintainer,
 * 2026-10-28: villagers who go from village to village to trade, so a village gets what it cannot
 * make), by the rules of {@link VillagerTraderRule}. This owner keeps the trips, their phases and their
 * store; the road itself is {@link VillagerTraderRoad}'s, the chest trips at home are
 * {@link VillagerTraderLoads}'s, the choice of relief trips {@link VillagerTraderRelief}'s, why a village's trader stays at
 * home {@link VillagerTraderWaits}'s to say, and one trip's state is a {@link VillagerTraderTrip}.
 *
 * <p>A trip, one per trader and one visitor per host village: every {@link #START_PERIOD_TICKS} a
 * village whose trader is free, awake and at home, on a morning at least
 * {@link VillagerTraderRule#DAYS_BETWEEN_TRIPS} days of game time after its last departure, sends it when it has
 * something to take or to buy. It goes to the village in reach whose residents' wishes its chests
 * serve best, the nearest among equals ({@link VillagerTraderPlanner}, which an operator reads
 * beforehand through {@link #prospect}), and not at all where a host's wishes were read, hold nothing home can spare
 * and home looks to buy nothing. A village whose trader does not set out says why once per change of reason
 * ({@link #startOrSayWhyNot}). Loading: it takes what the host wishes for, then its village's
 * surplus ({@link VillagerTraderRule#load}), from the storehouse chests,
 * one Core chest transfer after another ({@code inventory().submitContainerTransfer},
 * {@code WITHDRAW}). The road: one Core navigation request in {@code SIMULATED_TRANSIT} to the
 * host's meeting well, else a workstation or chest nearest its middle, else the middle ({@link VillagerTraderRoad#target}; the
 * arrival line names which) ("Simulated, real when seen").
 * Core removes the body, moves a virtual position in a straight line and brings the body back at
 * the target; where a player sees the road the body is real there. That mode publishes no end
 * event, so the request's status is polled. Visiting: it stands where it arrived for
 * {@link VillagerTraderRule#stayTicks} while {@link VillagerNeighbourTrades} has it sell and buy as
 * a neighbour of the host village ({@link #visitors}, {@link #shopping}); then the road home, and
 * unloading what it bought and did not sell into its village's storehouse ({@code DEPOSIT}). It asks
 * for no deposit while it flees or fights, a deposit that ends without its goods is asked again
 * {@link #UNLOAD_ATTEMPTS} times, and a trip that still ends with village goods on the trader says so in a
 * warning; a chest trip Core refuses or ends for its pause for server pressure costs no try.</p>
 *
 * <p>While its trip lasts and it has a body, the trader is under a hold Villagers itself keeps
 * (reason {@link #REASON}), so no behavior of its own village walks it home, to bed or to work; a
 * consumer's hold replaces it and the trader then waits where it is. A trader that a reflex takes
 * in the host village, or whose road Core fails, turns for home ({@code abandoned_danger},
 * {@code abandoned_road}; one whose body is still in its own village asks no road home and puts its
 * load back, and a road home asked {@link #ROAD_HOME_ATTEMPTS} times in vain is said once and then
 * asked seldom); one that cannot be home before dusk does not set out
 * ({@code abandoned_too_late}); one still in the host village at dusk goes home at once, as does
 * one whose stay is over, whatever the hour: the road has no body unless a player watches. Only a deal or a
 * consumer's talk keeps it there. A trader whose road cannot begin on foot (Core API 2.112 walks the
 * first 24 blocks of every simulated road; a failure whose detail begins {@link #NO_WAY_OUT}) is shut
 * in, by a player or otherwise, and waits where it is with its trip open: nothing vanishes from a
 * cage. It is asked again after a minute, then twice as long each time while it has not moved, at most
 * every ten minutes ({@link #SHUT_IN_MAX_RETRY_TICKS}), stays the host's visitor if it is
 * there, the night included, and leaves by the usual rule the moment a road is taken. A trader that dies is replaced at its own bed as any resident
 * ({@code died}); one on the road whom Core knows no more, neither its actor nor its road, for ten minutes of awake
 * time is lost and put back at its bed as the same character, its load gone ({@code lost_on_the_road},
 * {@link #lostTraders}), and nothing else ends a trip
 * that waits on Core. Each trip's state is kept in {@link VillagerTraderTripStore}: after a restart the
 * road goes on with the request Core resumed, a visit starts its stay anew, and loading or unloading
 * is taken up from what the trader carries. A park stops the trips as a server stop does ({@link #stop}): the
 * stored trips are taken up again once the residents are back, each trader where it stood, on the road where
 * Core's road had it ({@link #onTheRoadAt}), or at its bed when it could not return there for about an hour of tries, and its
 * road is settled from there. Relief ("Let traders reach it"): {@link VillagerTraderRelief} decides which village
 * sends whom to a village in need, with a first step from its own chests as a gift, and begins the trip here; that
 * trip is not bound to one day, since the road has no body where no player watches: it leaves at the hour that brings
 * it there by day, puts its load into the host's chest ({@code DELIVERING}), stays, and takes the road home at the hour
 * that brings it home by day; it sells and buys nothing ({@link #relief}). An operator may {@link #send} a
 * trader at once. Arrivals and departures are reported to {@code visited}. Every chest trip that
 * moved its goods is logged with the item, amount and chest, and the operator's list and the line
 * logged at leaving the host show the same goods ({@link #goods}). Server-thread only.</p>
 */
public final class VillagerTravellingTraders {
    /** Reason code of the hold a trader is under while its trip lasts. */
    public static final String REASON = "trading_trip";
    static final long START_PERIOD_TICKS = 200L;
    /** Ticks the trader's hold lasts unless renewed, which every pass does. */
    static final int HOLD_TICKS = 200;
    /** How long one chest transfer is followed, in ticks. */
    static final long TRANSFER_TIMEOUT_TICKS = 3_600L;
    /**
     * How long one deposit at home is followed, in ticks: the trader stands in its village with the village's goods,
     * so a walk that does not arrive is given up soon and asked again (live 2026-11-12 on the test server: a walk that found
     * no route two blocks from the chest was waited on for three minutes, into the night).
     */
    static final long UNLOAD_TIMEOUT_TICKS = 600L;
    /** Ticks before a refused or failed road is asked of Core again. */
    static final long RETRY_TICKS = 200L;
    /** Roads asked of Core in vain before an outbound trip is given up. */
    static final int ROAD_ATTEMPTS = 3;
    /** Roads home asked of Core in vain before a warning says so and the road is asked only every {@link #SLOW_RETRY_TICKS}. */
    static final int ROAD_HOME_ATTEMPTS = 12;
    static final long SLOW_RETRY_TICKS = 1_200L;
    /**
     * The longest a shut-in trader that has not moved waits between two roads asked of Core, in ticks: ten minutes. Every
     * road asked costs Core a full planning attempt, and one shut in where it stands fails each time (core-scout,
     * 2026-11-13, of Emma's minute-by-minute asks from a water cauldron).
     */
    static final long SHUT_IN_MAX_RETRY_TICKS = 12_000L;
    /**
     * How Core's detail begins when a simulated road could not begin on foot (Core API 2.112): the body is shut in,
     * stands where it stopped, and never left.
     */
    static final String NO_WAY_OUT = "simulated_departure_on_foot_failed:";
    /** How near its village's middle a trader counts as at home, when it is also nearer to it than to the host, in blocks. */
    static final double HOME_BLOCKS = 128.0D;
    /** How near its target a trader with a body counts as arrived when Core gives no status, in blocks. */
    static final double ARRIVED_BLOCKS = 8.0D;
    /** How often a refused chest trip is asked again, and how long between, in ticks. */
    static final int CHEST_ATTEMPTS = 10;
    /** Deposits at home that may end without their goods before the trip ends with them on the trader. */
    static final int UNLOAD_ATTEMPTS = 5;
    static final long CHEST_RETRY_TICKS = 40L;
    /** Awake ticks, without a break, for which Core must know neither a trader's actor nor its road before it is lost: ten minutes. */
    static final long LOST_AFTER_AWAKE_TICKS = 12_000L;
    /** The most one pass adds to that count, so a pause between passes is no awake time. */
    static final long AWAKE_STEP_TICKS = 40L;
    /** Ticks between a chest trip's end and the trader's next step, the road among them. */
    static final long SETTLE_TICKS = 40L;

    private final NavigationService navigation;
    private final VillagerTraderWithdrawals withdrawals;
    private final InventoryService inventory;
    private final VillagerWorkOutcomes outcomes;
    private final VillagerVillageFeatureCatalog catalog;
    private final VillagerStorehouse.ContentsReader contents;
    private final VillagerTraderPlanner planner;
    private final VillagerEngagementRegistry engagements;
    private final Function<ActorId, Optional<UUID>> identities;
    private final VillagerTraderTripStore store;
    private final Function<String, String> labels;
    private final Logger logger;
    private final Map<UUID, VillagerTraderTrip> trips = new LinkedHashMap<>();
    private final Map<UUID, VillagerVisit> last = new HashMap<>();
    private BiConsumer<VillagerVisit, Boolean> visited = (visit, arrived) -> { };
    private long nextStartTick = Long.MIN_VALUE;
    private long lastTick = Long.MIN_VALUE;
    /** Whether Core lists an actor; null until the host says, and then no trader is ever declared lost. */
    private java.util.function.Predicate<ActorId> coreKnows;
    private java.util.function.Consumer<ActorId> lost = actorId -> { };
    /** The road a trader takes between villages. */
    private final VillagerTraderRoad road;
    /** A trader's chest trips at home. */
    private final VillagerTraderLoads loads;
    /** Relief trips for villages that cannot feed themselves or come by wood. */
    private final VillagerTraderRelief reliefTrips;
    /** Why each village's trader does not set out, said once per change of reason. */
    private final VillagerTraderWaits waits;
    private boolean resumed;

    /**
     * Creates the owner and takes up the trips the store kept.
     *
     * @param navigation Core navigation, for the road
     * @param inventory Core inventory, for chest transfers and what a trader carries
     * @param outcomes chest transfer ends learned from Core events
     * @param catalog villages' chests and meeting wells
     * @param contents reads a chest's contents
     * @param floor how many of an item a village keeps in its storehouse
     * @param worth an item's worth in the trade catalog, 0 when it prices none; a host is chosen by it
     * @param over how many of an item lie over its storage cap, given what a village's chests hold; taken first
     * @param wishes each resident's unfilled wishes
     * @param engagements conversation holds, for the trader's own
     * @param identities the character now living in a resident actor, empty when the actor is no
     *     resident any more
     * @param store trips under way and traders' last departures
     * @param labels a village's name beside its key, for log lines
     * @param logger where trips are logged
     */
    public VillagerTravellingTraders(
        final NavigationService navigation,
        final InventoryService inventory,
        final VillagerWorkOutcomes outcomes,
        final VillagerVillageFeatureCatalog catalog,
        final VillagerStorehouse.ContentsReader contents,
        final ToIntFunction<ItemKey> floor,
        final java.util.function.ToDoubleFunction<ItemKey> worth,
        final java.util.function.ToIntBiFunction<Map<ItemKey, Integer>, ItemKey> over,
        final Function<ActorId, ApiResult<List<VillagerWish>>> wishes,
        final VillagerEngagementRegistry engagements,
        final Function<ActorId, Optional<UUID>> identities,
        final VillagerTraderTripStore store,
        final Function<String, String> labels,
        final Logger logger
    ) {
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.withdrawals = new VillagerTraderWithdrawals(inventory);
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.contents = Objects.requireNonNull(contents, "contents");
        this.planner = new VillagerTraderPlanner(catalog, contents, floor, worth, wishes, labels, over,
            actorId -> inventory.snapshot(actorId).value().map(InventorySnapshot::aggregateCounts));
        this.engagements = Objects.requireNonNull(engagements, "engagements");
        this.identities = Objects.requireNonNull(identities, "identities");
        this.store = Objects.requireNonNull(store, "store");
        this.labels = Objects.requireNonNull(labels, "labels");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.road = new VillagerTraderRoad(navigation, inventory, catalog, labels, logger, this::save, this::free);
        this.loads = new VillagerTraderLoads(inventory, outcomes, catalog, logger, this::save);
        this.waits = new VillagerTraderWaits(labels, logger);
        this.reliefTrips = new VillagerTraderRelief(catalog, contents, store, labels, logger, new VillagerTraderRelief.Trips() {
            @Override
            public java.util.Collection<VillagerTraderTrip> under() {
                return VillagerTravellingTraders.this.trips.values();
            }

            @Override
            public boolean mayGo(final VillagerResidentView view, final Set<ActorId> reflexing, final Set<ActorId> busy) {
                return VillagerTravellingTraders.this.atHome(view, reflexing, busy)
                    && !VillagerTravellingTraders.this.trips.containsKey(view.resident().identityId())
                    && VillagerTravellingTraders.this.store.lastDay(view.resident().identityId())
                        .map(day -> day(view) - day >= VillagerTraderRule.DAYS_BETWEEN_TRIPS || day > day(view)).orElse(true);
            }

            @Override
            public boolean held(final String villageKey) {
                return VillagerTravellingTraders.this.tripsHeld.test(villageKey);
            }

            @Override
            public Map<ItemKey, Integer> carried(final ActorId actorId) {
                return VillagerTravellingTraders.this.carried(actorId);
            }

            @Override
            public void begin(final VillagerTraderTrip trip, final VillagerResidentView trader, final long currentTick) {
                VillagerTravellingTraders.this.trips.put(trip.identityId, trip);
                VillagerTravellingTraders.this.hold(trip, currentTick);
                try {
                    VillagerTravellingTraders.this.store.day(trip.identityId, day(trader));
                } catch (IOException failure) {
                    VillagerTravellingTraders.this.logger.warning("Trader " + trip.name + "'s departure day was not kept ("
                        + failure.getMessage() + ").");
                }
                VillagerTravellingTraders.this.save(trip);
            }
        });
    }

    /** @param hungry whether a resident is hungry, so its village's food wishes come first in a trip's plan */
    public void hungry(final java.util.function.Predicate<ActorId> hungry) {
        this.planner.hungry(hungry);
    }

    /** @param reserved items a resident holds for its own work under way, which a host resident never sells a trader */
    public void reserved(final Function<ActorId, Set<ItemKey>> reserved) {
        this.planner.reserved(reserved);
    }

    /** @param visited told of each arrival in a host village (true) and each departure from it (false) */
    public void onVisits(final BiConsumer<VillagerVisit, Boolean> visited) {
        this.visited = Objects.requireNonNull(visited, "visited");
    }

    /**
     * Advances every trip and, once a check is due, starts each village's next one.
     *
     * @param currentTick server tick
     * @param capture the latest capture
     * @param alarmed villages whose alarm is up
     * @param reflexing residents inside a Core reflex episode
     * @param busy residents another owner drives now, who do not set out
     * @param trading residents a neighbour trade has now, whose departure waits for it
     */
    public void tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Set<ActorId> reflexing,
        final Set<ActorId> busy,
        final Set<ActorId> trading
    ) {
        if (!capture.complete()) {
            return;
        }
        if (!this.resumed) {
            this.resume(currentTick);
        }
        // Awake time, for the trader Core no longer knows: counted in passes that ran, so rest and restarts do not count.
        final long awake = this.lastTick == Long.MIN_VALUE ? 0L : Math.max(0L, Math.min(AWAKE_STEP_TICKS, currentTick - this.lastTick));
        this.lastTick = currentTick;
        for (VillagerTraderTrip trip : List.copyOf(this.trips.values())) {
            if (this.lostOnTheRoad(trip, awake, currentTick)) {
                continue;
            }
            this.advance(trip, currentTick, capture, reflexing, trading);
        }
        if (currentTick < this.nextStartTick) {
            return;
        }
        this.nextStartTick = currentTick + START_PERIOD_TICKS;
        this.waits.retain(capture.villages().keySet());
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            if (this.trips.values().stream().anyMatch(trip -> trip.home.equals(village.key()))) {
                // Its trader is away: why it stays at home afterwards is said anew.
                this.waits.forget(village.key());
                continue;
            }
            this.startOrSayWhyNot(village.key(), capture, currentTick, alarmed, reflexing, busy);
        }
        this.reliefTrips.tick(currentTick, capture, alarmed, reflexing, busy);
    }

    /**
     * Starts a village's ordinary trip when the plan finds one worth the road and a trader of it may go, as before; when
     * none starts, says why once per change of reason ({@link VillagerTraderWaits}; live 2026-11-29 on the test server: no trader
     * set out all day and nothing said why; a plan's refusal was thrown away). The reasons are asked from the most lasting to the most
     * passing, so that a night's alarms and a trader's errands do not write a line each time they come and go: no
     * merchant or trader; a trip made within {@link VillagerTraderRule#DAYS_BETWEEN_TRIPS} game days; trips held after a
     * death on one; the plan's refusal (the hour, chests not read or none catalogued yet, nothing above the floor to
     * carry, no village in reach that wants what it has); an alarm; the trader asleep, on duty, held or at other work. The trader that goes is the
     * one that went before: the first that is free, at home and past its days between trips.
     */
    private void startOrSayWhyNot(
        final String home, final VillagerResidentCapture capture, final long currentTick, final Set<String> alarmed,
        final Set<ActorId> reflexing, final Set<ActorId> busy
    ) {
        final List<VillagerResidentView> residents = capture.residents().stream().filter(view -> view.villageKey().equals(home)).toList();
        final List<VillagerResidentView> traders = residents.stream().filter(view -> VillagerTraderRule.trader(view.professionId())).toList();
        if (traders.isEmpty()) {
            this.waits.say(home, "no_trader", "it has no merchant or trader (its roles: "
                + residents.stream().map(VillagerResidentView::professionId).sorted().distinct().toList() + ").");
            return;
        }
        final List<VillagerResidentView> rested = traders.stream()
            .filter(view -> this.store.lastDay(view.resident().identityId())
                // A last trip on a day still to come was made before the world's clock was set back; it counts as long ago.
                .map(day -> day(view) - day >= VillagerTraderRule.DAYS_BETWEEN_TRIPS || day > day(view)).orElse(true))
            .toList();
        if (rested.isEmpty()) {
            this.waits.say(home, "recent_trip", traders.getFirst().resident().identityName() + " made a trip within the last "
                + VillagerTraderRule.DAYS_BETWEEN_TRIPS + " game days.");
            return;
        }
        if (this.tripsHeld.test(home)) {
            this.waits.say(home, "trips_held", "it holds its trading trips since a trader of its was killed on one.");
            return;
        }
        final VillagerTraderPlanner.Plan plan = this.planner.plan(home, capture, true, this.hosts());
        if (plan.refusal() != null) {
            if (VillagerTraderPlanner.Plan.NOTHING_TO_CARRY.equals(plan.reason())
                && this.catalog.features(home, VillagerVillageFeatureKind.STORAGE).isEmpty()) {
                // No chest of it is catalogued, as at every start before the first survey: what it could carry is not
                // known, which is not "nothing in its chests to give".
                this.waits.say(home, VillagerTraderPlanner.Plan.CHESTS_NOT_READ, "none of its storage chests is catalogued yet.");
            } else {
                this.waits.say(home, plan.reason(), plan.refusal().replaceFirst("^No trader sent: ", ""));
            }
            return;
        }
        if (alarmed.contains(home)) {
            this.waits.say(home, "alarm", "its alarm is up.");
            return;
        }
        final Optional<VillagerResidentView> free = rested.stream().filter(view -> this.atHome(view, reflexing, busy)).findFirst();
        if (free.isEmpty()) {
            this.waits.say(home, "not_free", rested.getFirst().resident().identityName()
                + " is not free now (asleep, on duty, held, or at other work).");
            return;
        }
        final String answer = this.begin(free.orElseThrow(), plan, currentTick, false);
        if (this.trips.containsKey(free.orElseThrow().resident().identityId())) {
            this.waits.forget(home);
        } else {
            this.waits.say(home, "not_stored", answer.replaceFirst("^No trader sent: ", ""));
        }
    }

    /**
     * Sends a village's trader at once, for an operator ({@code /epicaivillagers trader send}). The
     * morning and the days between trips do not apply; night, distance, one visitor per host and
     * the trader being free and at home do.
     *
     * @param villageKey the trader's village
     * @param standIn a resident of that village to send though it is no merchant or trader, by
     *     name, for a live proof; empty for the village's own trader
     * @param currentTick server tick
     * @param capture the latest capture
     * @param reflexing residents inside a Core reflex episode
     * @param busy residents another owner drives now
     * @return the operator's answer
     */
    public String send(
        final String villageKey,
        final Optional<String> standIn,
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<ActorId> reflexing,
        final Set<ActorId> busy
    ) {
        if (!capture.complete()) {
            return "No trader sent: Villagers has no complete view of the residents yet.";
        }
        if (!this.resumed) {
            this.resume(currentTick);
        }
        final String village = this.labels.apply(villageKey);
        final List<VillagerResidentView> residents = capture.residents().stream()
            .filter(view -> view.villageKey().equals(villageKey)).toList();
        final Optional<VillagerResidentView> trader = standIn.isPresent()
            ? residents.stream().filter(view -> view.resident().identityName().equalsIgnoreCase(standIn.orElseThrow())).findFirst()
            : residents.stream().filter(view -> VillagerTraderRule.trader(view.professionId())).findFirst();
        if (trader.isEmpty()) {
            return standIn.isPresent()
                ? "No trader sent: no resident of village " + village + " is called " + standIn.orElseThrow() + "."
                : "No trader sent: village " + village + " has no merchant or trader (its roles: "
                    + residents.stream().map(VillagerResidentView::professionId).sorted().distinct().toList()
                    + "). For a proof, name a resident to stand in: trader send-as <name>.";
        }
        final VillagerResidentView view = trader.orElseThrow();
        if (this.trips.containsKey(view.resident().identityId())) {
            return "No trader sent: " + view.resident().identityName() + " is already away.";
        }
        if (this.trips.values().stream().anyMatch(trip -> trip.home.equals(villageKey))) {
            return "No trader sent: village " + village + " already has a trader away.";
        }
        if (!this.atHome(view, reflexing, busy)) {
            return "No trader sent: " + view.resident().identityName() + " is not free now (asleep, on duty, held, or at other work).";
        }
        return this.start(view, capture, currentTick, false, standIn.isPresent());
    }

    /** @return one line for each trip under way, for an operator */
    public List<String> lines() {
        if (this.trips.isEmpty()) {
            return List.of("No trader is away.");
        }
        return this.trips.values().stream().map(trip -> trip.name + " of " + this.labels.apply(trip.home) + " is "
            + trip.phase.name().toLowerCase(java.util.Locale.ROOT) + (trip.phase == VillagerTraderTrip.Phase.LOADING || trip.phase == VillagerTraderTrip.Phase.UNLOADING ? " at home" : "")
            + (trip.shutIn == null ? "" : " but cannot leave " + trip.shutIn + ": no way out on foot; waiting")
            + ", host " + this.labels.apply(trip.host) + ", carries " + this.goods(trip) + ", looks for " + shown(trip.wanted)
            + (trip.standIn ? " (a stand-in an operator sent)" : "") + ".").toList();
    }

    /** @return traders with a trip under way, whom no other owner drives */
    /** Where the road sets a body down in a village, for another owner that walks someone there ({@code VillagerRelocations}). */
    Optional<ai.epic.core.api.WorldPosition> roadTarget(final String villageKey, final UUID worldId, final VillagerResidentCapture capture) {
        return this.road.target(villageKey, worldId, capture);
    }

    public Set<ActorId> activeActorIds() {
        final Set<ActorId> active = new HashSet<>();
        this.trips.values().forEach(trip -> active.add(trip.actorId));
        return Set.copyOf(active);
    }

    /**
     * @param actorId a resident actor
     * @return whether it is a trader on the road, out or back
     */
    public boolean travelling(final ActorId actorId) {
        return this.trips.values().stream()
            .anyMatch(trip -> trip.actorId.equals(actorId) && (trip.phase == VillagerTraderTrip.Phase.OUTBOUND || trip.phase == VillagerTraderTrip.Phase.RETURNING));
    }

    /**
     * What a trader on the road carried when it set out on this stretch, for a park that cannot read
     * a bodiless actor's inventory, as kept in {@link #roadReadings}, so also after a restart mid-road.
     * Read from the stored trips, so it answers also before a restart's trips are taken up (the villages at rest).
     * Empty for anyone else.
     *
     * @param actorId an actor
     * @return its inventory as read at its last departure
     */
    public Optional<ai.epic.villagers.population.VillagerParkedInventories.Entry> onTheRoadWith(final ActorId actorId) {
        return this.storedOnTheRoad(actorId).flatMap(row -> this.road.reading(row.identityId()));
    }

    /** @return the stored trip of an actor on the road, the store being current with every phase and road */
    private Optional<VillagerTraderTripStore.Row> storedOnTheRoad(final ActorId actorId) {
        return this.store.trips().stream()
            .filter(row -> row.actorId().equals(actorId.value()) && (row.phase().equals(VillagerTraderTrip.Phase.OUTBOUND.name())
                || row.phase().equals(VillagerTraderTrip.Phase.RETURNING.name())))
            .findFirst();
    }

    /**
     * Keeps each trader's road reading on disk ({@code trader-road-inventories.yml}), so that a park after a restart
     * mid-road still knows what the trader carries; without it the readings live in memory only.
     *
     * @param readings the store, loaded
     */
    public void roadReadings(final ai.epic.villagers.population.VillagerParkedInventories readings) {
        this.road.readings(readings);
    }

    /**
     * Where a trader on the road is now, for a park that makes its body there again at the unpark: the place
     * Core's road has it, its virtual place on a simulated road included. Read from the stored trips, as
     * {@link #onTheRoadWith}. Empty for anyone else and while Core names no place.
     *
     * @param actorId an actor
     * @return its place on the road
     */
    public Optional<ai.epic.core.api.WorldPosition> onTheRoadAt(final ActorId actorId) {
        return this.storedOnTheRoad(actorId).flatMap(VillagerTraderTripStore.Row::transitId)
            .map(NavigationRequestId::new)
            .flatMap(request -> this.navigation.status(request).value()
                .filter(status -> VillagerTraderRoad.corresponds(status, actorId, request)))
            .flatMap(NavigationStatus::currentPosition);
    }

    /** Reads the private fixture's outstanding source withdrawal for interruption cleanup. */
    Optional<UUID> pendingSourceWithdrawal(final ActorId actorId) {
        return this.trips.values().stream()
            .filter(trip -> trip.actorId.equals(actorId) && trip.phase == VillagerTraderTrip.Phase.LOADING)
            .findFirst().map(trip -> trip.transfer);
    }

    /** Reads the private fixture's outstanding outbound navigation for interruption cleanup. */
    Optional<NavigationRequestId> pendingOutboundRoad(final ActorId actorId) {
        return this.trips.values().stream()
            .filter(trip -> trip.actorId.equals(actorId) && trip.phase == VillagerTraderTrip.Phase.OUTBOUND)
            .findFirst().map(trip -> trip.transit);
    }

    /** @return each trader now in a host village, with that village's key */
    public Map<ActorId, String> visitors() {
        final Map<ActorId, String> visiting = new HashMap<>();
        this.trips.values().stream().filter(VillagerTraderTrip::inHost).forEach(trip -> visiting.put(trip.actorId, trip.host));
        return Map.copyOf(visiting);
    }

    /**
     * What a visiting trader looks to buy, as wishes {@link VillagerNeighbourTrades} trades by: of
     * each wanted item as many as its village lacks, less what it has bought already; a wanted food is a wish for any
     * food, so the trader takes what food its host can spare (Minds, 2026-11-12: it looked for bread only).
     *
     * @param actorId a resident actor
     * @return its wishes while it visits, empty for anyone else
     */
    public Optional<List<VillagerWish>> shopping(final ActorId actorId) {
        return this.trips.values().stream().filter(trip -> trip.actorId.equals(actorId) && trip.inHost()).findFirst()
            .map(trip -> {
                final Map<ItemKey, Integer> carried = this.carried(actorId);
                final Map<ItemKey, Integer> own = trip.before == null ? Map.of() : trip.before;
                return trip.wanted.entrySet().stream()
                    .flatMap(want -> {
                        // A food looked for stands for any food (VillagerTraderRule.wanted): whatever the host spares is bought.
                        final List<ItemKey> accepted = VillagerNeedsPolicy.FOODS.contains(want.getKey()) ? VillagerNeedsPolicy.FOODS : List.of(want.getKey());
                        final int bought = accepted.stream().mapToInt(item -> Math.max(0, carried.getOrDefault(item, 0) - own.getOrDefault(item, 0))).sum();
                        // All of it bought is no wish: a wish holding what it wants is refused, and the refusal stopped the
                        // whole pass (live 2026-12-01 on the test server, "A wish wants at least one item more than it holds").
                        return bought >= want.getValue() ? java.util.stream.Stream.<VillagerWish>empty()
                            : java.util.stream.Stream.of(new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.BUILDING, accepted,
                                want.getValue(), Math.max(0, bought), "a trader buys what its village lacks"));
                    })
                    .toList();
            });
    }

    /**
     * @param villageKey a host village
     * @return the trips of the traders now in it, oldest first
     */
    public List<VillagerVisit> visitorsOf(final String villageKey) {
        return this.trips.values().stream().filter(trip -> trip.inHost() && trip.host.equals(villageKey))
            .map(VillagerTraderTrip::visit).toList();
    }

    /**
     * @param identityId a character
     * @return its trip under way, else its last since the runtime started
     */
    public Optional<VillagerVisit> visit(final UUID identityId) {
        final VillagerTraderTrip trip = this.trips.get(identityId);
        return trip != null ? Optional.of(trip.visit()) : Optional.ofNullable(this.last.get(identityId));
    }

    /**
     * Forgets the requests it follows for a server stop or a park; the trips stay stored and are taken up at the next
     * start, or once a park's residents are back.
     */
    public void stop() {
        this.trips.values().stream().filter(trip -> trip.transfer != null).forEach(trip -> this.outcomes.forget(trip.transfer));
        this.withdrawals.clear();
        this.trips.clear();
        this.waits.stop();
        this.resumed = false;
        this.nextStartTick = Long.MIN_VALUE;
    }

    private void resume(final long currentTick) {
        this.resumed = true;
        for (VillagerTraderTripStore.Row row : this.store.trips()) {
            final VillagerTraderTrip trip = new VillagerTraderTrip(new VillagerVisitId(row.visitId()), new ActorId(row.actorId()), row.identityId(),
                row.identityId().toString(), row.homeVillage(), row.hostVillage(), currentTick, row.standIn());
            row.carried().forEach((item, amount) -> trip.carried.put(new ItemKey(item), amount));
            row.wanted().forEach((item, amount) -> trip.wanted.put(new ItemKey(item), amount));
            row.before().ifPresent(held -> {
                trip.before = new HashMap<>();
                held.forEach((item, amount) -> trip.before.put(new ItemKey(item), amount));
            });
            trip.phase = VillagerTraderTrip.Phase.valueOf(row.phase());
            trip.exactLoading.addAll(row.loading());
            trip.transit = row.transitId().map(NavigationRequestId::new).orElse(null);
            trip.restoredRoad = trip.transit != null;
            trip.stayUntilTick = currentTick + VillagerTraderRule.MIN_STAY_TICKS;
            trip.unnamed = true;
            // What it was unloading is worked out again from what it carries, once it is seen at home.
            trip.unloadAgain = trip.phase == VillagerTraderTrip.Phase.UNLOADING;
            trip.relief = row.relief();
            trip.deliverAgain = trip.phase == VillagerTraderTrip.Phase.DELIVERING;
            this.trips.put(row.identityId(), trip);
            this.logger.info("Trader trip of " + row.identityId() + " from " + this.labels.apply(row.homeVillage()) + " taken up again, "
                + trip.phase.name().toLowerCase(java.util.Locale.ROOT) + ".");
        }
    }

    /** @param tripsHeld whether a village (by key) holds its trading trips after a death on one ({@code VillagerErrandHolds}) */
    public void holdTrips(final java.util.function.Predicate<String> tripsHeld) {
        this.tripsHeld = java.util.Objects.requireNonNull(tripsHeld, "tripsHeld");
    }

    private java.util.function.Predicate<String> tripsHeld = village -> false;

    private boolean atHome(final VillagerResidentView view, final Set<ActorId> reflexing, final Set<ActorId> busy) {
        return view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty() && view.position() != null
            && !reflexing.contains(view.actorId()) && !busy.contains(view.actorId())
            && this.engagements.activeFor(view.actorId()).isEmpty();
    }

    /** Decides a trip for a trader at home and starts its loading, or says why not. */
    private String start(
        final VillagerResidentView trader, final VillagerResidentCapture capture, final long currentTick, final boolean morningOnly,
        final boolean standIn
    ) {
        final String home = trader.villageKey();
        if (this.tripsHeld.test(home)) {
            // A mob or a player killed its last trader on the road: no trip is begun until the hold is over. A trip
            // under way is not touched.
            return "No trader sent: village " + this.labels.apply(home) + " holds its trading trips since a trader of its was killed on one.";
        }
        final VillagerTraderPlanner.Plan plan = this.planner.plan(home, capture, morningOnly, this.hosts());
        if (plan.refusal() != null) {
            return plan.refusal();
        }
        return this.begin(trader, plan, currentTick, standIn);
    }

    /** Starts the loading of a decided trip, or says why it could not be kept. */
    private String begin(final VillagerResidentView trader, final VillagerTraderPlanner.Plan plan, final long currentTick, final boolean standIn) {
        final String home = trader.villageKey();
        final String name = trader.resident().identityName();
        final Optional<String> host = Optional.of(plan.chosen().host());
        final double distance = plan.chosen().distanceBlocks();
        final List<VillagerVillageFeatureCatalog.Feature> chests = this.catalog.features(home, VillagerVillageFeatureKind.STORAGE);
        final Map<ItemKey, Integer> surplus = plan.load();
        final Map<ItemKey, Integer> wanted = plan.wanted();
        final VillagerTraderTrip trip = new VillagerTraderTrip(VillagerVisitId.random(), trader.actorId(), trader.resident().identityId(), name, home,
            host.orElseThrow(), currentTick, standIn);
        trip.wanted.putAll(wanted);
        trip.distance = distance;
        trip.before = this.carried(trader.actorId());
        for (Map.Entry<ItemKey, Integer> take : surplus.entrySet()) {
            int left = take.getValue();
            for (VillagerVillageFeatureCatalog.Feature chest : chests) {
                final int there = Math.min(left, this.contents.contents(trader.world(), chest.x(), chest.y(), chest.z()).getOrDefault(take.getKey(), 0));
                if (there > 0) {
                    if (this.store.persistent()) {
                        trip.exactLoading.add(new VillagerTraderTripStore.LoadStep(UUID.randomUUID(), chest.worldId(),
                            new ai.epic.core.api.world.BlockCoordinate(chest.x(), chest.y(), chest.z()), take.getKey(), there));
                    } else {
                        trip.queue.add(new VillagerTraderTrip.Step(chest, take.getKey(), there));
                    }
                    left -= there;
                }
            }
        }
        if (!trip.exactLoading.isEmpty() && !this.save(trip)) {
            return "No trader sent: the original source withdrawals could not be stored.";
        }
        this.trips.put(trip.identityId, trip);
        this.hold(trip, currentTick);
        try {
            this.store.day(trip.identityId, day(trader));
        } catch (IOException failure) {
            this.logger.warning("Trader " + name + "'s departure day was not kept (" + failure.getMessage() + ").");
        }
        if (trip.exactLoading.isEmpty()) this.save(trip);
        final String what = "Trader " + name + " of " + this.labels.apply(home) + " sets out for " + this.labels.apply(trip.host) + " ("
            + (int) distance + " blocks): takes " + VillagerTraderPlanner.shown(plan.chosen().forWishes()) + " for its residents' wishes and " + VillagerTraderPlanner.shown(plan.extra())
            + " as surplus" + plan.overCapClause() + ", looks for " + VillagerTraderPlanner.shown(wanted)
            + (standIn ? "; an operator sent it as a stand-in" : "") + ".";
        if (standIn) {
            this.logger.warning(what);
        } else {
            this.logger.info(what);
        }
        return what;
    }

    /**
     * Says where a village's trader would go now and what for, for an operator before a trip
     * ({@code /epicaivillagers trader plan}); nothing is sent.
     *
     * @param villageKey the trader's village
     * @param capture the latest capture
     * @return one line ({@link VillagerTraderPlanner#prospect})
     */
    public String prospect(final String villageKey, final VillagerResidentCapture capture) {
        return this.planner.prospect(villageKey, capture, this.hosts());
    }

    /** @return villages a trader is in or on its way to */
    private Set<String> hosts() {
        final Set<String> taken = new HashSet<>();
        this.trips.values().forEach(trip -> taken.add(trip.host));
        return taken;
    }

    private void advance(
        final VillagerTraderTrip trip, final long currentTick, final VillagerResidentCapture capture, final Set<ActorId> reflexing, final Set<ActorId> trading
    ) {
        if (!this.identities.apply(trip.actorId).map(trip.identityId::equals).orElse(false)) {
            // The actor is no longer this character: it died and was replaced, or its row was removed.
            this.left(trip);
            this.end(trip, "died", currentTick);
            return;
        }
        final VillagerResidentView view = capture.byActor(trip.actorId).orElse(null);
        if (trip.distance <= 0.0D && capture.villages().containsKey(trip.home) && capture.villages().containsKey(trip.host)) {
            // A trip taken up after a restart learns its distance again from the two villages.
            final Location home = capture.villages().get(trip.home).center();
            final Location host = capture.villages().get(trip.host).center();
            trip.distance = Math.hypot(host.getX() - home.getX(), host.getZ() - home.getZ());
        }
        if (view != null) {
            if (trip.unnamed) {
                trip.name = view.resident().identityName();
                trip.unnamed = false;
            }
            this.hold(trip, currentTick);
        }
        switch (trip.phase) {
            case LOADING -> {
                if (!reflexing.contains(trip.actorId)) {
                    this.load(trip, view, currentTick, capture);
                }
            }
            case OUTBOUND -> this.outbound(trip, view, currentTick, capture, reflexing);
            case DELIVERING -> this.delivering(trip, view, currentTick, capture, reflexing);
            case VISITING -> this.visiting(trip, view, currentTick, capture, reflexing, trading);
            case RETURNING -> this.returning(trip, view, currentTick, capture);
            case UNLOADING -> this.unload(trip, view, currentTick, reflexing);
            default -> { }
        }
    }

    /** Keeps the trader under Villagers' own hold unless another plugin or another Villagers hold has it. */
    private void hold(final VillagerTraderTrip trip, final long currentTick) {
        final Optional<VillagerEngagementStatus> held = this.engagements.activeFor(trip.actorId);
        if (held.isEmpty() || held.orElseThrow().holder().equals(VillagerOwnership.PLUGIN_KEY) && held.orElseThrow().reasonCode().equals(REASON)) {
            this.engagements.engage(new VillagerEngagementRequest(
                VillagerOwnership.PLUGIN_KEY, trip.actorId, REASON, HOLD_TICKS, Optional.empty()), currentTick);
        }
    }

    private void load(final VillagerTraderTrip trip, final VillagerResidentView view, final long currentTick, final VillagerResidentCapture capture) {
        // Adopting a finished withdrawal can set a new delay in this tick. Let it expire before
        // asking Core to save the trader and its goods for the simulated road.
        if (!this.loads.transferred(trip, currentTick, true) || view == null || currentTick < trip.chestRetryTick) {
            return;
        }
        if (!trip.exactLoading.isEmpty()) {
            this.loadExact(trip, view, currentTick);
            return;
        }
        final VillagerTraderTrip.Step next = trip.queue.poll();
        if (next != null) {
            this.loads.transfer(trip, view, next, ContainerTransferDirection.WITHDRAW, currentTick);
            return;
        }
        if (trip.carried.isEmpty() && currentTick < trip.startedTick + SETTLE_TICKS) {
            // With nothing to load it would take the road in the tick it was sent, still moving from its last walk: Core
            // refuses a departure whose body changed while it was saved (live 2026-11-11: simulation_departure_changed).
            return;
        }
        final long dayTime = Math.floorMod(view.world().getTime(), 24_000L);
        if (trip.relief && trip.carried.isEmpty()) {
            this.logger.info("Trader " + trip.name + " stays home: it could take nothing of its relief out of the chests.");
            trip.outcome = "abandoned_nothing_loaded";
            this.loads.unloading(trip, currentTick);
            return;
        }
        if (!trip.relief && !VillagerTraderRule.longRoad(trip.distance) && VillagerTraderRule.tooLateForTheRoad(dayTime, trip.distance)) {
            this.logger.info("Trader " + trip.name + " stays home: loading took too long to be back before dusk.");
            trip.outcome = "abandoned_too_late";
            this.loads.unloading(trip, currentTick);
            return;
        }
        this.road.take(trip, VillagerTraderTrip.Phase.OUTBOUND, this.road.target(trip.host, view.world().getUID(), capture, trip.refusedTargets), currentTick);
    }

    /** Adopts only Core's original terminal evidence before advancing the durable queue. */
    private void loadExact(final VillagerTraderTrip trip, final VillagerResidentView view, final long tick) {
        if (trip.exactLoadReview) return;
        final var step = trip.exactLoading.getFirst();
        final var read = this.withdrawals.read(trip.actorId, step, view.world(), tick);
        if (read.review()) {
            trip.exactLoadReview = true;
            this.logger.warning("Trader " + trip.name + " waits for review of original withdrawal " + step.id());
            return;
        }
        if (read.moved().isEmpty()) return;

        final int amount = read.moved().getAsInt();
        final Integer previous = trip.carried.get(step.item());
        if (amount > 0) trip.carried.merge(step.item(), amount, Integer::sum);
        trip.exactLoading.removeFirst();
        if (!this.save(trip)) {
            trip.exactLoading.addFirst(step);
            if (previous == null) trip.carried.remove(step.item());
            else trip.carried.put(step.item(), previous);
            trip.chestRetryTick = tick + CHEST_RETRY_TICKS;
            return;
        }
        this.withdrawals.forget(step.id());
        trip.chestRetryTick = tick + SETTLE_TICKS;
    }

    private void outbound(
        final VillagerTraderTrip trip, final VillagerResidentView view, final long currentTick, final VillagerResidentCapture capture,
        final Set<ActorId> reflexing
    ) {
        final VillagerTraderRoad.State road = this.road.followed(trip, view, this.nearHost(trip, view, capture), currentTick);
        if (road == VillagerTraderRoad.State.ARRIVED) {
            if (view == null) {
                return;
            }
            trip.transit = null;
            this.road.missing(trip, "arrives in " + this.labels.apply(trip.host));
            if (trip.relief) {
                trip.phase = VillagerTraderTrip.Phase.DELIVERING;
                trip.deliverAgain = true;
                trip.arrivedTick = currentTick;
                this.save(trip);
                VillagerActivityLogger.plain(this.logger).info("Trader " + trip.name + " of " + this.labels.apply(trip.home) + " arrives in "
                    + this.labels.apply(trip.host) + (trip.place == null ? "" : " " + trip.place) + " with relief, after "
                    + (currentTick - trip.roadTick) + " ticks on the road.");
                this.visited.accept(trip.visit(), true);
                return;
            }
            trip.phase = VillagerTraderTrip.Phase.VISITING;
            trip.arrivedTick = currentTick;
            // A long road's stay is not bound to the day: it stays its time and leaves at the hour that brings it home by day.
            trip.stayUntilTick = currentTick + (VillagerTraderRule.longRoad(trip.distance) ? VillagerTraderRule.STAY_TICKS
                : VillagerTraderRule.stayTicks(Math.floorMod(view.world().getTime(), 24_000L), trip.distance));
            this.save(trip);
            this.logger.info("Trader " + trip.name + " of " + this.labels.apply(trip.home) + " arrives in " + this.labels.apply(trip.host)
                + (trip.place == null ? "" : " " + trip.place) + " and stays " + (trip.stayUntilTick - currentTick) + " ticks.");
            this.visited.accept(trip.visit(), true);
            return;
        }
        final boolean failed = road == VillagerTraderRoad.State.FAILED;
        if (failed && this.shutIn(trip, view, capture, currentTick)) {
            return;
        }
        if (!trip.relief && !VillagerTraderRule.longRoad(trip.distance) && trip.shutIn != null && view != null && this.nearHome(trip, view, capture)
            && VillagerTraderRule.tooLateForTheRoad(Math.floorMod(view.world().getTime(), 24_000L), trip.distance)) {
            // Shut in at home until the day is too far gone: the trip is given up and its load goes back.
            this.logger.info("Trader " + trip.name + " stays home: it could not leave in time to be back before dusk.");
            trip.outcome = "abandoned_too_late";
            trip.shutIn = null;
            trip.transit = null;
            this.loads.unloading(trip, currentTick);
            return;
        }
        if (view != null && reflexing.contains(trip.actorId)) {
            // Seen by a player on the road, real there, and now fleeing: it gives the trip up.
            if (trip.transit != null && !failed) {
                this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, trip.actorId, trip.transit);
            }
            this.homeward(trip, "abandoned_danger", capture, view, currentTick);
        } else if (trip.transit == null || failed) {
            if (currentTick < trip.retryTick) {
                return;
            }
            if (trip.roads >= ROAD_ATTEMPTS && this.nearHome(trip, view, capture)) {
                // It never left: no road home is asked, it puts its load back.
                trip.outcome = "abandoned_road";
                this.logger.info("Trader " + trip.name + " gives the trip up at home: abandoned_road.");
                trip.transit = null;
                this.loads.unloading(trip, currentTick);
            } else if (trip.roads >= ROAD_ATTEMPTS) {
                this.homeward(trip, "abandoned_road", capture, view, currentTick);
            } else if (view != null) {
                this.road.take(trip, VillagerTraderTrip.Phase.OUTBOUND, this.road.target(trip.host, view.world().getUID(), capture, trip.refusedTargets), currentTick);
            }
        }
    }

    private void visiting(
        final VillagerTraderTrip trip, final VillagerResidentView view, final long currentTick, final VillagerResidentCapture capture,
        final Set<ActorId> reflexing, final Set<ActorId> trading
    ) {
        if (view == null) {
            return;
        }
        if (reflexing.contains(trip.actorId)) {
            this.left(trip);
            this.homeward(trip, "abandoned_danger", capture, view, currentTick);
            return;
        }
        final long dayTime = Math.floorMod(view.world().getTime(), 24_000L);
        final boolean talked = this.engagements.activeFor(trip.actorId)
            .filter(held -> !held.holder().equals(VillagerOwnership.PLUGIN_KEY)).isPresent();
        if (trading.contains(trip.actorId) || talked) {
            // In a deal or a talk: it stays until that ends, whatever the hour.
            return;
        }
        if (trip.relief || VillagerTraderRule.longRoad(trip.distance)) {
            // Relief, and a trade trip to a village beyond the usual reach, are not bound to one day: each leaves once it
            // has stayed and the road would bring it home by day.
            if (currentTick < trip.stayUntilTick || !VillagerReliefRule.leavesNow(dayTime, trip.distance, 0L)) {
                return;
            }
            this.left(trip);
            this.homeward(trip, null, capture, view, currentTick);
            return;
        }
        // It goes once its stay is over, and at once when dusk catches it there: the road has no body unless a player
        // watches, and a night by a foreign chest is worse than coming home after dark (Minds, 2026-11-11). Live that
        // day a stay that ended exactly at the last moment to be home by dusk was always one pass too late, and the
        // trader stood out the night.
        final boolean dusk = dayTime >= VillagerTraderRule.DUSK_TICK;
        if (!dusk && currentTick < trip.stayUntilTick && dayTime < VillagerTraderRule.leaveHostBy(trip.distance)) {
            return;
        }
        if (dusk) {
            this.logger.info("Trader " + trip.name + " leaves " + this.labels.apply(trip.host) + " at once: dusk caught it there.");
        }
        this.left(trip);
        this.homeward(trip, null, capture, view, currentTick);
    }

    /**
     * Puts a relief trader's load into its host's storage chest nearest it, one chest trip a kind: everything it
     * holds beyond what it carried of its own before the trip. What a chest trip does not take it keeps and brings
     * home. Then it is the host's visitor for {@link VillagerTraderRule#MIN_STAY_TICKS} at least.
     */
    private void delivering(
        final VillagerTraderTrip trip, final VillagerResidentView view, final long currentTick, final VillagerResidentCapture capture,
        final Set<ActorId> reflexing
    ) {
        if (view == null) {
            return;
        }
        if (reflexing.contains(trip.actorId)) {
            this.left(trip);
            this.homeward(trip, "abandoned_danger", capture, view, currentTick);
            return;
        }
        if (!this.loads.transferred(trip, currentTick, false)) {
            return;
        }
        if (trip.deliverAgain || trip.unloadAgain) {
            trip.deliverAgain = false;
            trip.unloadAgain = false;
            trip.queue.clear();
            final Map<ItemKey, Integer> carried = this.carried(trip.actorId);
            final Map<ItemKey, Integer> own = trip.before == null ? Map.of() : trip.before;
            this.catalog.features(trip.host, VillagerVillageFeatureKind.STORAGE).stream()
                .filter(chest -> chest.worldId().equals(view.world().getUID()))
                .min(java.util.Comparator.comparingDouble(chest -> chest.target().distanceSquared(view.position())))
                .ifPresent(chest -> carried.entrySet().stream().sorted(java.util.Comparator.comparing(entry -> entry.getKey().value()))
                    .forEach(entry -> {
                        final int given = entry.getValue() - own.getOrDefault(entry.getKey(), 0);
                        if (given > 0) {
                            trip.queue.add(new VillagerTraderTrip.Step(chest, entry.getKey(), given));
                        }
                    }));
        }
        final VillagerTraderTrip.Step next = trip.queue.poll();
        if (next != null) {
            this.loads.transfer(trip, view, next, ContainerTransferDirection.DEPOSIT, currentTick);
            return;
        }
        final Map<ItemKey, Integer> kept = this.loads.villageGoods(trip);
        VillagerActivityLogger.plain(this.logger).info("Trader " + trip.name + " has put its relief into " + this.labels.apply(trip.host) + "'s chest"
            + (kept.isEmpty() ? "" : ", but for " + shown(kept) + ", which no chest there took and it carries home") + ".");
        trip.phase = VillagerTraderTrip.Phase.VISITING;
        trip.stayUntilTick = currentTick + VillagerTraderRule.MIN_STAY_TICKS;
        this.save(trip);
    }

    /**
     * Declares a trader lost on the road (Minds, 2026-11-13): one on the road without a body of whom Core has
     * answered, for {@link #LOST_AFTER_AWAKE_TICKS} of awake time since the last start without a break, that it knows
     * neither the actor nor the road's request. Its trip ends {@code lost_on_the_road}, its village may send a trader
     * again, and {@code lost} has the same character put back at its own bed, carrying nothing: the loss is in the
     * software, nothing in the world killed it. A trader Core has merely not
     * finished restoring is known again before the time is out, which starts the count over; while the villages
     * rest nothing is counted. Nothing else ends a trip that waits on Core.
     *
     * @return whether the trip was ended
     */
    private boolean lostOnTheRoad(final VillagerTraderTrip trip, final long awakeTicks, final long currentTick) {
        final boolean onTheRoad = trip.phase == VillagerTraderTrip.Phase.OUTBOUND || trip.phase == VillagerTraderTrip.Phase.RETURNING;
        final boolean unknown = onTheRoad && this.coreKnows != null && !this.coreKnows.test(trip.actorId)
            && (trip.transit == null || this.navigation.status(trip.transit).value()
                .filter(status -> VillagerTraderRoad.corresponds(status, trip.actorId, trip.transit)).isEmpty());
        if (!unknown) {
            trip.unknownTicks = 0L;
            return false;
        }
        trip.unknownTicks += awakeTicks;
        if (trip.unknownTicks < LOST_AFTER_AWAKE_TICKS) {
            return false;
        }
        VillagerActivityLogger.plain(this.logger).warning("Trader " + trip.name + " of " + this.labels.apply(trip.home) + " is lost on the road to "
            + this.labels.apply(trip.phase == VillagerTraderTrip.Phase.OUTBOUND ? trip.host : trip.home) + ": for "
            + LOST_AFTER_AWAKE_TICKS / 1_200L + " minutes Core has known neither its actor nor its road. Its trip ends, its load is lost, and it is back at its bed.");
        this.left(trip);
        this.end(trip, "lost_on_the_road", currentTick);
        this.lost.accept(trip.actorId);
        return true;
    }

    /**
     * Turns on the end of a trip whose trader Core no longer knows; without it such a trip waits for ever.
     *
     * @param coreKnows whether Core lists an actor
     * @param lost has a lost trader put back at its bed as the same character
     */
    public void lostTraders(final java.util.function.Predicate<ActorId> coreKnows, final java.util.function.Consumer<ActorId> lost) {
        this.coreKnows = Objects.requireNonNull(coreKnows, "coreKnows");
        this.lost = Objects.requireNonNull(lost, "lost");
    }

    /** What the host knows of each village for relief, and each trader's nature. */
    public interface Relief {
        /** @return the village's counts as of now */
        VillagerReliefRule.Village village(String villageKey, VillagerResidentCapture capture);

        /** @return a character's generosity, 0 to 1 */
        double generosity(UUID identityId);
    }

    /**
     * Turns relief by trader on ("Let traders reach it"); without it no relief trip starts.
     *
     * @param relief the villages' counts and the traders' natures
     */
    public void relief(final Relief relief) {
        this.reliefTrips.relief(relief);
    }

    private void returning(final VillagerTraderTrip trip, final VillagerResidentView view, final long currentTick, final VillagerResidentCapture capture) {
        final VillagerTraderRoad.State road = this.road.followed(trip, view, this.nearHome(trip, view, capture), currentTick);
        if (road == VillagerTraderRoad.State.ARRIVED) {
            if (view != null) {
                trip.transit = null;
                this.road.missing(trip, "is back in " + this.labels.apply(trip.home));
                this.logger.info("Trader " + trip.name + " is back in " + this.labels.apply(trip.home) + ".");
                this.loads.unloading(trip, currentTick);
            }
            return;
        }
        final boolean failed = road == VillagerTraderRoad.State.FAILED;
        if (failed && this.shutIn(trip, view, capture, currentTick)) {
            return;
        }
        if ((trip.transit == null || failed) && currentTick >= trip.retryTick && view != null) {
            if (this.nearHome(trip, view, capture)) {
                trip.shutIn = null;
                // Its body is in its own village (a road given up before it left, or ended there): no road is needed.
                trip.transit = null;
                this.logger.info("Trader " + trip.name + " is in " + this.labels.apply(trip.home) + " already and takes no road home.");
                this.loads.unloading(trip, currentTick);
                return;
            }
            // A road Core ended leaves the body where it stopped, or brings it back there: from there it goes on home.
            this.road.take(trip, VillagerTraderTrip.Phase.RETURNING, this.road.target(trip.home, view.world().getUID(), capture, trip.refusedTargets), currentTick);
            if (trip.roads > ROAD_HOME_ATTEMPTS) {
                // Away from home it cannot simply stop, so the road is still asked, but seldom, and the log says so once.
                if (trip.roads == ROAD_HOME_ATTEMPTS + 1) {
                    this.logger.warning("Trader " + trip.name + "'s road home was asked " + ROAD_HOME_ATTEMPTS + " times in vain; from now on it is asked every "
                        + SLOW_RETRY_TICKS / 20L + " seconds.");
                }
                trip.retryTick = currentTick + SLOW_RETRY_TICKS;
            }
        }
    }

    /**
     * Has a trader whose road could not begin on foot wait where it is ("I don't want a villager or
     * trader who has been trapped by a player to just teleport away"): Core's failure with {@link #NO_WAY_OUT} is no
     * passing fault, so it counts toward no limit and ends no trip. The trip stays open in its phase, the road is
     * asked again after {@link #SLOW_RETRY_TICKS} without a line, twice as long after each further failure while the body
     * stands where it stood, at most {@link #SHUT_IN_MAX_RETRY_TICKS}, and one warning says when the waiting begins. One
     * shut in away from home is the host's visitor again meanwhile ({@link VillagerTraderTrip#inHost}): it may trade with whoever
     * reaches it, and stays the night if it must.
     *
     * @return whether the road's failure was this one, and is dealt with
     */
    private boolean shutIn(final VillagerTraderTrip trip, final VillagerResidentView view, final VillagerResidentCapture capture, final long currentTick) {
        if (!trip.noWayOut) {
            return false;
        }
        trip.noWayOut = false;
        trip.transit = null;
        trip.roads = 0;
        // Standing where it stood at the last failure, it waits twice as long each time, at most ten minutes; one that
        // moved, or is newly shut in, is asked again after a minute.
        final boolean moved = view == null || view.position() == null || trip.shutInAt == null
            || !trip.shutInAt.getWorld().equals(view.position().getWorld()) || trip.shutInAt.distanceSquared(view.position()) > 1.0D;
        trip.shutInTries = moved ? 0 : trip.shutInTries + 1;
        trip.shutInAt = view == null || view.position() == null ? null : view.position().clone();
        trip.retryTick = currentTick + Math.min(SHUT_IN_MAX_RETRY_TICKS, SLOW_RETRY_TICKS << Math.min(trip.shutInTries, 8));
        if (trip.shutIn == null) {
            final boolean home = view == null || this.nearHome(trip, view, capture);
            trip.shutIn = this.labels.apply(home ? trip.home : trip.host);
            this.logger.warning("Trader " + trip.name + " cannot leave " + trip.shutIn + ": no way out on foot. It waits where it is and is asked again after "
                + SLOW_RETRY_TICKS / 20L + " seconds, then twice as long each time while it stands there, at most every "
                + SHUT_IN_MAX_RETRY_TICKS / 1_200L + " minutes.");
            if (!home && trip.phase == VillagerTraderTrip.Phase.RETURNING && !trip.guest) {
                trip.guest = true;
                this.visited.accept(trip.visit(), true);
            }
        }
        return true;
    }

    /** Ends a trader's waiting once Core has taken its road: it is free, and a guest of the host has now left it. */
    private void free(final VillagerTraderTrip trip) {
        if (trip.shutIn == null) {
            return;
        }
        this.logger.info("Trader " + trip.name + " is free again and leaves " + trip.shutIn + ".");
        trip.shutIn = null;
        trip.shutInTries = 0;
        trip.shutInAt = null;
        if (trip.guest) {
            trip.guest = false;
            this.visited.accept(trip.visit(), false);
        }
    }

    /** @return whether a trader's body stands in its own village: near its middle and nearer to it than to the host */
    private boolean nearHome(final VillagerTraderTrip trip, final VillagerResidentView view, final VillagerResidentCapture capture) {
        final VillagerResidentCapture.Village home = capture.villages().get(trip.home);
        final VillagerResidentCapture.Village host = capture.villages().get(trip.host);
        if (view == null || view.position() == null || home == null) {
            return false;
        }
        final double toHome = Math.hypot(view.position().getX() - home.center().getX(), view.position().getZ() - home.center().getZ());
        return toHome <= HOME_BLOCKS && (host == null
            || toHome < Math.hypot(view.position().getX() - host.center().getX(), view.position().getZ() - host.center().getZ()));
    }

    /** Whether a trader's body stands in its host village: within {@link #HOME_BLOCKS} of its middle and nearer it than home's. */
    private boolean nearHost(final VillagerTraderTrip trip, final VillagerResidentView view, final VillagerResidentCapture capture) {
        final VillagerResidentCapture.Village home = capture.villages().get(trip.home);
        final VillagerResidentCapture.Village host = capture.villages().get(trip.host);
        if (view == null || view.position() == null || host == null) {
            return false;
        }
        final double toHost = Math.hypot(view.position().getX() - host.center().getX(), view.position().getZ() - host.center().getZ());
        return toHost <= HOME_BLOCKS && (home == null
            || toHost < Math.hypot(view.position().getX() - home.center().getX(), view.position().getZ() - home.center().getZ()));
    }

    /**
     * Puts the trip's goods into the home chest. A trader fleeing or fighting ({@code reflexing}) asks for no chest
     * trip until the threat is gone, and a deposit that ended without its goods is asked again with whatever it
     * still holds, {@link #UNLOAD_ATTEMPTS} times, before the trip ends with them on it and a warning (live
     * 2026-11-11 on the test server: a trader home after dusk was chased from its chest and its trip never ended).
     */
    private void unload(final VillagerTraderTrip trip, final VillagerResidentView view, final long currentTick, final Set<ActorId> reflexing) {
        if (!this.loads.transferred(trip, currentTick, false) || view == null || reflexing.contains(trip.actorId)) {
            return;
        }
        if (trip.unloadAgain) {
            trip.unloadAgain = false;
            this.loads.unloading(trip, currentTick);
        }
        final VillagerTraderTrip.Step next = trip.queue.poll();
        if (next != null) {
            this.loads.transfer(trip, view, next, ContainerTransferDirection.DEPOSIT, currentTick);
            return;
        }
        final Map<ItemKey, Integer> kept = this.loads.villageGoods(trip);
        if (!kept.isEmpty()) {
            this.logger.warning("Trader " + trip.name + " keeps " + shown(kept) + " of its village's goods: they could not be put into the chest.");
        }
        this.end(trip, trip.outcome == null ? "returned" : trip.outcome, currentTick);
    }

    /** Turns a trader for home, the road first; the outcome is kept for the trip's end. */
    private void homeward(
        final VillagerTraderTrip trip, final String outcome, final VillagerResidentCapture capture, final VillagerResidentView view, final long currentTick
    ) {
        if (outcome != null && trip.outcome == null) {
            trip.outcome = outcome;
            this.logger.info("Trader " + trip.name + " turns for home: " + outcome + ".");
        }
        trip.phase = VillagerTraderTrip.Phase.RETURNING;
        trip.transit = null;
        trip.roads = 0;
        trip.retryTick = currentTick;
        this.save(trip);
        if (view != null) {
            this.road.take(trip, VillagerTraderTrip.Phase.RETURNING, this.road.target(trip.home, view.world().getUID(), capture, trip.refusedTargets), currentTick);
        }
    }

    private void left(final VillagerTraderTrip trip) {
        if (trip.phase == VillagerTraderTrip.Phase.VISITING || trip.phase == VillagerTraderTrip.Phase.DELIVERING) {
            this.logger.info("Trader " + trip.name + " leaves " + this.labels.apply(trip.host)
                + (trip.relief ? " for home, its relief " + (trip.phase == VillagerTraderTrip.Phase.VISITING ? "delivered" : "still on it")
                    : " carrying " + this.goods(trip)) + ".");
            this.visited.accept(trip.visit(), false);
        }
    }

    /** Goods for a line an operator reads: {@code {minecraft:oak_log=64}}, by item key. */
    private static String shown(final Map<ItemKey, Integer> goods) {
        return VillagerTraderPlanner.shown(goods);
    }

    /**
     * A trip's goods for the operator's list and the line logged when it leaves its host, which so
     * agree: of what it loaded and looks for, what it holds now beyond what it carried of its own
     * before the trip (live 2026-11-11: the list read 64 logs and the line 66, two of them its own).
     * A trader with no body, on a simulated road, shows what it loaded.
     */
    private String goods(final VillagerTraderTrip trip) {
        final Optional<Map<ItemKey, Integer>> held = this.inventory.snapshot(trip.actorId).value().map(InventorySnapshot::aggregateCounts);
        if (held.isEmpty()) {
            return shown(trip.carried);
        }
        final Map<ItemKey, Integer> own = trip.before == null ? Map.of() : trip.before;
        final Map<ItemKey, Integer> goods = new HashMap<>();
        final java.util.stream.Stream<ItemKey> foods = trip.wanted.keySet().stream().anyMatch(VillagerNeedsPolicy.FOODS::contains)
            ? VillagerNeedsPolicy.FOODS.stream() : java.util.stream.Stream.empty();
        java.util.stream.Stream.concat(foods, java.util.stream.Stream.concat(trip.wanted.keySet().stream(), trip.carried.keySet().stream())).forEach(item -> goods.put(item,
            Math.max(0, held.orElseThrow().getOrDefault(item, 0) - own.getOrDefault(item, 0))));
        // A wanted kind shows once it holds some; a loaded kind shows though all of it is sold.
        goods.entrySet().removeIf(entry -> entry.getValue() == 0 && !trip.carried.containsKey(entry.getKey()));
        return shown(goods);
    }

    private Map<ItemKey, Integer> carried(final ActorId actorId) {
        return this.inventory.snapshot(actorId).value().map(InventorySnapshot::aggregateCounts).orElse(Map.of());
    }

    private void end(final VillagerTraderTrip trip, final String outcome, final long currentTick) {
        this.trips.remove(trip.identityId);
        trip.exactLoading.forEach(step -> this.withdrawals.forget(step.id()));
        this.road.keepReading(trip, true);
        if (trip.transfer != null) {
            this.outcomes.forget(trip.transfer);
        }
        this.engagements.activeFor(trip.actorId)
            .filter(held -> held.holder().equals(VillagerOwnership.PLUGIN_KEY) && held.reasonCode().equals(REASON))
            .ifPresent(held -> this.engagements.end(held.engagementId(), VillagerEngagementState.RELEASED));
        trip.phase = VillagerTraderTrip.Phase.ENDED;
        trip.outcome = outcome;
        trip.endedTick = currentTick;
        this.last.put(trip.identityId, trip.visit());
        try {
            this.store.end(trip.identityId);
        } catch (IOException failure) {
            this.logger.warning("Trader " + trip.name + "'s ended trip was not cleared from the store (" + failure.getMessage() + ").");
        }
        this.logger.info("Trader " + trip.name + "'s trip to " + this.labels.apply(trip.host) + " ended: " + outcome + ".");
    }

    private boolean save(final VillagerTraderTrip trip) {
        this.road.keepReading(trip, false);
        final Map<String, Integer> carried = new LinkedHashMap<>();
        trip.carried.forEach((item, amount) -> carried.put(item.value(), amount));
        final Map<String, Integer> wanted = new LinkedHashMap<>();
        trip.wanted.forEach((item, amount) -> wanted.put(item.value(), amount));
        try {
            this.store.save(new VillagerTraderTripStore.Row(
                trip.identityId, trip.visitId.value(), trip.actorId.value(), trip.home, trip.host, trip.phase.name(),
                Optional.ofNullable(trip.transit).map(NavigationRequestId::value), carried, wanted,
                trip.standIn, Optional.ofNullable(trip.before).map(held -> {
                    final Map<String, Integer> own = new LinkedHashMap<>();
                    held.forEach((item, amount) -> own.put(item.value(), amount));
                    return own;
                }), trip.relief, List.copyOf(trip.exactLoading)
            ));
            return true;
        } catch (IOException failure) {
            this.logger.warning("Trader " + trip.name + "'s trip update was not stored (" + failure.getMessage() + ").");
            return false;
        }
    }

    /**
     * A trader's day for {@link VillagerTraderRule#DAYS_BETWEEN_TRIPS}: the world's game time in days, which
     * {@code /time set} does not move back (Minds, 2026-11-13; it was the full time, which a scenario's {@code /time set}
     * rewound, so every trader was free again). A day stored before the change counts as long past.
     */
    private static long day(final VillagerResidentView view) {
        return view.world().getGameTime() / 24_000L;
    }
}
