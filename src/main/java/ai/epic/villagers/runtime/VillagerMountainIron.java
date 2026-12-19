package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.ArrivalEnvelope;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.mining.VillagerMountainTripStore;
import ai.epic.villagers.mining.VillagerQuarryLayout;
import ai.epic.villagers.mining.VillagerMountainTripStore.Stage;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Sends a village's miner to dig iron in a mountain's side while the village needs iron ("High
 * ground, any biome", "Mountain first, y16 fallback", "Up to 512 blocks", "Tunnel into the side", and the same evening:
 * "they should walk to the mountain mine. Mine underground safe over night and walk back home with what they got in the
 * morning so they are not walking a long way at night").
 *
 * <p>While {@link VillagerIronWant} holds for a village ({@link #wantsIron}) and it knows no site whose tunnel goes on,
 * {@link VillagerMountainSites} looks for one at most once a game day, one village at a time; the found site, or the
 * day of a look that found none, is saved. With a site, the village's miner (by role, or the quarry's stand-in,
 * {@link VillagerQuarry#standInMiner}; {@link VillagerMountainMiners}) sets out by day, before {@link #SET_OUT_BEFORE},
 * when it is awake, off duty, free of every other owner ({@code busy}), not about to eat ({@link #mustEat}), in a village
 * not alarmed, with Core's breaking and pickup, and a pickaxe of stone or better (else it needs one, {@link #wishes}). A trip goes
 * {@code OUT} (one Core walk to the stand outside the mouth, {@link VillagerMountainWalks}), {@code MINING} by day,
 * {@code NIGHT} from {@link #NIGHT_FROM} until {@link #MORNING_FROM}, {@code HOME} (one Core walk to the village's
 * centre) and {@code STORING}, while the quarry stores what it brought in the village's chests by its
 * own deposit ({@link VillagerQuarry#storesOnly}); then it ends, and sets out again the same way while iron is still
 * wanted. At the tunnel {@link VillagerMountainTunnel} does the digging. At nightfall the miner, walked inside first
 * ({@code WalkIn}), shuts the mouth with carried blocks and digs on; in the morning it opens it and walks home. A tunnel
 * that ends by day sends the miner home at once; at night it waits for the morning. A night with no block to shut the
 * mouth with is spent inside all the same, said once.</p>
 *
 * <p>For the whole trip but its storing the miner is this owner's ({@link #activeActorIds}): other owners leave it, and
 * the daily rhythm sends it neither home nor to bed ({@link #away}; {@code VillagerDailyRhythmCoordinator#away}). Hunger
 * and alarm keep their owners: another owner taking the miner ({@link #preempt}, {@code busy}) only holds the trip; a
 * miner that must eat ends its trip, its shut mouth opened first, even at night; an alarm holds every step. A miner far
 * from its site in {@code MINING} or {@code NIGHT}, after a restart or a storm's shelter, walks back out by day and ends
 * its trip after {@link #SET_OUT_BEFORE}; one unseen for {@link #MISSING_TICKS} ends it. A walk out that fails
 * {@link #WALK_TRIES} times ends the site's tunnel. One line each is logged when a village's site is found or not found,
 * a trip sets out, the mouth is shut, it is opened, the miner is home to store, and the tunnel ends, with the reason.
 * The site, cursor, stage and shut mouth are saved in {@link VillagerMountainTripStore} on every change; walks, steps
 * and the vein are memory only, a walk asked again after a restart from the saved stage. Server-thread only.</p>
 */
final class VillagerMountainIron {
    static final long CHECK_PERIOD_TICKS = 40L;
    /** How long a walk out to the tunnel or home may run before it is cancelled: a 512-block walk takes minutes. */
    static final long WALK_TIMEOUT_TICKS = 12_000L;
    /** How long the short walk inside, to the shelter behind the mouth, may run. */
    static final long IN_WALK_TIMEOUT_TICKS = 1_200L;
    /** How long a walk down into a cave may take, building its drop, before it is cancelled. */
    static final long DESCENT_TIMEOUT_TICKS = 2_400L;
    static final long AFTER_FAILURE_TICKS = 600L;
    /** The day time after which no trip sets out, so the miner reaches its tunnel by daylight. */
    static final long SET_OUT_BEFORE = 9_000L;
    /** The day time from which the miner keeps to its tunnel for the night: sunset. */
    static final long NIGHT_FROM = 12_000L;
    /** The day time from which the night is over, a little after dawn, when sunlight has burnt the night's mobs. */
    static final long MORNING_FROM = 1_000L;
    /** How near the stand, or the last cell dug, a miner is at its tunnel, in blocks. */
    static final double NEAR_SITE_BLOCKS = 24.0D;
    /** How near the village's centre a miner walking home is home, in blocks. */
    static final double HOME_BLOCKS = 12.0D;
    /** How long the quarry has to store what a miner brought before the trip lets the miner go. */
    static final long STORE_TICKS = 6_000L;
    /** How long a miner on a trip may go unseen before its trip ends. */
    static final long MISSING_TICKS = 24_000L;
    /** Failed walks out to one site before its tunnel is given up. */
    static final int WALK_TRIES = 3;
    private static final ArrivalEnvelope HOME_ARRIVAL = new ArrivalEnvelope(8.0D, 4.0D, true);
    private static final Set<Stage> AWAY = Set.of(Stage.OUT, Stage.MINING, Stage.NIGHT, Stage.HOME);
    private static final long DAY_TICKS = 24_000L;
    private static final int[][] DIRECTIONS = {{1, 0}, {0, 1}, {-1, 0}, {0, -1}};

    private final VillagerMountainWalks walks;
    private final VillagerMountainMiners miners;
    private final VillagerMountainTunnel tunnel;
    private final VillagerMountainSites sites;
    private final VillagerMountainTripStore store;
    private final Logger logger;
    private Predicate<String> wantsIron = village -> false;
    /** The last reason each village's trip was said to wait, so a reason is logged once per change. */
    private final java.util.Map<String, String> waitSaid = new java.util.HashMap<>();
    private Predicate<ActorId> mustEat = actor -> false;
    /** Whether Core's survival reflexes have the miner, fighting or fleeing: in a cave, it was attacked there. */
    private Predicate<ActorId> attacked = actor -> false;
    private final Map<String, VillagerMountainTripStore.Trip> trips = new HashMap<>();
    private final Map<String, Long> restUntil = new HashMap<>();
    private final Map<String, Integer> walkFailures = new HashMap<>();
    private final Map<String, Long> storingSince = new HashMap<>();
    private final Map<String, Long> missingSince = new HashMap<>();
    /** Villages whose miner arrived inside its tunnel on the last walk in, trusted before the capture shows it. */
    private final Set<String> walkedIn = new HashSet<>();
    /** Villages whose miner arrived at its stand on the last walk out, trusted before the capture shows it. */
    private final Set<String> atSite = new HashSet<>();
    private final Set<String> openSaid = new HashSet<>();
    private Set<ActorId> away = Set.of();
    private Set<ActorId> storing = Set.of();
    private long nextCheckTick = Long.MIN_VALUE;

    /**
     * Creates the owner and reads the saved trips.
     *
     * @param walks the trips' Core walks
     * @param miners who goes, and what it carries
     * @param tunnel the Core work at the tunnel
     * @param sites the look for a site
     * @param store the saved trips
     * @param logger the activity logger
     */
    VillagerMountainIron(final VillagerMountainWalks walks, final VillagerMountainMiners miners, final VillagerMountainTunnel tunnel, final VillagerMountainSites sites,
        final VillagerMountainTripStore store, final Logger logger) {
        this.walks = Objects.requireNonNull(walks, "walks");
        this.miners = Objects.requireNonNull(miners, "miners");
        this.tunnel = Objects.requireNonNull(tunnel, "tunnel");
        this.sites = Objects.requireNonNull(sites, "sites");
        this.store = Objects.requireNonNull(store, "store");
        this.logger = Objects.requireNonNull(logger, "logger");
        try {
            this.trips.putAll(store.load());
        } catch (IOException failure) {
            logger.warning("Village mountain iron trips not kept (" + failure.getMessage() + "); villages look for high ground again.");
        }
    }

    /** @param wantsIron whether a village, by key, needs iron its chests do not hold ({@link VillagerIronWant}) */
    void wantsIron(final Predicate<String> wantsIron) {
        this.wantsIron = Objects.requireNonNull(wantsIron, "wantsIron");
    }

    /** @param mustEat whether a resident starves or is at the hunger edge, whose owners have it before any trip */
    void mustEat(final Predicate<ActorId> mustEat) {
        this.mustEat = Objects.requireNonNull(mustEat, "mustEat");
    }

    /** @param attacked whether Core's survival reflexes have a resident now; a miner in a cave so taken runs back and seals it */
    void attacked(final Predicate<ActorId> attacked) {
        this.attacked = Objects.requireNonNull(attacked, "attacked");
    }

    /** @return the miners on a trip, from setting out to arriving home, as of the last pass */
    Set<ActorId> activeActorIds() {
        return this.away;
    }

    /** @return whether a resident is away on a trip, so the daily rhythm sends it neither home nor to bed */
    boolean away(final ActorId actorId) {
        return this.away.contains(actorId);
    }

    /** @return whether a resident is home from a trip and only stores what it brought, which the quarry does */
    boolean storing(final ActorId actorId) {
        return this.storing.contains(actorId);
    }

    /** @return the village's saved work, if it has any */
    Optional<VillagerMountainTripStore.Trip> trip(final String villageKey) {
        return Optional.ofNullable(this.trips.get(villageKey));
    }

    /**
     * Reports a miner's need for a pickaxe of stone or better while a trip waits on one.
     *
     * @param actorId a resident
     * @return the need, else empty
     */
    List<VillagerWish> wishes(final ActorId actorId) {
        return this.miners.wishes(actorId);
    }

    /**
     * Ends finished steps and, once a check is due, moves each village's trip on.
     *
     * @param currentTick server tick
     * @param capture the capture every coordinator reads
     * @param alarmed villages whose alarm is up
     * @param busy residents another owner drives now
     */
    void tick(final long currentTick, final VillagerResidentCapture capture, final Set<String> alarmed, final Set<ActorId> busy) {
        if (!capture.complete()) {
            return;
        }
        for (var entry : Map.copyOf(this.trips).entrySet()) {
            this.saved(entry.getKey(), entry.getValue(), this.tunnel.settle(entry.getKey(), entry.getValue(), currentTick));
        }
        this.walks.ended(currentTick).forEach(ended -> this.walked(ended, capture, currentTick));
        if (currentTick < this.nextCheckTick) {
            return;
        }
        this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        this.sites.poll().ifPresent(result -> this.found(result, capture));
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final String key = village.key();
            if (this.walks.walking(key) || this.tunnel.held(key, currentTick)
                || currentTick < this.restUntil.getOrDefault(key, Long.MIN_VALUE)) {
                continue;
            }
            final VillagerMountainTripStore.Trip trip = this.trips.getOrDefault(key, VillagerMountainTripStore.Trip.none(village.world().getUID()));
            if (trip.stage() == Stage.IDLE) {
                this.idle(key, trip, village, capture, alarmed, busy, currentTick);
                continue;
            }
            final Optional<VillagerResidentView> miner = trip.miner().flatMap(identity -> capture.residents().stream()
                .filter(view -> view.resident().identityId().equals(identity) && view.position() != null).findFirst());
            if (miner.isEmpty()) {
                if (currentTick - this.missingSince.computeIfAbsent(key, ignored -> currentTick) >= MISSING_TICKS) {
                    this.end(key, trip, "its miner has not been seen for a day");
                }
                continue;
            }
            this.missingSince.remove(key);
            this.onTrip(key, trip, village, miner.orElseThrow(), alarmed.contains(key), busy, currentTick);
        }
        this.away = this.onStages(capture, AWAY);
        this.storing = this.onStages(capture, Set.of(Stage.STORING));
    }

    /**
     * Cancels a miner's walk or step because another owner now has it; its trip waits where it is.
     *
     * @param actorId the miner
     * @param currentTick server tick
     * @return whether a walk or step was cancelled
     */
    boolean preempt(final ActorId actorId, final long currentTick) {
        final boolean step = this.tunnel.preempt(actorId);
        return this.walks.preempt(actorId) || step;
    }

    /** Cancels every walk and step; the saved trips stay. */
    void stop() {
        this.walks.stop();
        this.tunnel.stop();
        this.sites.stop();
        this.restUntil.clear();
        this.walkFailures.clear();
        this.storingSince.clear();
        this.missingSince.clear();
        this.walkedIn.clear();
        this.atSite.clear();
        this.openSaid.clear();
        this.miners.clear();
        this.waitSaid.clear();
        this.nextCheckTick = Long.MIN_VALUE;
    }

    private void idle(final String key, final VillagerMountainTripStore.Trip trip, final VillagerResidentCapture.Village village,
        final VillagerResidentCapture capture, final Set<String> alarmed, final Set<ActorId> busy, final long tick) {
        final World world = village.world();
        if (!this.wantsIron.test(key)) {
            this.miners.notWanted(key, capture);
            return;
        }
        if (!trip.digging()) {
            if (VillagerQuarryProgress.day(world) > trip.lookedDay() && this.sites.looking().isEmpty()) {
                this.sites.begin(key, world.getUID(), village.center().getBlockX(), village.center().getBlockZ(), trip.spent());
            }
            return;
        }
        final long time = world.getTime();
        final Optional<VillagerResidentView> found = this.miners.free(key, capture, busy, this.mustEat);
        final String waits = alarmed.contains(key) ? "the village is alarmed"
            : time < MORNING_FROM || time >= SET_OUT_BEFORE ? "it sets out only between day times " + MORNING_FROM + " and "
                + SET_OUT_BEFORE
            : found.isEmpty() ? "no miner is awake, free and fed"
            : !this.miners.equipped(found.orElseThrow().actorId()) ? found.orElseThrow().resident().identityName()
                + " carries no pickaxe of stone or better"
            : null;
        if (waits != null) {
            // Live 2026-11-30 on the test server: both villages found their sites and no trip set out, with nothing said why.
            if (!waits.equals(this.waitSaid.put(key, waits))) {
                this.logger.info("Village " + key + "'s mountain trip waits: " + waits + ".");
            }
            return;
        }
        this.waitSaid.remove(key);
        final VillagerResidentView miner = found.orElseThrow();
        final VillagerMountainTripStore.Site site = trip.site().orElseThrow();
        if (this.walk(key, miner, VillagerMountainWalks.Purpose.OUT, stand(world, site), VillagerNavigationRequests.BESIDE_ARRIVAL, tick)) {
            this.save(key, trip.staged(Stage.OUT, Optional.of(miner.resident().identityId())));
            this.logger.info("Miner " + miner.resident().identityName() + " of village " + key + " sets out for its mountain tunnel at "
                + site.standX() + "," + site.feetY() + "," + site.standZ() + ", " + (int) Math.round(Math.hypot(
                    site.standX() - miner.position().getX(), site.standZ() - miner.position().getZ()))
                + " blocks off: the village needs iron and its chests hold none.");
        }
    }

    private void onTrip(final String key, final VillagerMountainTripStore.Trip trip, final VillagerResidentCapture.Village village,
        final VillagerResidentView miner, final boolean alarmed, final Set<ActorId> busy, final long tick) {
        final World world = village.world();
        final boolean night = night(world.getTime());
        if (trip.stage() == Stage.STORING) {
            final long since = this.storingSince.computeIfAbsent(key, ignored -> tick);
            if (this.miners.mined(miner.actorId()) == 0 || tick - since >= STORE_TICKS) {
                this.storingSince.remove(key);
                this.save(key, trip.staged(Stage.IDLE, Optional.empty()));
            }
            return;
        }
        if (this.mustEat.test(miner.actorId())) {
            // A miner that must eat follows the hunger owners as at home; a shut mouth is opened first, its one way out.
            if (trip.sealed() && trip.site().isPresent() && !busy.contains(miner.actorId())) {
                this.opening(key, trip, miner, tick);
            } else if (!trip.sealed()) {
                this.end(key, trip, "its miner must eat");
            }
            return;
        }
        if (this.tunnel.visits().in(key) && !this.tunnel.visits().retreating(key) && this.attacked.test(miner.actorId())) {
            this.tunnel.visits().attacked(key);
            this.logger.info("Miner " + miner.resident().identityName() + " is attacked in village " + key
                + "'s cave and runs back to block the tunnel at the cave's start.");
        }
        if (busy.contains(miner.actorId()) || alarmed) {
            return;
        }
        if (trip.stage() == Stage.HOME) {
            if (miner.position().distance(village.center()) <= HOME_BLOCKS) {
                this.stored(key, trip, miner.resident().identityName(), miner.actorId());
            } else {
                this.walk(key, miner, VillagerMountainWalks.Purpose.HOME, village.center(), HOME_ARRIVAL, tick);
            }
            return;
        }
        final VillagerMountainTripStore.Site site = trip.site().orElse(null);
        if (site == null) {
            this.end(key, trip, "its village has no mountain site");
            return;
        }
        if (!this.atSite.remove(key) && !nearSite(miner, site, trip.next())) {
            if (night || world.getTime() >= SET_OUT_BEFORE && trip.stage() != Stage.OUT) {
                this.end(key, trip, "its miner is far from its tunnel with the day too far gone to walk there");
            } else {
                this.walk(key, miner, VillagerMountainWalks.Purpose.OUT, stand(world, site), VillagerNavigationRequests.BESIDE_ARRIVAL, tick);
            }
            return;
        }
        VillagerMountainTripStore.Trip present = trip;
        if (present.stage() == Stage.OUT || present.stage() == Stage.MINING && night) {
            present = this.save(key, present.staged(night ? Stage.NIGHT : Stage.MINING, present.miner()));
        }
        if (!night && present.sealed()) {
            this.opening(key, present, miner, tick);
            return;
        }
        if (present.stage() == Stage.NIGHT && !night) {
            this.home(key, present, miner, tick);
            return;
        }
        if (present.stage() == Stage.NIGHT && !present.sealed()) {
            this.shutting(key, present, miner, site, tick);
            return;
        }
        if (!present.digging()) {
            if (!night) {
                this.home(key, present, miner, tick);
            }
            return;
        }
        this.digOn(key, present, miner, tick);
    }

    /** Shuts the mouth for the night, walking the miner inside first; with no block to shut it, digs on in the open. */
    private void shutting(final String key, final VillagerMountainTripStore.Trip trip, final VillagerResidentView miner,
        final VillagerMountainTripStore.Site site, final long tick) {
        final VillagerMountainTunnel.Turn turn = this.tunnel.seal(key, trip, miner, this.inside(key, miner, site), tick);
        final VillagerMountainTripStore.Trip present = this.saved(key, trip, turn.trip());
        switch (turn.done()) {
            case VillagerMountainTunnel.Shut shut -> {
                this.save(key, present.shut(true));
                this.logger.info("Miner " + miner.resident().identityName() + " shuts the mouth of village " + key + "'s mountain tunnel at "
                    + site.standX() + "," + site.feetY() + "," + site.standZ() + " for the night and digs on inside.");
            }
            case VillagerMountainTunnel.WalkIn in -> this.walk(key, miner, VillagerMountainWalks.Purpose.IN,
                new Location(miner.world(), in.cell().x() + 0.5D, in.cell().y(), in.cell().z() + 0.5D),
                VillagerNavigationRequests.VILLAGE_ARRIVAL, tick);
            case VillagerMountainTunnel.Ended ended -> this.ended(key, present, ended.why());
            case VillagerMountainTunnel.Wait wait when VillagerMountainTunnel.NO_BLOCK.equals(wait.why())
                || VillagerMountainTunnel.CANNOT_SHUT.equals(wait.why()) -> {
                if (this.openSaid.add(key)) {
                    this.logger.info("Miner " + miner.resident().identityName() + " spends the night in village " + key
                        + "'s mountain tunnel with its mouth open: " + wait.why() + ".");
                }
                if (present.digging()) {
                    this.digOn(key, present, miner, tick);
                }
            }
            default -> { }
        }
    }

    /** The miner is home: the quarry stores what it brought. */
    private void stored(final String key, final VillagerMountainTripStore.Trip trip, final String who, final ActorId miner) {
        this.save(key, trip.staged(Stage.STORING, trip.miner()));
        this.logger.info("Miner " + who + " is home from village " + key + "'s mountain tunnel with " + this.miners.summary(miner)
            + " and stores it in the village's chests.");
    }

    private void digOn(final String key, final VillagerMountainTripStore.Trip trip, final VillagerResidentView miner, final long tick) {
        final VillagerMountainTunnel.Turn turn = this.tunnel.dig(key, trip, miner, tick);
        final VillagerMountainTripStore.Trip moved = this.saved(key, trip, turn.trip());
        switch (turn.done()) {
            case VillagerMountainTunnel.Ended ended -> this.ended(key, moved, ended.why());
            case VillagerMountainTunnel.Descend down -> {
                final Optional<String> refused = this.walks.descend(key, miner.actorId(), miner.resident().owner().ownerKey(),
                    new Location(miner.world(), down.landing().x() + 0.5D, down.landing().y(), down.landing().z() + 0.5D),
                    DESCENT_TIMEOUT_TICKS, tick);
                if (refused.isPresent()) {
                    this.restUntil.put(key, tick + AFTER_FAILURE_TICKS);
                    this.tunnel.visits().descentFailed(key);
                    this.logger.info("Miner " + miner.resident().identityName() + "'s walk down into village " + key
                        + "'s cave was refused: " + refused.orElseThrow() + ".");
                } else {
                    this.logger.info("Miner " + miner.resident().identityName() + " climbs down into village " + key + "'s cave to "
                        + down.landing().x() + "," + down.landing().y() + "," + down.landing().z() + ", placing blocks for a safe drop.");
                }
            }
            case VillagerMountainTunnel.Retreat back -> {
                final VillagerQuarryLayout.Cell shelter = moved.site().orElseThrow().cells().get(VillagerMountainTunnel.SHELTER_CELLS - 1);
                this.walk(key, miner, VillagerMountainWalks.Purpose.BACK,
                    new Location(miner.world(), shelter.x() + 0.5D, shelter.y(), shelter.z() + 0.5D),
                    VillagerNavigationRequests.VILLAGE_ARRIVAL, tick);
            }
            default -> { }
        }
    }

    private void opening(final String key, final VillagerMountainTripStore.Trip trip, final VillagerResidentView miner, final long tick) {
        final VillagerMountainTunnel.Turn turn = this.tunnel.open(key, trip, miner, tick);
        if (!(turn.done() instanceof VillagerMountainTunnel.Opened)) {
            return;
        }
        final VillagerMountainTripStore.Trip open = this.save(key, trip.shut(false));
        if (this.mustEat.test(miner.actorId())) {
            this.logger.info("Miner " + miner.resident().identityName() + " opens the mouth of village " + key
                + "'s mountain tunnel: it must eat.");
            this.end(key, open, "its miner must eat");
        } else if (trip.stage() == Stage.NIGHT) {
            this.logger.info("Miner " + miner.resident().identityName() + " opens the mouth of village " + key
                + "'s mountain tunnel in the morning and walks home with " + this.miners.summary(miner.actorId()) + ".");
            this.home(key, open, miner, tick);
        } else {
            // A mouth an earlier trip left shut, opened by day to dig on.
            this.logger.info("Miner " + miner.resident().identityName() + " opens the mouth of village " + key
                + "'s mountain tunnel to dig on.");
        }
    }

    private void home(final String key, final VillagerMountainTripStore.Trip trip, final VillagerResidentView miner, final long tick) {
        this.openSaid.remove(key);
        this.save(key, trip.staged(Stage.HOME, trip.miner()));
        this.walk(key, miner, VillagerMountainWalks.Purpose.HOME, miner.villageCenter(), HOME_ARRIVAL, tick);
    }

    private void ended(final String key, final VillagerMountainTripStore.Trip trip, final String why) {
        this.tunnel.forget(key);
        this.logger.info("Village " + key + "'s mountain tunnel ends at cut " + trip.next() + ": " + why + ".");
        this.save(key, trip);
    }

    /** Ends a trip early: the miner is let go where it stands, its shut mouth, if any, left to the next trip to open. */
    private void end(final String key, final VillagerMountainTripStore.Trip trip, final String why) {
        this.logger.info("Village " + key + "'s mountain trip ends: " + why + ".");
        this.missingSince.remove(key);
        this.openSaid.remove(key);
        this.save(key, trip.staged(Stage.IDLE, Optional.empty()));
    }

    private void found(final VillagerMountainSites.Result result, final VillagerResidentCapture capture) {
        final String key = result.villageKey();
        final VillagerMountainTripStore.Trip trip = this.trips.get(key);
        final VillagerResidentCapture.Village village = capture.villages().get(key);
        if (village == null && trip == null) {
            return;
        }
        final UUID world = trip != null ? trip.world() : village.world().getUID();
        final long day = village != null ? VillagerQuarryProgress.day(village.world()) : trip.lookedDay();
        final VillagerMountainTripStore.Trip base = trip != null ? trip : VillagerMountainTripStore.Trip.none(world);
        this.tunnel.forget(key);
        this.save(key, base.looked(result.site(), day));
        if (result.site().isPresent()) {
            final VillagerMountainTripStore.Site site = result.site().orElseThrow();
            this.logger.info("Village " + key + " finds high ground for iron: " + result.why() + "; its miner tunnels "
                + "ESWN".charAt(site.direction()) + " into the slope there.");
        } else {
            this.logger.info("Village " + key + " finds no high ground for iron within " + VillagerMountainSites.RADIUS + " blocks: "
                + result.why() + "; its quarry's y 16 branch digs for iron instead.");
        }
    }

    private boolean walk(final String key, final VillagerResidentView miner, final VillagerMountainWalks.Purpose purpose,
        final Location target, final ArrivalEnvelope arrival, final long tick) {
        final Optional<String> refused = this.walks.walk(key, miner.actorId(), purpose, target, arrival,
            purpose == VillagerMountainWalks.Purpose.IN || purpose == VillagerMountainWalks.Purpose.BACK ? IN_WALK_TIMEOUT_TICKS : WALK_TIMEOUT_TICKS, tick);
        refused.ifPresent(code -> {
            this.restUntil.put(key, tick + AFTER_FAILURE_TICKS);
            this.logger.info("Miner " + miner.resident().identityName() + "'s walk " + purpose.name().toLowerCase(java.util.Locale.ROOT)
                + " for village " + key + "'s mountain tunnel was refused: " + code + ".");
        });
        return refused.isEmpty();
    }

    /** Moves a trip on from a walk's end; the capture may still place the body on its way, so the arrival itself counts. */
    private void walked(final VillagerMountainWalks.Ended walk, final VillagerResidentCapture capture, final long tick) {
        final String key = walk.villageKey();
        final VillagerMountainTripStore.Trip trip = this.trips.get(key);
        if (walk.arrived()) {
            switch (walk.purpose()) {
                case OUT -> {
                    this.walkFailures.remove(key);
                    this.atSite.add(key);
                    if (trip != null && trip.stage() == Stage.OUT) {
                        this.save(key, trip.staged(Stage.MINING, trip.miner()));
                    }
                }
                case IN -> this.walkedIn.add(key);
                case DOWN -> this.tunnel.visits().descended(key);
                case BACK -> this.tunnel.visits().back(key);
                case HOME -> {
                    if (trip != null && trip.stage() == Stage.HOME) {
                        this.stored(key, trip, capture.byActor(walk.miner()).map(view -> view.resident().identityName())
                            .orElse(walk.miner().toString()), walk.miner());
                    }
                }
            }
            return;
        }
        this.restUntil.put(key, tick + AFTER_FAILURE_TICKS);
        if (walk.purpose() == VillagerMountainWalks.Purpose.DOWN) {
            this.tunnel.visits().descentFailed(key);
        }
        this.logger.info("Village " + key + "'s mountain trip walk " + walk.purpose().name().toLowerCase(java.util.Locale.ROOT)
            + " did not arrive: " + walk.code() + ".");
        if (walk.purpose() == VillagerMountainWalks.Purpose.OUT && trip != null && trip.digging() && !VillagerMutations.paused(walk.code())
            && this.walkFailures.merge(key, 1, Integer::sum) >= WALK_TRIES) {
            this.walkFailures.remove(key);
            this.ended(key, trip.tunnelEnded(), "its miner could not walk there " + WALK_TRIES + " times");
            if (!trip.sealed()) {
                this.end(key, this.trips.get(key), "its tunnel could not be reached");
            }
        }
    }

    /** Whether the miner stands inside the tunnel within reach of its mouth, or just walked there. */
    private boolean inside(final String key, final VillagerResidentView miner, final VillagerMountainTripStore.Site site) {
        if (this.walkedIn.remove(key)) {
            return true;
        }
        final int[] ahead = DIRECTIONS[site.direction()];
        final int dx = miner.position().getBlockX() - site.standX();
        final int dz = miner.position().getBlockZ() - site.standZ();
        final int along = dx * ahead[0] + dz * ahead[1];
        final int across = Math.abs(dx * ahead[1] - dz * ahead[0]);
        return along >= 2 && along <= 4 && across == 0 && Math.abs(miner.position().getBlockY() - site.feetY()) <= 1;
    }

    /**
     * Whether the miner is at its tunnel: near the stand, or near the last cell dug. Live 2026-12-01 on the test server, Lila shut
     * her mouth at 54,98,-1428 for the night while standing 26 blocks in at 80,98,-1428, and the trip ended at once as
     * "far from its tunnel", sending her home in the dark, where a mob killed her by her bed.
     */
    private static boolean nearSite(final VillagerResidentView miner, final VillagerMountainTripStore.Site site, final int next) {
        final List<VillagerQuarryLayout.Cell> cells = site.cells();
        final VillagerQuarryLayout.Cell face = next <= 0 ? null : cells.get(Math.min(next, cells.size()) - 1);
        return near(miner.position(), site.standX(), site.feetY(), site.standZ())
            || face != null && near(miner.position(), face.x(), face.y(), face.z());
    }

    private static boolean near(final Location at, final int x, final int y, final int z) {
        return Math.hypot(at.getX() - x - 0.5D, at.getZ() - z - 0.5D) <= NEAR_SITE_BLOCKS
            && Math.abs(at.getY() - y) <= NEAR_SITE_BLOCKS;
    }

    private static Location stand(final World world, final VillagerMountainTripStore.Site site) {
        return new Location(world, site.standX() + 0.5D, site.feetY(), site.standZ() + 0.5D);
    }

    /** Whether a day time is the night a miner spends in its tunnel. */
    static boolean night(final long dayTime) {
        final long time = Math.floorMod(dayTime, DAY_TICKS);
        return time >= NIGHT_FROM || time < MORNING_FROM;
    }

    /** The actors of the trips at these stages whose miners the capture holds. */
    private Set<ActorId> onStages(final VillagerResidentCapture capture, final Set<Stage> stages) {
        final Set<ActorId> found = new HashSet<>();
        this.trips.forEach((key, trip) -> {
            if (stages.contains(trip.stage()) && trip.miner().isPresent()) {
                capture.residents().stream().filter(view -> view.resident().identityId().equals(trip.miner().orElseThrow()))
                    .findFirst().ifPresent(view -> found.add(view.actorId()));
            }
        });
        return Set.copyOf(found);
    }

    /** Saves the work when a turn changed it. */
    private VillagerMountainTripStore.Trip saved(final String key, final VillagerMountainTripStore.Trip before,
        final VillagerMountainTripStore.Trip after) {
        return before.equals(after) ? after : this.save(key, after);
    }

    private VillagerMountainTripStore.Trip save(final String key, final VillagerMountainTripStore.Trip trip) {
        this.trips.put(key, trip);
        try {
            this.store.save(key, trip);
        } catch (IOException failure) {
            this.logger.warning("Could not save village " + key + "'s mountain iron trip: " + failure.getMessage());
        }
        return trip;
    }
}
