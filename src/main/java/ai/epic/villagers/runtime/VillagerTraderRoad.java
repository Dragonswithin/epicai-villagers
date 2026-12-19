package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.navigation.ArrivalEnvelope;
import ai.epic.core.api.navigation.GroundGait;
import ai.epic.core.api.navigation.NavigationMode;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.navigation.NavigationState;
import ai.epic.core.api.navigation.NavigationStatus;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.logging.Logger;
import org.bukkit.Location;

/**
 * A travelling trader's road between villages, for {@link VillagerTravellingTraders}, which decides when a road is
 * taken and what its end means for the trip.
 *
 * <p>{@link #take} asks Core for one simulated-transit walk to a target (real where a player sees it, simulated
 * where none does; the maintainer, 2026-11-11) and notes on the {@link VillagerTraderTrip} the request, its target and what the
 * trader carried while it still had a body. {@link #target} names where in a village a trader is sent: its meeting
 * well, else the standable place nearest its middle, else the middle, passing over places Core could not set it
 * down at. {@link #followed} reads how the road stands from Core's status: a status Core does not give is not a
 * failure, except that a request Core no longer has while the trader has a body is settled from where it stands, a body shut in ({@link VillagerTravellingTraders#NO_WAY_OUT}) is marked on the trip, and a target with no
 * safe place to stand is refused for the rest of the trip; a cancel is believed only at the read after it, and a road
 * of the same leg Core still has under way is taken up again rather than asked twice. {@link #missing} warns when a road ends with less carried
 * than it began with. {@link #keepReading} keeps what a trader carried as it took the road on disk while it is on
 * the road ({@link #readings}, {@code trader-road-inventories.yml}), since Core reads no inventory of a body on a
 * simulated road and a park after a restart needs it ({@link #reading}).</p>
 *
 * <p>It keeps no trips: all state is on the trip passed in, apart from the kind of place the last {@link #target}
 * named, which {@link #take} copies to the trip for the arrival line, and the kept road readings. It stores a trip through {@code save} and
 * tells the owner a shut-in trader is free through {@code free}. Server-thread only.</p>
 */
final class VillagerTraderRoad {
    static final ArrivalEnvelope ARRIVAL = new ArrivalEnvelope(3.0D, 2.0D, true);
    /** How old a road must be before a request Core no longer has, of a trader with a body, is settled from where it stands. */
    static final long SETTLE_AFTER_TICKS = 1_200L;

    private final NavigationService navigation;
    private final InventoryService inventory;
    private final VillagerVillageFeatureCatalog catalog;
    private final Function<String, String> labels;
    private final Logger logger;
    private final Consumer<VillagerTraderTrip> save;
    private final Consumer<VillagerTraderTrip> free;
    /** The kind of place the last {@link #target} named, for the arrival line. */
    private String placed;
    /** What each trader carried when it last took the road, kept for a park; in memory unless {@link #readings} names a file. */
    private ai.epic.villagers.population.VillagerParkedInventories readings =
        ai.epic.villagers.population.VillagerParkedInventories.inMemory();
    /** The reading last written for each trader, so an unchanged one is not written again. */
    private final java.util.Map<java.util.UUID, InventorySnapshot> written = new java.util.HashMap<>();

    /**
     * Creates the road.
     *
     * @param navigation Core navigation
     * @param inventory Core inventory, for what a trader carries as it takes and ends a road
     * @param catalog villages' wells, workstations and chests
     * @param labels a village's name beside its key, for log lines
     * @param logger where roads are logged
     * @param save stores a trip whose road was asked
     * @param free ends a trader's being shut in, once its road runs
     */
    VillagerTraderRoad(
        final NavigationService navigation,
        final InventoryService inventory,
        final VillagerVillageFeatureCatalog catalog,
        final Function<String, String> labels,
        final Logger logger,
        final Consumer<VillagerTraderTrip> save,
        final Consumer<VillagerTraderTrip> free
    ) {
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.labels = Objects.requireNonNull(labels, "labels");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.save = Objects.requireNonNull(save, "save");
        this.free = Objects.requireNonNull(free, "free");
    }

    /**
     * Asks Core for the road to a target; a refusal is tried again later. A road of the same leg that Core still
     * reads as under way for this trader is taken up again instead, and no second road is asked (live 2026-11-13:
     * Core's status of Benedict's simulated road read CANCELLED for a tick as its opening walk was stopped on
     * purpose, while the trip went on).
     */
    void take(final VillagerTraderTrip trip, final VillagerTraderTrip.Phase phase, final Optional<WorldPosition> target, final long currentTick) {
        if (trip.transit != null && trip.phase == phase) {
            final Optional<NavigationStatus> earlier = this.navigation.status(trip.transit).value()
                .filter(status -> corresponds(status, trip.actorId, trip.transit) && !ended(status.state()));
            if (earlier.isPresent()) {
                trip.retryTick = currentTick + VillagerTravellingTraders.RETRY_TICKS;
                trip.cancelSeen = null;
                this.logger.info("Core still has trader " + trip.name + "'s road request " + trip.transit.value() + " under way ("
                    + earlier.orElseThrow().state() + "); it is taken up again and no second road is asked.");
                this.save.accept(trip);
                return;
            }
        }
        trip.phase = phase;
        trip.roads++;
        trip.roadTick = currentTick;
        trip.restoredRoad = false;
        trip.retryTick = currentTick + VillagerTravellingTraders.RETRY_TICKS;
        if (target.isEmpty()) {
            this.logger.info("Trader " + trip.name + " has no road yet: the other village is not observed now.");
            return;
        }
        // On the road Core holds the body's state and no inventory can be read (Core, 2026-11-11), so what it carries
        // is read now, while it still has a body, for a park that finds it on the road.
        this.inventory.snapshot(trip.actorId).value().ifPresent(carrying -> trip.roadInventory = carrying);
        trip.target = target.orElseThrow();
        trip.place = this.placed;
        trip.statusMissing = false;
        final ApiResult<NavigationRequestId> submitted = this.navigation.submit(new NavigationRequest(
            VillagerOwnership.PLUGIN_KEY, trip.actorId, target.orElseThrow(), NavigationPriority.ROUTINE,
            NavigationMode.SIMULATED_TRANSIT, VillagerNavigationRequests.DRY_VILLAGE_ROUTE, ARRIVAL, GroundGait.WALK
        ));
        if (submitted.value().isEmpty()) {
            // Refused because Core still drives the trader: the earlier road is kept, to be read and taken up again.
            if (!submitted.code().equals("actor_navigation_active")) {
                trip.transit = null;
            }
            this.logger.info("Trader " + trip.name + "'s road was refused: " + submitted.code() + "; asked again later.");
        } else {
            trip.transit = submitted.value().orElseThrow();
            this.logger.log(trip.shutIn == null ? java.util.logging.Level.INFO : java.util.logging.Level.FINE, "Trader " + trip.name + " takes the road " + (phase == VillagerTraderTrip.Phase.OUTBOUND ? "to " + this.labels.apply(trip.host)
                : "home to " + this.labels.apply(trip.home)) + ".");
        }
        this.save.accept(trip);
    }

    /** A village's meeting well, else its first chest, else its centre; empty while the village is not observed. */
    Optional<WorldPosition> target(final String villageKey, final UUID worldId, final VillagerResidentCapture capture) {
        return this.target(villageKey, worldId, capture, Set.of());
    }

    /**
     * Where a trader is sent in a village: its meeting well, else the place nearest the middle of the village where
     * Villagers already knows a resident can stand (a workstation's or chest's stand point, resolved on dry, standable
     * ground), else the bare middle. The middle itself is only the average of the village's beds and may lie inside a
     * house or over water, where Core finds no safe place to set a body down (Core, 2026-11-11:
     * {@code safe_destination_unavailable}, with no end until Core's later change ends such a trip {@code FAILED NO_ROUTE}
     * with that detail). Places Core could not set it down at, by either sign, are passed over.
     */
    Optional<WorldPosition> target(
        final String villageKey, final UUID worldId, final VillagerResidentCapture capture, final Set<String> refused
    ) {
        final Optional<Location> centre = Optional.ofNullable(capture.villages().get(villageKey))
            .filter(village -> village.world().getUID().equals(worldId)).map(VillagerResidentCapture.Village::center);
        final List<Location> standable = new ArrayList<>();
        final List<Location> stations = new ArrayList<>();
        for (VillagerVillageFeatureKind kind : List.of(
            VillagerVillageFeatureKind.MEETING_WELL, VillagerVillageFeatureKind.WORKSTATION, VillagerVillageFeatureKind.STORAGE)) {
            final List<Location> found = this.catalog.features(villageKey, kind).stream()
                .filter(feature -> feature.worldId().equals(worldId)).map(VillagerVillageFeatureCatalog.Feature::target)
                .filter(at -> !refused.contains(point(VillagerWorldPositions.of(at)))).toList();
            if (kind == VillagerVillageFeatureKind.MEETING_WELL && !found.isEmpty()) {
                this.placed = "at its well";
                return Optional.of(VillagerWorldPositions.of(found.getFirst()));
            }
            standable.addAll(found);
            if (kind == VillagerVillageFeatureKind.WORKSTATION) {
                stations.addAll(found);
            }
        }
        final Location middle = centre.orElse(null);
        final Optional<WorldPosition> nearest = standable.stream()
            .min(java.util.Comparator.comparingDouble((Location at) -> middle == null ? 0.0D
                : Math.hypot(at.getX() - middle.getX(), at.getZ() - middle.getZ())))
            .map(at -> {
                this.placed = stations.contains(at) ? "by a workstation" : "by a chest";
                return VillagerWorldPositions.of(at);
            });
        if (nearest.isEmpty()) {
            this.placed = "in its middle";
        }
        return nearest.or(() -> centre.map(VillagerWorldPositions::of).filter(at -> !refused.contains(point(at))));
    }

    private static String point(final WorldPosition at) {
        return (int) Math.floor(at.x()) + "," + (int) Math.floor(at.y()) + "," + (int) Math.floor(at.z());
    }

    /**
     * Warns when a trader ends a road carrying less than it set out on it with: the road moves no
     * goods, so anything gone was lost with its body on the way.
     */
    void missing(final VillagerTraderTrip trip, final String where) {
        if (trip.roadInventory == null) {
            return;
        }
        final Map<ItemKey, Integer> now = this.inventory.snapshot(trip.actorId).value().map(InventorySnapshot::aggregateCounts).orElse(Map.of());
        final Map<String, Integer> lost = new java.util.TreeMap<>();
        trip.roadInventory.aggregateCounts().forEach((item, amount) -> {
            if (now.getOrDefault(item, 0) < amount) {
                lost.put(item.value(), amount - now.getOrDefault(item, 0));
            }
        });
        if (!lost.isEmpty()) {
            this.logger.warning("Trader " + trip.name + " " + where + " with less than it took the road with: missing " + lost + ".");
        }
        trip.roadInventory = null;
    }

    /** @param readings where each trader's road reading is kept, loaded from {@code trader-road-inventories.yml} */
    void readings(final ai.epic.villagers.population.VillagerParkedInventories readings) {
        this.readings = Objects.requireNonNull(readings, "readings");
    }

    /** @return what a trader carried when it last took the road, as kept */
    Optional<ai.epic.villagers.population.VillagerParkedInventories.Entry> reading(final java.util.UUID identityId) {
        return this.readings.entry(identityId);
    }

    /**
     * Brings a trip's kept road reading in line with the trip: a new reading is kept, and one is forgotten once the
     * trader is off the road or its trip is {@code over}. A trip on the road whose reading a restart took from memory
     * keeps the one kept.
     */
    void keepReading(final VillagerTraderTrip trip, final boolean over) {
        final boolean onTheRoad = !over && (trip.phase == VillagerTraderTrip.Phase.OUTBOUND || trip.phase == VillagerTraderTrip.Phase.RETURNING);
        if (onTheRoad && trip.roadInventory != null && this.written.get(trip.identityId) != trip.roadInventory) {
            this.readings.keep(trip.identityId, trip.name, trip.roadInventory);
            this.written.put(trip.identityId, trip.roadInventory);
        } else if (!onTheRoad && this.readings.forget(trip.identityId).isPresent()) {
            this.written.remove(trip.identityId);
        } else {
            return;
        }
        try {
            this.readings.save();
        } catch (java.io.IOException failure) {
            this.logger.warning("What trader " + trip.name + " carries on its road was not kept (" + failure.getMessage()
                + "); a park after a restart would bring it back with nothing.");
        }
    }

    /** How a trader's road stands. */
    enum State { UNDER_WAY, ARRIVED, FAILED }

    /** @return whether a navigation state is an end: arrived, cancelled or failed */
    static boolean ended(final NavigationState state) {
        return state == NavigationState.ARRIVED || state == NavigationState.CANCELLED || state == NavigationState.FAILED;
    }

    /**
     * Reads how the road stands from Core's status of the request: arrived, ended otherwise, or
     * anything else under way (simulating with no body, or walking where a player sees it). A
     * status Core does not give is NOT a failure (live 2026-11-11 on the test server: asking again after ten
     * seconds without one took the trader's body away for a fresh departure, three times, and the
     * trip was given up): the road is taken as under way, a warning names the request once, the
     * trader counts as arrived once it stands within {@link VillagerTravellingTraders#ARRIVED_BLOCKS} of its target, and only
     * after twice the road's time and a minute is the road given up.
     *
     * <p>One case of no status is settled at once: Core says it no longer has the request ({@code not_found}) while the
     * trader has a body (live 2026-11-13 on the test server: Russell's road home ended while the villages rested or across a
     * restart, Core let the finished request go, and his trip waited on it with Hollowmead's trader counted away).
     * No road runs then for a saved request, or once a newly submitted road is {@link #SETTLE_AFTER_TICKS} old.
     * A new request may not be readable yet, and asking again at once took a trader's body away
     * (the 2026-11-11 case above). Standing in the village the road led to ({@code atRoadsEnd}), the road has ended as arrived;
     * anywhere else it has ended short, which is said with where it stands, and the caller asks the road again from
     * there.</p>
     *
     * <p>A cancel is believed only at the read after the one that first shows it, if the road still reads ended then
     * (live 2026-11-13 on the test server: Core's status of Benedict's simulated road read {@code CANCELLED
     * navigation_cancelled_held} for a tick as Core stopped its opening walk on purpose, and the trip went on bodiless
     * under the same request). Until then the road is under way.</p>
     *
     * @param atRoadsEnd whether the trader's body stands in the village this road leads to
     */
    State followed(final VillagerTraderTrip trip, final VillagerResidentView view, final boolean atRoadsEnd, final long currentTick) {
        if (trip.transit == null) {
            return State.FAILED;
        }
        final ApiResult<NavigationStatus> read = this.navigation.status(trip.transit);
        if (read.value().isPresent()) {
            final NavigationStatus status = read.value().orElseThrow();
            if (!corresponds(status, trip.actorId, trip.transit)) {
                if (!trip.transit.equals(trip.reportedEnd)) {
                    trip.reportedEnd = trip.transit;
                    this.logger.warning("Trader " + trip.name + " ignored a route reply for another actor or request.");
                }
                return view != null && view.position() != null ? State.FAILED : State.UNDER_WAY;
            }
            trip.statusMissing = false;
            if (status.state() == NavigationState.CANCELLED && !trip.transit.equals(trip.cancelSeen)) {
                // Not yet believed: a simulated road's status may read its opening walk's stop for a tick while the trip
                // goes on. It is believed at the next read if it still reads ended.
                trip.cancelSeen = trip.transit;
                return State.UNDER_WAY;
            }
            if (status.state() != NavigationState.CANCELLED) {
                trip.cancelSeen = null;
            }
            if (status.state() == NavigationState.FAILED && status.detailCode().startsWith(VillagerTravellingTraders.NO_WAY_OUT)) {
                // Not a passing fault: the body is shut in. The caller has it wait; the usual end line is left out while it waits.
                trip.noWayOut = true;
                if (trip.shutIn != null) {
                    trip.reportedEnd = trip.transit;
                }
            } else if (status.state() == NavigationState.SIMULATING || status.state() == NavigationState.ARRIVED) {
                this.free.accept(trip);
            }
            if ((status.state() == NavigationState.FAILED || status.state() == NavigationState.CANCELLED)
                && !trip.transit.equals(trip.reportedEnd)) {
                // Said once per request, so a second "takes the road" line always has its reason before it.
                trip.reportedEnd = trip.transit;
                this.logger.info("Trader " + trip.name + "'s road ended " + status.state() + " in Core (" + status.failure().map(Enum::name).orElse("no reason") + ", " + status.detailCode()
                    + "), request " + trip.transit.value() + "; it is asked again if it may be.");
                if (status.state() == NavigationState.FAILED && status.detailCode().contains("safe_destination_unavailable") && trip.target != null) {
                    // Core's own end of a trip whose target has no place to stand: the same target would end the same way.
                    trip.refusedTargets.add(point(trip.target));
                    this.logger.warning("Trader " + trip.name + " cannot be set down at " + point(trip.target)
                        + " (safe_destination_unavailable); its road is asked again to another place.");
                }
            }
            if (status.state() != NavigationState.ARRIVED && status.state() != NavigationState.FAILED
                && status.state() != NavigationState.CANCELLED && status.detailCode().contains("safe_destination_unavailable")
                && currentTick >= trip.roadTick + VillagerTraderRule.travelTicks(trip.distance) + 1_200L && trip.target != null) {
                // Arrived, but Core finds no safe place to stand at the target and would wait there for good: the road is
                // cancelled and asked again to another place in the village.
                trip.refusedTargets.add(point(trip.target));
                this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, trip.actorId, trip.transit);
                this.logger.warning("Trader " + trip.name + " cannot be set down at " + point(trip.target)
                    + " (safe_destination_unavailable); its road is asked again to another place.");
                return State.FAILED;
            }
            return switch (status.state()) {
                case ARRIVED -> State.ARRIVED;
                case FAILED, CANCELLED -> State.FAILED;
                default -> State.UNDER_WAY;
            };
        }
        final boolean bodied = view != null && view.position() != null;
        final boolean atTarget = bodied && trip.target != null
            && Math.hypot(view.position().getX() - trip.target.x(), view.position().getZ() - trip.target.z()) <= VillagerTravellingTraders.ARRIVED_BLOCKS;
        if (bodied && !atTarget && read.code().contains("not_found")
            && (trip.restoredRoad || currentTick >= trip.roadTick + SETTLE_AFTER_TICKS)) {
            final String where = view.position().getBlockX() + "," + view.position().getBlockY() + "," + view.position().getBlockZ();
            if (atRoadsEnd) {
                VillagerActivityLogger.plain(this.logger).info("Core no longer has trader " + trip.name + "'s road request " + trip.transit.value()
                    + " (" + read.code() + "), and it stands at " + where + " in the village the road led to: the road is taken as ended there.");
                return State.ARRIVED;
            }
            if (!trip.transit.equals(trip.reportedEnd)) {
                trip.reportedEnd = trip.transit;
                VillagerActivityLogger.plain(this.logger).info("Core no longer has trader " + trip.name + "'s road request " + trip.transit.value()
                    + " (" + read.code() + "), and it stands at " + where + ", not where the road led: the road ended short and is asked again from there.");
            }
            return State.FAILED;
        }
        if (!trip.statusMissing) {
            trip.statusMissing = true;
            this.logger.warning("Core gives no status for trader " + trip.name + "'s road request " + trip.transit.value() + " ("
                + read.code() + "); the road is taken as still under way.");
        }
        if (atTarget) {
            return State.ARRIVED;
        }
        return currentTick >= trip.roadTick + 2L * VillagerTraderRule.travelTicks(trip.distance) + 1_200L ? State.FAILED : State.UNDER_WAY;
    }
    /** Checks that a reply belongs to the saved request and the original trader. */
    static boolean corresponds(NavigationStatus status, ActorId actor, NavigationRequestId request) {
        return status.actorId().equals(actor) && status.requestId().equals(request);
    }

}
