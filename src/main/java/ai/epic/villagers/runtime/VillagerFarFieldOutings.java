package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.navigation.NavigationState;
import ai.epic.core.api.navigation.NavigationStatus;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Takes a farmer that finds no field work among the cells it can read out to a field of its village that is not loaded,
 * and has it work that field before any other until none of its cells has work, for {@link VillagerFarmWorkCoordinator}.
 *
 * <p>Core loads chunks only around resident bodies, and a field cell in an unloaded chunk reads as no work
 * ({@link VillagerFarmPlotSurvey#read}), so a plot built beyond the houses was never worked once built (live 2026-11-29 on
 * the test server: Firholt worked 15 of its 162 field cells; its three plots, about 130 blocks from its houses, were "147 not read"
 * every dawn, and its farmer said seventeen times that of 162 cells none was ripe, bare or open). {@link #walk} asks Core
 * for one durable navigation goal to the known cell not loaded that is nearest the farmer, as {@code VillagerFarmBuilding}
 * walks its farmer to a far plot, after ending the farmer's feature visit ({@code claim}); Core alone moves the body and
 * loads the ground round it. While it walks, the farmer is driven by field work for every owner
 * ({@link #walkingActorIds}).</p>
 *
 * <p>On arrival the cells that were not loaded when the walk began are the farmer's station ({@link #station}): the
 * coordinator plans among them alone until none of them has work, then calls {@link #leave}, so the farmer does not go
 * back and forth between the far field and a ripe cell at home; it also has the farmer carry its harvest until its last
 * patch there. Between two sessions there (a session is one patch, and
 * {@code SESSION_COOLDOWN_TICKS} lie between two) it is free for every owner with work for it, and only leisure and the
 * village stroll, which would walk it home, are told to leave it ({@link #stationedActorIds}). A field the farmer was
 * at, and the plot of a walk that failed, ran longer than {@link #WALK_TIMEOUT_TICKS} or arrived at ground still not
 * loaded, rests {@link #REST_TICKS} before a walk goes there again; a plot is the cells joined to the walk's goal by
 * steps of at most {@link #PLOT_GAP_BLOCKS}. Why a walk did not arrive, or was refused, is said once for each change of
 * reason. A station where no session ran for {@link #STATION_IDLE_TICKS} is left, so nobody is kept standing at a
 * field. An outing ends at once, its walk cancelled in Core, when its farmer leaves its working day or goes on duty
 * ({@link #settle}), or another owner takes it from its work ({@link #release}); its clocks stand still while Core
 * suspends the farmer for a reflex episode. Without a navigation service ({@link #navigation}) nobody is walked.
 * Memory only; server-thread only.</p>
 */
final class VillagerFarFieldOutings {
    /** How long a walk to a far field may run before it is cancelled in Core and the field rests. */
    static final long WALK_TIMEOUT_TICKS = 2_400L;
    /** How long a field rests before a walk goes there again: after a visit, and after a walk that did not get there. */
    static final long REST_TICKS = 6_000L;
    /** How long a farmer stays at a far field with no session running before it is let go: three session cooldowns. */
    static final long STATION_IDLE_TICKS = 600L;
    /** The widest gap, in blocks along x or z, between two cells of one plot: a water channel or two lie inside it. */
    static final int PLOT_GAP_BLOCKS = 2;

    /** What came of asking for a walk. */
    enum Asked {
        /** No field of the village is unloaded and rested, or nobody may be walked. */
        NONE,
        /** Core took the walk; the farmer is on an outing. */
        WALKING,
        /** Another request still drives the farmer; worth asking again soon. */
        RETRY
    }

    private final Consumer<ActorId> claim;
    private final Logger logger;
    private NavigationService navigation;
    private final Map<ActorId, Outing> outings = new LinkedHashMap<>();
    /** Until which tick no walk goes to a cell. */
    private final Map<VillagerFarmCell, Long> restUntil = new HashMap<>();
    /** Why the last walk to a cell's plot did not get there, until one does. */
    private final Map<VillagerFarmCell, String> failureSaid = new HashMap<>();
    /** Core's refusal of a farmer's walk last said, until it takes one. */
    private final Map<ActorId, String> refusalSaid = new HashMap<>();

    /**
     * Creates the owner.
     *
     * @param claim ends a farmer's feature visit before its walk is asked, since Core takes one navigation request an actor
     * @param logger plugin logger
     */
    VillagerFarFieldOutings(final Consumer<ActorId> claim, final Logger logger) {
        this.claim = Objects.requireNonNull(claim, "claim");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** @param navigation Core navigation, for the walks; nobody is walked before it is bound */
    void navigation(final NavigationService navigation) {
        this.navigation = Objects.requireNonNull(navigation, "navigation");
    }

    /**
     * Asks Core to walk a farmer with no work it can read to the nearest field cell of its village that is not loaded.
     *
     * @param farmer the farmer, free and awake
     * @param cells its village's known field cells
     * @param currentTick server tick
     * @return whether the farmer now walks, should be asked again soon, or has nowhere to go
     */
    Asked walk(final VillagerResidentView farmer, final List<VillagerFarmCell> cells, final long currentTick) {
        final World world = farmer.world();
        if (this.navigation == null || world == null || farmer.position() == null) {
            return Asked.NONE;
        }
        this.restUntil.values().removeIf(until -> currentTick >= until);
        final Set<VillagerFarmCell> unread = new LinkedHashSet<>();
        cells.stream().filter(cell -> cell.worldId().equals(world.getUID()) && !loaded(world, cell)).forEach(unread::add);
        final Optional<VillagerFarmCell> nearest = unread.stream().filter(cell -> !this.restUntil.containsKey(cell))
            .min(Comparator.comparingDouble(cell -> cell.horizontalDistanceSquared(farmer.position().getX(), farmer.position().getZ())));
        if (nearest.isEmpty()) {
            return Asked.NONE;
        }
        final VillagerFarmCell target = nearest.orElseThrow();
        final ActorId actorId = farmer.actorId();
        this.claim.accept(actorId);
        final ApiResult<NavigationRequestId> submitted = this.navigation.submit(VillagerNavigationRequests.visit(
            actorId, new Location(world, target.x() + 0.5D, target.y() + 1.0D, target.z() + 0.5D), NavigationPriority.ROUTINE));
        final String name = farmer.resident().identityName();
        if (submitted.value().isEmpty()) {
            final String code = String.valueOf(submitted.code());
            if (!code.equals(this.refusalSaid.put(actorId, code))) {
                this.logger.info("Farmer " + name + "'s walk to its village's field at " + at(target) + " waits: Core refused "
                    + code + ".");
            }
            return VillagerFarmSessionRunner.NAVIGATION_ACTIVE.equals(code) || VillagerMutations.paused(code) ? Asked.RETRY : Asked.NONE;
        }
        this.refusalSaid.remove(actorId);
        this.outings.put(actorId, new Outing(name, target, plot(target, unread), unread, submitted.value().orElseThrow(),
            currentTick + WALK_TIMEOUT_TICKS));
        this.logger.info("Farmer " + name + " walks out to its village's field at " + at(target) + ": it finds no field work among"
            + " the cells it can read, and " + unread.size() + " of the village's " + cells.size() + " field cells are not loaded.");
        return Asked.WALKING;
    }

    /**
     * Follows the walks and lets go of the farmers that should no longer be out.
     *
     * @param currentTick server tick
     * @param elapsed ticks since the last pass, by which a suspended farmer's clock is pushed back
     * @param capture the latest capture
     * @param suspended farmers Core has suspended for a reflex episode
     * @param inSession farmers with a field session now, whose station is not idle
     */
    void settle(
        final long currentTick, final long elapsed, final VillagerResidentCapture capture, final Set<ActorId> suspended,
        final Set<ActorId> inSession
    ) {
        for (Map.Entry<ActorId, Outing> entry : List.copyOf(this.outings.entrySet())) {
            final ActorId actorId = entry.getKey();
            final Outing outing = entry.getValue();
            final VillagerResidentView view = capture.byActor(actorId).orElse(null);
            if (view == null || view.world() == null || view.phase() != VillagerDailyPhase.ACTIVE || view.onDuty()) {
                this.release(actorId);
            } else if (suspended.contains(actorId)) {
                outing.deadlineTick += elapsed;
            } else if (outing.walk == null) {
                if (inSession.contains(actorId)) {
                    outing.deadlineTick = currentTick + STATION_IDLE_TICKS;
                } else if (currentTick >= outing.deadlineTick) {
                    this.leave(actorId, view.world(), currentTick);
                }
            } else {
                this.follow(actorId, outing, view.world(), currentTick);
            }
        }
    }

    private void follow(final ActorId actorId, final Outing outing, final World world, final long currentTick) {
        final Optional<NavigationStatus> status = this.navigation.status(outing.walk).value();
        final NavigationState state = status.map(NavigationStatus::state).orElse(null);
        final boolean ended = state == null || state == NavigationState.FAILED || state == NavigationState.CANCELLED;
        if (state == NavigationState.ARRIVED && loaded(world, outing.target)) {
            outing.walk = null;
            outing.deadlineTick = currentTick + STATION_IDLE_TICKS;
            outing.plot.forEach(this.failureSaid::remove);
            return;
        }
        if (state != NavigationState.ARRIVED && !ended && currentTick < outing.deadlineTick) {
            return;
        }
        if (state != NavigationState.ARRIVED && !ended) {
            // Core keeps walking a request nobody follows, holding the farmer's one route: an overdue walk is cancelled.
            this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, actorId, outing.walk);
        }
        this.outings.remove(actorId);
        final String why = state == NavigationState.ARRIVED ? "it arrived and the ground there is still not loaded"
            : ended ? status.flatMap(NavigationStatus::failure).map(reason -> reason.name().toLowerCase(java.util.Locale.ROOT))
                .orElse(status.map(NavigationStatus::detailCode).orElse("the walk is no longer known to Core"))
            : "it ran longer than " + WALK_TIMEOUT_TICKS / 20L + " s";
        outing.plot.forEach(cell -> this.restUntil.put(cell, currentTick + REST_TICKS));
        // Said once for each change of reason, never at every walk that ends the same way.
        if (!why.equals(this.failureSaid.get(outing.target))) {
            this.logger.info("Farmer " + outing.farmer + "'s walk to its village's field at " + at(outing.target)
                + " did not get it there: " + why + "; that field rests " + REST_TICKS / 20L + " s before a walk goes there again.");
        }
        outing.plot.forEach(cell -> this.failureSaid.put(cell, why));
    }

    /**
     * @param actorId a farmer
     * @return the cells it plans among while it is at a far field: those not loaded when its walk began; empty for any
     *     other farmer, and for one still walking
     */
    Set<VillagerFarmCell> station(final ActorId actorId) {
        final Outing outing = this.outings.get(actorId);
        return outing == null || outing.walk != null ? Set.of() : outing.station;
    }

    /**
     * Ends a farmer's stay at a far field whose cells have no work left for it: the cells it could read there rest
     * {@link #REST_TICKS} before a walk goes to them again.
     *
     * @param actorId the farmer
     * @param world its world
     * @param currentTick server tick
     */
    void leave(final ActorId actorId, final World world, final long currentTick) {
        final Outing outing = this.outings.get(actorId);
        if (outing == null || outing.walk != null) {
            return;
        }
        this.outings.remove(actorId);
        outing.station.stream().filter(cell -> world != null && loaded(world, cell))
            .forEach(cell -> this.restUntil.put(cell, currentTick + REST_TICKS));
    }

    /** @return farmers a walk to a far field still carries, whom field work drives */
    Set<ActorId> walkingActorIds() {
        return this.actorIds(true);
    }

    /** @return farmers staying at a far field while it has work for them, whom leisure and the village stroll leave there */
    Set<ActorId> stationedActorIds() {
        return this.actorIds(false);
    }

    private Set<ActorId> actorIds(final boolean walking) {
        final Set<ActorId> actors = new java.util.HashSet<>();
        this.outings.forEach((actorId, outing) -> {
            if (outing.walk != null == walking) {
                actors.add(actorId);
            }
        });
        return Set.copyOf(actors);
    }

    /**
     * Ends a farmer's outing because another owner has it, or its working day is over: its walk, if any, is cancelled in
     * Core, and nothing rests.
     *
     * @param actorId the farmer
     * @return whether it was on an outing
     */
    boolean release(final ActorId actorId) {
        final Outing outing = this.outings.remove(actorId);
        if (outing != null && outing.walk != null) {
            this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, actorId, outing.walk);
        }
        return outing != null;
    }

    /** Ends every outing, cancelling its walk in Core, and forgets every rest. */
    void stop() {
        Set.copyOf(this.outings.keySet()).forEach(this::release);
        this.restUntil.clear();
        this.failureSaid.clear();
        this.refusalSaid.clear();
    }

    private static boolean loaded(final World world, final VillagerFarmCell cell) {
        return cell.worldId().equals(world.getUID()) && world.isChunkLoaded(cell.x() >> 4, cell.z() >> 4);
    }

    private static String at(final VillagerFarmCell cell) {
        return cell.x() + "," + cell.y() + "," + cell.z();
    }

    /** The cells that make one plot with a cell: those joined to it by steps of at most {@link #PLOT_GAP_BLOCKS}, a level apart at most. */
    static Set<VillagerFarmCell> plot(final VillagerFarmCell from, final Set<VillagerFarmCell> cells) {
        final Set<VillagerFarmCell> plot = new LinkedHashSet<>(List.of(from));
        final Deque<VillagerFarmCell> open = new ArrayDeque<>(List.of(from));
        while (!open.isEmpty()) {
            final VillagerFarmCell cell = open.poll();
            for (VillagerFarmCell other : cells) {
                if (Math.abs(other.x() - cell.x()) <= PLOT_GAP_BLOCKS + 1 && Math.abs(other.z() - cell.z()) <= PLOT_GAP_BLOCKS + 1
                    && Math.abs(other.y() - cell.y()) <= 1 && plot.add(other)) {
                    open.add(other);
                }
            }
        }
        return plot;
    }

    /** One farmer's outing: its walk while {@link #walk} is set, its stay at the field after. */
    private static final class Outing {
        private final String farmer;
        private final VillagerFarmCell target;
        /** The plot the walk goes to, which rests when the walk does not get there. */
        private final Set<VillagerFarmCell> plot;
        /** Every cell of the village not loaded when the walk began, which the farmer works once there. */
        private final Set<VillagerFarmCell> station;
        /** The walk's request; null once the farmer is there. */
        private NavigationRequestId walk;
        /** When the walk is overdue; once there, when a station with no session is left. */
        private long deadlineTick;

        private Outing(
            final String farmer, final VillagerFarmCell target, final Set<VillagerFarmCell> plot, final Set<VillagerFarmCell> station,
            final NavigationRequestId walk, final long deadlineTick
        ) {
            this.farmer = farmer;
            this.target = target;
            this.plot = plot;
            this.station = station;
            this.walk = walk;
            this.deadlineTick = deadlineTick;
        }
    }
}
