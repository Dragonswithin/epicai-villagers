package ai.epic.villagers.runtime;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.core.api.world.SurveyedDoorway;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * Points every resident at where it flees: a stance inside its village's gather building while the
 * village is alarmed, so the residents and the guards who fall back gather there (the maintainer,
 * 2026-10-21), and otherwise its own home, so a resident chased by one mob hides behind its own
 * door rather than in whatever roofed cell is nearest (indoors first).
 *
 * <p>While a village's alarm is up ({@link VillagerVillageAlert}) and it has a gather building
 * ({@link VillagerGatherBuildings}), as many of its residents as the building has interior stances
 * are each given one of its spread stances in turn, so they do not crowd one cell: civilians
 * before guards, then those whose homes are nearest the building. That stance is sent to Core as
 * the resident's rally point ({@code actors().setRallyPoint}, Core API 2.81). A resident with a
 * point flees there first ({@code ThreatRefuge.RALLY} heads its refuges,
 * {@code VillagerConductPolicy}), and {@link VillagerShelterCoordinator} walks the residents it
 * takes there too ({@link #stance} reports gather stances only).</p>
 *
 * <p>Every other resident whose bed's chunk is loaded, one the building has no room for included,
 * is pointed at the stand point beside its own bed (the {@code HOMESTEAD} stand point, resolved
 * once per bed and kept). Core's rally refuge then takes a stance near it out of the threat's sight,
 * through one closed door that it shuts behind the body. Core keeps rally points in memory only,
 * so a point is sent again every {@link #RESEND_TICKS}; a resident gone from the capture has its
 * point cleared.</p>
 *
 * <p>Where a resident flees follows what its village sees. One already hiding at
 * home, within {@link #AT_HOME_BLOCKS} of its home stand point, stays there through an alarm while
 * a seen threat stands within {@link #ROUTE_CLEARANCE_BLOCKS} of the straight way from its home to
 * the gather building's nearest doorway, rather than run out into danger. One whose home a seen
 * threat has got into, within {@link #INSIDE_HOME_BLOCKS} of its home stand point, runs for the
 * gather building, alarm or not, wherever its village has one. At most {@link #MAX_CALLS_PER_PASS} Core calls a pass, gather points first; a
 * refused gather point is tried again next pass, a refused home point after {@link #RESEND_TICKS},
 * so residents Core cannot take now do not use up the pass's calls. Server-thread only.</p>
 */
public final class VillagerRallyPoints {
    static final long RESEND_TICKS = 600L;
    static final int MAX_CALLS_PER_PASS = 16;
    /** A resident this near its home stand point is hiding at home. */
    static final double AT_HOME_BLOCKS = 6.0D;
    /** A threat this near a home stand point has got into the home. */
    static final double INSIDE_HOME_BLOCKS = 3.0D;
    /** A threat this near the way from home to the gather building's door blocks that way. */
    static final double ROUTE_CLEARANCE_BLOCKS = 8.0D;

    private final ActorService actors;
    private final VillagerGatherBuildings buildings;
    private final VillagerVillageFeatureCatalog.StandpointResolver standpoints;
    private final Logger logger;
    private final Map<ActorId, WorldPosition> wanted = new HashMap<>();
    private final Map<ActorId, WorldPosition> homeward = new HashMap<>();
    private final Map<String, Optional<WorldPosition>> homes = new HashMap<>();
    private final Map<ActorId, Sent> sent = new HashMap<>();
    private Set<String> rallying = Set.of();

    /**
     * Creates the owner.
     *
     * @param actors Core actor service for rally points
     * @param buildings each village's gather building
     * @param standpoints resolves the stand point beside a resident's bed
     * @param logger plugin logger for a village starting or ending its rally
     */
    public VillagerRallyPoints(
        final ActorService actors,
        final VillagerGatherBuildings buildings,
        final VillagerVillageFeatureCatalog.StandpointResolver standpoints,
        final Logger logger
    ) {
        this.actors = Objects.requireNonNull(actors, "actors");
        this.buildings = Objects.requireNonNull(buildings, "buildings");
        this.standpoints = Objects.requireNonNull(standpoints, "standpoints");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Brings rally points in step with the alarms.
     *
     * @param currentTick server tick
     * @param capture latest resident capture
     * @param alarmed villages whose alarm is up
     * @param threats each village's remembered threats ({@link VillagerThreatWatch#threats})
     * @return Core calls accepted this pass
     */
    public int tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Function<String, List<VillagerDefenceAllocator.Threat>> threats
    ) {
        if (!capture.complete()) {
            return 0;
        }
        this.wanted.clear();
        final Set<String> rallying = new java.util.HashSet<>();
        for (String villageKey : alarmed) {
            final Optional<SurveyedBuilding> building = this.buildings.building(villageKey);
            if (building.isEmpty()) {
                continue;
            }
            rallying.add(villageKey);
            final SurveyedBuilding hall = building.orElseThrow();
            final List<WorldPosition> stances = hall.stances();
            final List<VillagerResidentView> residents = capture.residents().stream()
                .filter(view -> view.villageKey().equals(villageKey))
                .sorted(Comparator.comparing((VillagerResidentView view) -> VillagerRolePolicyCatalog.isGuardRole(
                        view.resident().owner().professionId()
                    ))
                    .thenComparingDouble(view -> homeDistanceSquared(view, hall))
                    .thenComparing(view -> view.actorId().toString()))
                .limit(hall.interiorStances())
                .toList();
            final List<VillagerDefenceAllocator.Threat> seen = threats.apply(villageKey);
            for (int index = 0; index < residents.size(); index++) {
                final VillagerResidentView view = residents.get(index);
                if (!this.staysHidden(view, hall, seen)) {
                    this.wanted.put(view.actorId(), stances.get(index % stances.size()));
                }
            }
        }
        this.homeward.clear();
        for (VillagerResidentView view : capture.residents()) {
            if (this.wanted.containsKey(view.actorId())) {
                continue;
            }
            final Optional<WorldPosition> home = this.home(view);
            final Optional<SurveyedBuilding> hall = this.buildings.building(view.villageKey());
            if (home.isPresent() && hall.isPresent() && !hall.orElseThrow().stances().isEmpty()
                && invaded(home.orElseThrow(), threats.apply(view.villageKey()))) {
                final List<WorldPosition> stances = hall.orElseThrow().stances();
                this.wanted.put(view.actorId(), stances.get(Math.floorMod(view.actorId().hashCode(), stances.size())));
            } else {
                home.ifPresent(point -> this.homeward.put(view.actorId(), point));
            }
        }
        this.logChanges(rallying);
        int calls = 0;
        int accepted = 0;
        for (Map<ActorId, WorldPosition> points : List.of(this.wanted, this.homeward)) {
            final boolean gathering = points == this.wanted;
            for (Map.Entry<ActorId, WorldPosition> entry : points.entrySet()) {
                final Sent last = this.sent.get(entry.getKey());
                if (calls >= MAX_CALLS_PER_PASS
                    || last != null && last.point().equals(entry.getValue()) && currentTick - last.tick() < RESEND_TICKS) {
                    continue;
                }
                calls++;
                if (this.actors.setRallyPoint(VillagerOwnership.PLUGIN_KEY, entry.getKey(), Optional.of(entry.getValue())).succeeded()) {
                    this.sent.put(entry.getKey(), new Sent(entry.getValue(), currentTick));
                    accepted++;
                } else if (!gathering) {
                    this.sent.put(entry.getKey(), new Sent(entry.getValue(), currentTick));
                }
            }
        }
        for (ActorId actorId : Set.copyOf(this.sent.keySet())) {
            if (this.wanted.containsKey(actorId) || this.homeward.containsKey(actorId) || calls >= MAX_CALLS_PER_PASS) {
                continue;
            }
            calls++;
            if (this.actors.setRallyPoint(VillagerOwnership.PLUGIN_KEY, actorId, Optional.empty()).succeeded()
                || capture.byActor(actorId).isEmpty()) {
                this.sent.remove(actorId);
                accepted++;
            }
        }
        return accepted;
    }

    /**
     * Reports where a resident of an alarmed village gathers.
     *
     * @param actorId resident actor
     * @return its stance inside the gather building while its village is alarmed, otherwise empty
     */
    public Optional<WorldPosition> stance(final ActorId actorId) {
        return Optional.ofNullable(this.wanted.get(actorId));
    }

    /** Clears every rally point it set and forgets them. */
    public void stop() {
        for (ActorId actorId : Set.copyOf(this.sent.keySet())) {
            this.actors.setRallyPoint(VillagerOwnership.PLUGIN_KEY, actorId, Optional.empty());
        }
        this.sent.clear();
        this.wanted.clear();
        this.homeward.clear();
        this.homes.clear();
        this.rallying = Set.of();
    }

    /**
     * Resolves the stand point beside a resident's bed once its chunk is loaded, and keeps it.
     *
     * @param view resident
     * @return the home stand point; empty while the bed's chunk is unloaded or none exists
     */
    private Optional<WorldPosition> home(final VillagerResidentView view) {
        final VillageBedOwnerKey owner = view.resident().owner();
        final Optional<WorldPosition> known = this.homes.get(owner.bedSlotKey());
        if (known != null) {
            return known;
        }
        if (!view.world().isChunkLoaded(owner.bedX() >> 4, owner.bedZ() >> 4)) {
            return Optional.empty();
        }
        final Optional<WorldPosition> home = Optional.ofNullable(this.standpoints.resolve(
                VillagerVillageFeatureKind.HOMESTEAD, view.world(), owner.bedX(), owner.bedY(), owner.bedZ()
            ))
            .map(VillagerWorldPositions::of);
        this.homes.put(owner.bedSlotKey(), home);
        return home;
    }

    /**
     * Whether a resident of an alarmed village stays hiding at home: it is at home, no threat has got
     * in, and a threat stands near the way from its home to the building's nearest doorway.
     */
    private boolean staysHidden(
        final VillagerResidentView view,
        final SurveyedBuilding hall,
        final List<VillagerDefenceAllocator.Threat> threats
    ) {
        final Optional<WorldPosition> home = this.home(view);
        if (home.isEmpty() || view.position() == null || hall.doorways().isEmpty()) {
            return false;
        }
        final WorldPosition stand = home.orElseThrow();
        final double dx = view.position().getX() - stand.x();
        final double dz = view.position().getZ() - stand.z();
        if (dx * dx + dz * dz > AT_HOME_BLOCKS * AT_HOME_BLOCKS || invaded(stand, threats)) {
            return false;
        }
        final WorldPosition door = hall.doorways().stream()
            .map(SurveyedDoorway::outside)
            .min(Comparator.comparingDouble(outside -> outside.distanceSquared(stand)))
            .orElseThrow();
        return threats.stream().anyMatch(threat ->
            segmentDistanceSquared(threat.x(), threat.z(), stand, door) <= ROUTE_CLEARANCE_BLOCKS * ROUTE_CLEARANCE_BLOCKS);
    }

    /** Whether a seen threat has got into the home around a stand point. */
    static boolean invaded(final WorldPosition home, final List<VillagerDefenceAllocator.Threat> threats) {
        return threats.stream().anyMatch(threat -> {
            final double dx = threat.x() - home.x();
            final double dz = threat.z() - home.z();
            return dx * dx + dz * dz <= INSIDE_HOME_BLOCKS * INSIDE_HOME_BLOCKS && Math.abs(threat.y() - home.y()) <= 2.0D;
        });
    }

    /** Horizontal squared distance from a point to the segment between two positions. */
    static double segmentDistanceSquared(final double x, final double z, final WorldPosition from, final WorldPosition to) {
        final double sx = to.x() - from.x();
        final double sz = to.z() - from.z();
        final double length = sx * sx + sz * sz;
        final double along = length == 0.0D ? 0.0D : Math.max(0.0D, Math.min(1.0D, ((x - from.x()) * sx + (z - from.z()) * sz) / length));
        final double dx = x - (from.x() + along * sx);
        final double dz = z - (from.z() + along * sz);
        return dx * dx + dz * dz;
    }

    private static double homeDistanceSquared(final VillagerResidentView view, final SurveyedBuilding hall) {
        final double dx = view.resident().owner().bedX() + 0.5D - (hall.minimum().x() + hall.maximum().x()) / 2.0D;
        final double dz = view.resident().owner().bedZ() + 0.5D - (hall.minimum().z() + hall.maximum().z()) / 2.0D;
        return dx * dx + dz * dz;
    }

    private void logChanges(final Set<String> rallying) {
        for (String villageKey : rallying) {
            if (!this.rallying.contains(villageKey)) {
                this.logger.info("Village " + villageKey + " rallies at its gather building.");
            }
        }
        for (String villageKey : this.rallying) {
            if (!rallying.contains(villageKey)) {
                this.logger.info("Village " + villageKey + " rally ended.");
            }
        }
        this.rallying = Set.copyOf(rallying);
    }

    private record Sent(WorldPosition point, long tick) {
    }
}
