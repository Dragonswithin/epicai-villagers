package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.GroundGait;
import ai.epic.core.api.navigation.ArrivalEnvelope;
import ai.epic.core.api.navigation.NavigationMode;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.navigation.NavigationState;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * Walks a starving resident that is far from its village back to it (Minds, 2026-11-12, after two
 * residents starved 100 blocks and more from home on the test server), where the storehouse, its neighbours
 * and a berry bush can feed it and where it stops spending food on the way to distant work.
 *
 * <p>{@link VillagerMealBreaks} names the residents that starve and carry no food. Each of them that
 * stands farther than {@link #FAR_BLOCKS} from its village's middle, in a village that is not
 * alarmed, and that no other owner drives, is walked home through Core; its patrol or work is ended
 * first ({@code release}). The way is walked in legs of {@link #LEG_BLOCKS} toward the middle, each to
 * the ground of a loaded chunk ({@link Surface}), the last to within {@link #ARRIVAL_BLOCKS} of the
 * middle; where the next leg's ground, or for the last leg the middle's, is not loaded, no walk is asked and it is
 * looked at again after {@link #RETRY_TICKS}, said once; a resident standing in its village's quarry below the pit first goes up the stair it dug,
 * {@link #STAIR_STEPS} steps a leg, to the pit floor, however near the village is, since a straight
 * line home from underground points into rock; the legs are that short because Core takes at once
 * only a goal it has complete world data for (live 2026-11-12: a leg of five steps arrived in seven
 * seconds, one of twelve failed and left the miner at the bottom again), and between two such legs
 * the resident stays claimed ({@link #activeActorIds}) so that no other owner walks it back down,
 * unless the stair has a missing tread ({@link #standAsideFor}), which no walk passes and which the
 * quarry puts back with that resident: a short walk is planned sooner than a long one (live 2026-11-12 on the test server, under a loaded
 * planner: a walk of 106 blocks failed and the resident came no nearer in two minutes). The route
 * may swim, since the resident is in open country and not on village ground; it breaks and places
 * nothing and takes no route that costs health. A walk is followed by Core's status of the
 * request: once it has ended, or the resident starves no longer, is gone, or its village is
 * alarmed, the resident is free again; after a leg that arrived the next is asked at once, and a
 * walk Core refuses or fails is asked again after {@link #RETRY_TICKS}, with a warning once
 * {@link #WARN_FAILURES} in a row have failed. It never digs its way: Core cuts a route only under a
 * route-mutation authorization, and a resident whose walks fail usually has a way that the planner
 * did not find (live 2026-11-12: a miner taken for sealed in rock stood beside an intact stair).
 * The call and each end, with Core's own reason, are logged. While the villages rest for an empty server this owner
 * alone still runs, for whoever stands in water ({@link #seeSwimmersThrough}, read by {@link #inWater}); a swimmer Core already has under a reflex
 * or a walk that moves it is left to that, and one standing still under another walk for {@link #STILL_TICKS} has that
 * walk cancelled and is walked on ({@link #activity}). Server-thread only.</p>
 */
public final class VillagerCallHome {
    /** How far from its village's middle a starving resident is called back from, in blocks. */
    static final double FAR_BLOCKS = 48.0D;
    /** How near the middle the walk home ends, in blocks. */
    static final double ARRIVAL_BLOCKS = 12.0D;
    static final long RETRY_TICKS = 600L;
    /** How long one leg of the way home is, in blocks. */
    static final double LEG_BLOCKS = 32.0D;
    /** Walks home failed or refused in a row before a warning says the resident cannot get home. */
    static final int WARN_FAILURES = 3;
    private static final ArrivalEnvelope ARRIVAL = new ArrivalEnvelope(ARRIVAL_BLOCKS, 6.0D, true);
    private static final ArrivalEnvelope LEG_ARRIVAL = new ArrivalEnvelope(6.0D, 6.0D, true);
    /** A stair is one block wide, so its step is reached exactly. */
    private static final ArrivalEnvelope STAIR_ARRIVAL = new ArrivalEnvelope(1.5D, 1.5D, true);
    /** How many stair steps one leg up a quarry goes. */
    public static final int STAIR_STEPS = 4;
    /** Ticks before a stair leg that failed or was refused is asked again; the resident stays claimed meanwhile. */
    static final long STAIR_RETRY_TICKS = 100L;
    /** Ticks between two looks at a resident in the water while the villages rest. */
    static final long REST_RETRY_TICKS = 100L;
    /** How long a body in the water may stand still under another walk at rest before that walk is cancelled: 60 s. */
    static final long STILL_TICKS = 1_200L;
    /**
     * Open country: doors and water; nothing broken or placed; drops of three blocks. Core's last traversal phases
     * ({@code allowEmergencyTerrainEscape}) stay off: they are routes that cost health, and a starving body has none to spend.
     */
    private static final ai.epic.core.api.navigation.NavigationConstraints HOME_ROUTE = new ai.epic.core.api.navigation.NavigationConstraints(
        true, true, false, false, false, false, VillagerNavigationRequests.MAX_SAFE_DROP_BLOCKS,
        ai.epic.core.api.navigation.SurfaceRoutePreference.PREFER_SURFACE, false
    );

    /** Reads the height of the ground in a column, replaceable in tests. */
    @FunctionalInterface
    public interface Surface {
        /** @return the y a body stands at in the column, empty where its chunk is not loaded */
        java.util.OptionalInt standY(org.bukkit.World world, int x, int z);
    }

    /** @return the reader over Paper's height map, which loads no chunk */
    public static Surface paper() {
        return (world, x, z) -> world.isChunkLoaded(x >> 4, z >> 4)
            ? java.util.OptionalInt.of(world.getHighestBlockYAt(x, z, org.bukkit.HeightMap.MOTION_BLOCKING_NO_LEAVES) + 1)
            : java.util.OptionalInt.empty();
    }

    private final NavigationService navigation;
    private final Consumer<ActorId> release;
    private final Logger logger;
    private final Map<ActorId, NavigationRequestId> walks = new HashMap<>();
    private final Map<ActorId, Long> retryTick = new HashMap<>();
    private final Map<ActorId, Integer> failures = new HashMap<>();
    /** Residents on their way up a quarry's stair, between legs too, so that no other owner walks them back down. */
    private final Set<ActorId> climbing = new java.util.HashSet<>();
    private final Surface surface;
    private final java.util.function.Function<VillagerResidentView, java.util.Optional<org.bukkit.Location>> wayUp;
    private java.util.function.Predicate<VillagerResidentView> stairBroken = view -> false;
    private final Set<ActorId> waiting = new java.util.HashSet<>();
    /** Residents whose wait for loaded ground toward home was said. */
    private final Set<ActorId> unloadedSaid = new java.util.HashSet<>();
    /** What Core's activity names for a resident, empty when it cannot be read. */
    private java.util.function.Function<ActorId, java.util.Optional<ai.epic.core.api.actor.ActorActivity>> activity =
        actorId -> java.util.Optional.empty();
    /** Another walk a swimmer is under at rest, where its body stood when it last moved, and when. */
    private final Map<ActorId, Followed> followed = new HashMap<>();

    /**
     * Creates the owner.
     *
     * @param navigation Core navigation, for the walk home
     * @param release ends a resident's patrol or work before its walk
     * @param surface the height of the ground, for the end of each leg
     * @param wayUp for a resident standing in its village's quarry below the pit, where it stands next on its way out
     * @param logger plugin logger
     */
    public VillagerCallHome(
        final NavigationService navigation, final Consumer<ActorId> release, final Surface surface,
        final java.util.function.Function<VillagerResidentView, java.util.Optional<org.bukkit.Location>> wayUp, final Logger logger
    ) {
        this.wayUp = Objects.requireNonNull(wayUp, "wayUp");
        this.surface = Objects.requireNonNull(surface, "surface");
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.release = Objects.requireNonNull(release, "release");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Lets the call home at rest read what Core has a swimmer doing (Minds, 2026-11-13: guards wading on patrol were
     * refused a walk every few minutes, which was expected and only noise).
     *
     * @param activity Core's {@code actors().activity}, empty when not read
     */
    public void activity(final java.util.function.Function<ActorId, java.util.Optional<ai.epic.core.api.actor.ActorActivity>> activity) {
        this.activity = Objects.requireNonNull(activity, "activity");
    }

    /**
     * Has a resident down a quarry whose stair has a missing tread wait for the tread instead of climbing: no walk
     * passes the two-block rise, and the quarry needs the resident free to put the tread back.
     *
     * @param stairBroken whether the stair of the resident's village's quarry has a missing tread now
     */
    public void standAsideFor(final java.util.function.Predicate<VillagerResidentView> stairBroken) {
        this.stairBroken = Objects.requireNonNull(stairBroken, "stairBroken");
    }

    /**
     * Ends finished walks and starts one for each starving resident far from home.
     *
     * @param currentTick server tick
     * @param capture the latest capture
     * @param starving residents that starve and carry no food
     * @param alarmed villages whose alarm is up
     * @param busy residents another owner drives now
     */
    public void tick(
        final long currentTick, final VillagerResidentCapture capture, final Set<ActorId> starving, final Set<String> alarmed,
        final Set<ActorId> busy
    ) {
        if (!capture.complete()) {
            return;
        }
        for (Map.Entry<ActorId, NavigationRequestId> walk : Map.copyOf(this.walks).entrySet()) {
            final VillagerResidentView view = capture.byActor(walk.getKey()).orElse(null);
            final java.util.Optional<ai.epic.core.api.navigation.NavigationStatus> read = this.navigation.status(walk.getValue()).value();
            final NavigationState state = read.map(status -> status.state()).orElse(null);
            final boolean ended = state == null || state == NavigationState.ARRIVED || state == NavigationState.FAILED
                || state == NavigationState.CANCELLED;
            if (ended || view == null || !starving.contains(walk.getKey()) || alarmed.contains(view.villageKey())) {
                if (!ended) {
                    this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, walk.getKey(), walk.getValue());
                }
                this.walks.remove(walk.getKey());
                if (state == NavigationState.ARRIVED) {
                    this.failures.remove(walk.getKey());
                } else {
                    this.retryTick.put(walk.getKey(), currentTick + (this.climbing.contains(walk.getKey()) ? STAIR_RETRY_TICKS : RETRY_TICKS));
                    if (state == NavigationState.FAILED) {
                        this.failed(walk.getKey(), view);
                    }
                }
                this.logger.info("The walk home of starving " + (view == null ? walk.getKey().toString() : view.resident().identityName())
                    + " ended: " + (state == null ? "no status" : state.name().toLowerCase(java.util.Locale.ROOT))
                    + read.filter(status -> state != NavigationState.ARRIVED).map(status -> " (" + status.detailCode() + ")").orElse("")
                    // Each leg of the way ends so; where it stands says whether this was a leg or home (live 2026-11-13: ten
                    // such lines in ten minutes for one miner read as a loop).
                    + (view == null || view.position() == null ? "" : ", at " + view.position().getBlockX() + "," + view.position().getBlockY()
                        + "," + view.position().getBlockZ() + ", " + (int) Math.hypot(view.position().getX() - view.villageCenter().getX(),
                            view.position().getZ() - view.villageCenter().getZ()) + " blocks from its village's middle")
                    + ".");
            }
        }
        this.retryTick.keySet().retainAll(starving);
        this.failures.keySet().retainAll(starving);
        this.climbing.retainAll(starving);
        this.waiting.retainAll(starving);
        this.unloadedSaid.retainAll(starving);
        for (VillagerResidentView view : capture.residents()) {
            final ActorId actorId = view.actorId();
            if (!starving.contains(actorId) || this.walks.containsKey(actorId) || busy.contains(actorId) || view.position() == null
                || alarmed.contains(view.villageKey()) || currentTick < this.retryTick.getOrDefault(actorId, Long.MIN_VALUE)) {
                continue;
            }
            final double far = Math.hypot(view.position().getX() - view.villageCenter().getX(), view.position().getZ() - view.villageCenter().getZ());
            // Down in its village's quarry the way home begins up the stair it dug, however near the village is.
            final java.util.Optional<org.bukkit.Location> up = this.wayUp.apply(view);
            if (up.isPresent() && this.stairBroken.test(view)) {
                this.climbing.remove(actorId);
                if (this.waiting.add(actorId)) {
                    this.logger.info(view.resident().identityName() + " starves down its village's quarry and is not called up yet: its stair is "
                        + "broken (a tread missing or a cell closed), and it is left free to mend it.");
                }
                continue;
            }
            this.waiting.remove(actorId);
            if (up.isPresent()) {
                this.climbing.add(actorId);
            } else {
                this.climbing.remove(actorId);
            }
            if (far <= FAR_BLOCKS && up.isEmpty()) {
                continue;
            }
            this.release.accept(actorId);
            // One leg toward home, to the ground of a loaded chunk; the last leg to the middle.
            final double part = LEG_BLOCKS / far;
            final int legX = (int) Math.floor(view.position().getX() + (view.villageCenter().getX() - view.position().getX()) * part);
            final int legZ = (int) Math.floor(view.position().getZ() + (view.villageCenter().getZ() - view.position().getZ()) * part);
            final boolean leg = up.isEmpty() && far > LEG_BLOCKS + ARRIVAL_BLOCKS;
            final java.util.OptionalInt legY = leg ? this.surface.standY(view.world(), legX, legZ) : java.util.OptionalInt.empty();
            // No walk into ground Core has no data for (live 2026-11-13: with nobody near, the leg's ground was not loaded,
            // the walk was asked to the village's middle 74 blocks off across water instead, Core could plan none of it,
            // and the resident drowned where it swam). It waits and asks again.
            if (up.isEmpty() && (leg ? legY.isEmpty() : this.surface.standY(view.world(), view.villageCenter().getBlockX(),
                view.villageCenter().getBlockZ()).isEmpty())) {
                this.retryTick.put(actorId, currentTick + RETRY_TICKS);
                if (this.unloadedSaid.add(actorId)) {
                    this.logger.info(view.resident().identityName() + " starves " + (int) far + " blocks from home and is not called back yet: the ground "
                        + "toward its village is not loaded, and no walk is asked into it.");
                }
                continue;
            }
            this.unloadedSaid.remove(actorId);
            final ApiResult<NavigationRequestId> submitted = this.navigation.submit(new NavigationRequest(
                VillagerOwnership.PLUGIN_KEY, actorId, up.isPresent() ? VillagerWorldPositions.of(up.orElseThrow()) : legY.isPresent()
                    ? VillagerWorldPositions.of(new org.bukkit.Location(view.world(), legX + 0.5D, legY.getAsInt(), legZ + 0.5D))
                    : VillagerWorldPositions.of(view.villageCenter()),
                NavigationPriority.ROUTINE, NavigationMode.PHYSICAL, HOME_ROUTE,
                up.isPresent() ? STAIR_ARRIVAL : legY.isPresent() ? LEG_ARRIVAL : ARRIVAL, GroundGait.WALK
            ));
            if (submitted.value().isEmpty()) {
                this.retryTick.put(actorId, currentTick + (up.isPresent() ? STAIR_RETRY_TICKS : RETRY_TICKS));
                this.failed(actorId, view);
                this.logger.info(view.resident().identityName() + " starves " + (int) far + " blocks from home; its walk home was refused: "
                    + submitted.code() + ".");
            } else {
                this.walks.put(actorId, submitted.value().orElseThrow());
                this.logger.info(view.resident().identityName() + " starves " + (int) far + " blocks from home with nothing to eat and is called back to its village"
                    + up.map(step -> ", first up its quarry's stair to " + step.getBlockX() + "," + step.getBlockY() + "," + step.getBlockZ()).orElse("") + ".");
            }
        }
    }

    /** Counts a walk that failed or was refused, and says once when the resident cannot get home. */
    /**
     * Sees swimmers through while the villages rest (Minds, 2026-11-13): at rest no owner runs, so a walk that failed
     * with its resident in the water was asked again by nobody, and she drowned. Each pass at rest this ends the
     * walks home that have ended in Core and, for every resident standing in water whom no walk of this owner has,
     * starving or not and whoever sent it there, asks one leg toward its village as {@link #tick} would, to loaded
     * ground only. It is looked at again every {@link #REST_RETRY_TICKS} until it stands on dry ground. Nothing is
     * cancelled, and nobody on dry ground is moved.
     *
     * @param currentTick server tick
     * @param capture the resident capture
     * @param inWater whether a resident stands in water now
     */
    public void seeSwimmersThrough(
        final long currentTick, final VillagerResidentCapture capture, final java.util.function.Predicate<VillagerResidentView> inWater
    ) {
        if (!capture.complete()) {
            return;
        }
        for (Map.Entry<ActorId, NavigationRequestId> walk : Map.copyOf(this.walks).entrySet()) {
            final NavigationState state = this.navigation.status(walk.getValue()).value().map(status -> status.state()).orElse(null);
            if (state == null || state == NavigationState.ARRIVED || state == NavigationState.FAILED || state == NavigationState.CANCELLED) {
                this.walks.remove(walk.getKey());
                this.retryTick.put(walk.getKey(), currentTick + REST_RETRY_TICKS);
            }
        }
        for (VillagerResidentView view : capture.residents()) {
            final ActorId actorId = view.actorId();
            if (view.position() == null || this.walks.containsKey(actorId) || !inWater.test(view)
                || currentTick < this.retryTick.getOrDefault(actorId, Long.MIN_VALUE)) {
                continue;
            }
            this.retryTick.put(actorId, currentTick + REST_RETRY_TICKS);
            if (this.underAnotherWalk(view, currentTick)) {
                continue;
            }
            final double far = Math.max(1.0D, Math.hypot(view.position().getX() - view.villageCenter().getX(),
                view.position().getZ() - view.villageCenter().getZ()));
            final boolean leg = far > LEG_BLOCKS + ARRIVAL_BLOCKS;
            final double part = LEG_BLOCKS / far;
            final int legX = (int) Math.floor(view.position().getX() + (view.villageCenter().getX() - view.position().getX()) * part);
            final int legZ = (int) Math.floor(view.position().getZ() + (view.villageCenter().getZ() - view.position().getZ()) * part);
            final java.util.OptionalInt legY = leg ? this.surface.standY(view.world(), legX, legZ)
                : this.surface.standY(view.world(), view.villageCenter().getBlockX(), view.villageCenter().getBlockZ());
            if (legY.isEmpty()) {
                // No ground toward home is loaded: nothing can be asked; Core keeps the body.
                continue;
            }
            final ApiResult<NavigationRequestId> submitted = this.navigation.submit(new NavigationRequest(
                VillagerOwnership.PLUGIN_KEY, actorId, leg
                    ? VillagerWorldPositions.of(new org.bukkit.Location(view.world(), legX + 0.5D, legY.getAsInt(), legZ + 0.5D))
                    : VillagerWorldPositions.of(view.villageCenter()),
                NavigationPriority.ROUTINE, NavigationMode.PHYSICAL, HOME_ROUTE, leg ? LEG_ARRIVAL : ARRIVAL, GroundGait.WALK
            ));
            final String where = view.position().getBlockX() + "," + view.position().getBlockY() + "," + view.position().getBlockZ();
            if (submitted.value().isEmpty()) {
                VillagerActivityLogger.plain(this.logger).info(view.resident().identityName() + " stands in the water at " + where
                    + " while the villages rest; its walk on toward home was refused: " + submitted.code() + ".");
            } else {
                this.walks.put(actorId, submitted.value().orElseThrow());
                VillagerActivityLogger.plain(this.logger).info(view.resident().identityName() + " stands in the water at " + where
                    + " while the villages rest and is walked on toward home, " + (int) far + " blocks off.");
            }
        }
    }

    /**
     * Whether a swimmer at rest is left to what Core already has it doing (Minds, 2026-11-13): a reflex is Core's, and a
     * walk that moves the body is followed, with nothing asked and nothing said. A walk under which the body has not moved
     * a block for {@link #STILL_TICKS} while it reads under way is cancelled as its owner, Villagers, and said once with
     * its state and detail; the call home then asks its own walk. A walk Core will not cancel stays followed, said once.
     */
    private boolean underAnotherWalk(final VillagerResidentView view, final long currentTick) {
        final ActorId actorId = view.actorId();
        final java.util.Optional<ai.epic.core.api.actor.ActorActivity> now = this.activity.apply(actorId);
        if (now.flatMap(ai.epic.core.api.actor.ActorActivity::reflex).isPresent()) {
            this.followed.remove(actorId);
            return true;
        }
        final java.util.Optional<NavigationRequestId> theirs = now.flatMap(ai.epic.core.api.actor.ActorActivity::navigation);
        if (theirs.isEmpty()) {
            this.followed.remove(actorId);
            return false;
        }
        final org.bukkit.Location at = view.position();
        final Followed last = this.followed.get(actorId);
        if (last == null || !last.request().equals(theirs.orElseThrow()) || Math.abs(at.getX() - last.x()) >= 1.0D
            || Math.abs(at.getY() - last.y()) >= 1.0D || Math.abs(at.getZ() - last.z()) >= 1.0D) {
            this.followed.put(actorId, new Followed(theirs.orElseThrow(), at.getX(), at.getY(), at.getZ(), currentTick, false));
            return true;
        }
        if (currentTick < last.sinceTick() + STILL_TICKS) {
            return true;
        }
        final java.util.Optional<ai.epic.core.api.navigation.NavigationStatus> status = this.navigation.status(last.request()).value();
        if (status.isEmpty() || status.orElseThrow().state() == NavigationState.ARRIVED || status.orElseThrow().state() == NavigationState.FAILED
            || status.orElseThrow().state() == NavigationState.CANCELLED) {
            // Ended in Core: the call home's own walk may be asked.
            this.followed.remove(actorId);
            return false;
        }
        final String where = at.getBlockX() + "," + at.getBlockY() + "," + at.getBlockZ();
        final String walk = "its walk " + last.request().value() + " (" + status.orElseThrow().state() + ", " + status.orElseThrow().detailCode() + ")";
        final ApiResult<ai.epic.core.api.navigation.NavigationStatus> cancelled = this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, actorId, last.request());
        if (cancelled.value().isEmpty()) {
            if (!last.said()) {
                this.followed.put(actorId, new Followed(last.request(), last.x(), last.y(), last.z(), last.sinceTick(), true));
                VillagerActivityLogger.plain(this.logger).info(view.resident().identityName() + " stands in the water at " + where
                    + " and has not moved a block in " + STILL_TICKS / 20L + " s under " + walk + ", which Core would not cancel ("
                    + cancelled.code() + "); it is followed.");
            }
            return true;
        }
        this.followed.remove(actorId);
        VillagerActivityLogger.plain(this.logger).info(view.resident().identityName() + " stands in the water at " + where + " and has not moved a block in "
            + STILL_TICKS / 20L + " s under " + walk + ": that walk is cancelled and it is walked on toward home.");
        return false;
    }

    /** Another walk a swimmer is under: its request, where the body stood when it last moved, since when, and whether a refused cancel was said. */
    private record Followed(NavigationRequestId request, double x, double y, double z, long sinceTick, boolean said) {
    }

    private void failed(final ActorId actorId, final VillagerResidentView view) {
        if (this.failures.merge(actorId, 1, Integer::sum) == WARN_FAILURES) {
            this.logger.warning("Starving " + (view == null ? actorId.toString() : view.resident().identityName()) + " cannot get home: "
                + WARN_FAILURES + " walks in a row failed or were refused; it is asked again every " + RETRY_TICKS / 20L + " seconds.");
        }
    }

    /** @return residents walking home, and those between two legs of a quarry's stair */
    public Set<ActorId> activeActorIds() {
        final Set<ActorId> active = new java.util.HashSet<>(this.walks.keySet());
        active.addAll(this.climbing);
        return Set.copyOf(active);
    }

    /** Forgets every walk; one under way finishes in Core. */
    public void stop() {
        this.walks.clear();
        this.retryTick.clear();
        this.failures.clear();
        this.climbing.clear();
        this.waiting.clear();
    }

    /**
     * Whether a resident stands in water: water at its feet, or at the cell below them, in a loaded chunk; read for
     * {@link #seeSwimmersThrough}.
     *
     * @param view the resident
     * @return whether it stands in water
     */
    static boolean inWater(final VillagerResidentView view) {
        final org.bukkit.Location at = view.position();
        if (at == null || view.world() == null || !view.world().isChunkLoaded(at.getBlockX() >> 4, at.getBlockZ() >> 4)) {
            return false;
        }
        return view.world().getBlockAt(at.getBlockX(), at.getBlockY(), at.getBlockZ()).getType() == org.bukkit.Material.WATER
            || view.world().getBlockAt(at.getBlockX(), at.getBlockY() - 1, at.getBlockZ()).getType() == org.bukkit.Material.WATER;
    }
}
