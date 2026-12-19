package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerDailyPhase;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * Bundles a hill farmer's storehouse errands into its walk down in the morning and its walk up at dusk, so that a
 * day at a field far below or above its village's chests costs two climbs and not a hundred (Minds, 2026-11-13,
 * after three farmers of Greenhollow starved on a climb of seventy blocks; Core read that jumping, not work, spent
 * their food).
 *
 * <p>It decides for the host, each pass, and drives nobody. A <em>hill farmer</em> is an awake resident that farms
 * and whose village has a field cell or a plot being built more than {@link #LEVEL_BLOCKS} above or below its
 * chests ({@code levels}, {@code chestY}); flat villages are untouched. Such a farmer standing within
 * {@link #LEVEL_BLOCKS} of the chests' height is at home, and at its field once it stands more than
 * {@link #AWAY_BLOCKS} from it; in between it stays what it was (live 2026-11-13: a farmer walking about at five to
 * seven blocks from the chests' height began five rounds in three minutes).</p>
 *
 * <ul>
 * <li>At home it is on its {@link #morningRound}: field work and plot steps are withheld while the storehouse
 * serves its wishlist, until the storehouse found nothing more for it ({@code unservedAt}) or
 * {@link #ROUND_TICKS} have passed since it was first seen at home this stay. A stay begins anew whenever it comes
 * back up, so a farmer fetched home by day takes everything before it goes down again.</li>
 * <li>At its field no storehouse trip is started for it ({@link #noTrip}), unless it starves, or a need of its has
 * stood for {@link #STUCK_TICKS}: then one trip, which brings it home and so to a round.</li>
 * <li>What it harvests it carries: a farm session's deposit is put off ({@link #defersDeposit}) until the world's
 * day reaches {@link #EVENING_TICK}, when the deposit and the walk home are one climb, unless it carries
 * {@link #FULL_SURPLUS} surplus items or more. A harvest no session stored is stored when its stay at home
 * begins, awake or on its walk home ({@link #atHomeSince}, {@code VillagerHillHarvestStore}).</li>
 * </ul>
 *
 * <p>A stay's start and a trip allowed for a standing need are each logged once. Memory only; a restart begins every
 * stay anew. Server-thread only.</p>
 */
final class VillagerHillErrands {
    /** Blocks of height from its village's chests within which a farmer is at home, and beyond which a field makes a hill farmer. */
    static final int LEVEL_BLOCKS = 6;
    /** Blocks of height from its village's chests beyond which a farmer that was at home is at its field. */
    static final int AWAY_BLOCKS = 10;
    /** Ticks a round at home lasts at most. */
    static final long ROUND_TICKS = 600L;
    /** Ticks a need must have stood at the field before one storehouse trip is allowed. */
    static final long STUCK_TICKS = 1_200L;
    /** The world's day time from which a session's deposit is no longer put off: the walk up is the walk home. */
    static final long EVENING_TICK = 9_500L;

    /** Surplus items carried from which a deposit is no longer put off: about three stacks. */
    static final int FULL_SURPLUS = 192;

    private final java.util.logging.Logger logger;
    private final Map<ActorId, Long> stayStart = new HashMap<>();
    /** Residents whose one trip for a need that stood was said. */
    private final Set<ActorId> stuckSaid = new HashSet<>();

    /** @param logger where a round's start and a trip allowed for a standing need are said */
    VillagerHillErrands(final java.util.logging.Logger logger) {
        this.logger = java.util.Objects.requireNonNull(logger, "logger");
    }
    private final Map<ActorId, Long> needSince = new HashMap<>();
    private final Set<ActorId> morning = new HashSet<>();
    private final Set<ActorId> noTrip = new HashSet<>();
    private final Set<ActorId> atField = new HashSet<>();
    /** Hill farmers last known to be at their field; the others are at home. */
    private final Set<ActorId> away = new HashSet<>();
    /** The tick each hill farmer now at home, awake or walking home, was first seen there this stay. */
    private final Map<ActorId, Long> homeSince = new HashMap<>();

    /**
     * Reads where each hill farmer stands and decides its round and trips for this pass.
     *
     * @param currentTick server tick
     * @param capture the resident capture
     * @param chestY the height of a village's chests, by village key
     * @param levels the heights of a village's field cells and of the plot being built, by village key
     * @param starving residents that starve with nothing to eat, who are served wherever they stand
     * @param needs whether a resident's wishlist holds a need now
     * @param unservedAt the tick at which the storehouse last found nothing for a resident, or {@code Long.MIN_VALUE}
     */
    void tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final ToIntFunction<String> chestY,
        final Function<String, int[]> levels,
        final Set<ActorId> starving,
        final Predicate<ActorId> needs,
        final ToLongFunctionOfActor unservedAt
    ) {
        this.morning.clear();
        this.noTrip.clear();
        this.atField.clear();
        final Set<ActorId> seen = new HashSet<>();
        final Map<String, Boolean> hill = new HashMap<>();
        for (VillagerResidentView view : capture.residents()) {
            if (view.phase() == VillagerDailyPhase.SLEEPING || view.position() == null || !VillagerFarmWorkCoordinator.farms(view, capture)) {
                continue;
            }
            final int chests = chestY.applyAsInt(view.villageKey());
            if (!hill.computeIfAbsent(view.villageKey(), key -> java.util.Arrays.stream(levels.apply(key))
                .anyMatch(level -> Math.abs(level - chests) > LEVEL_BLOCKS))) {
                continue;
            }
            final ActorId actorId = view.actorId();
            seen.add(actorId);
            final int off = Math.abs(view.position().getBlockY() - chests);
            if (off > AWAY_BLOCKS) {
                this.away.add(actorId);
            } else if (off <= LEVEL_BLOCKS) {
                this.away.remove(actorId);
            }
            if (this.away.contains(actorId)) {
                this.homeSince.remove(actorId);
            } else {
                this.homeSince.putIfAbsent(actorId, currentTick);
            }
            if (view.phase() != VillagerDailyPhase.ACTIVE) {
                // On its walk home: where it stands is followed, so that a harvest brought up at evening is stored
                // ({@code VillagerHillHarvestStore}); rounds and trips are a waking farmer's.
                continue;
            }
            if (!this.away.contains(actorId)) {
                this.needSince.remove(actorId);
                this.stuckSaid.remove(actorId);
                if (!this.stayStart.containsKey(actorId)) {
                    this.logger.info(view.resident().identityName() + " is at its village's chests, " + Math.abs(view.position().getBlockY() - chests)
                        + " blocks from their height: it takes all it wishes for there before it goes to its field.");
                }
                final long since = this.stayStart.computeIfAbsent(actorId, ignored -> currentTick);
                if (currentTick - since < ROUND_TICKS && unservedAt.applyAsLong(actorId) < since) {
                    this.morning.add(actorId);
                }
                continue;
            }
            this.stayStart.remove(actorId);
            this.atField.add(actorId);
            if (needs.test(actorId)) {
                this.needSince.putIfAbsent(actorId, currentTick);
            } else {
                this.needSince.remove(actorId);
            }
            final boolean stuck = currentTick - this.needSince.getOrDefault(actorId, currentTick) >= STUCK_TICKS;
            if (!starving.contains(actorId) && !stuck) {
                this.noTrip.add(actorId);
            } else if (stuck && this.stuckSaid.add(actorId)) {
                this.logger.info(view.resident().identityName() + " at its field has lacked something it needs for " + STUCK_TICKS / 20L
                    + " seconds: one trip to the chests is allowed.");
            }
        }
        // Asleep, resting or gone: its next waking at home is a new stay.
        this.stayStart.keySet().retainAll(seen);
        this.needSince.keySet().retainAll(seen);
        this.stuckSaid.retainAll(seen);
        this.away.retainAll(seen);
        this.homeSince.keySet().retainAll(seen);
    }

    /**
     * @return hill farmers at home, awake or on their walk home, each with the tick this stay at home was first seen;
     *     a farmer that goes down to its field, sleeps or is gone begins a new stay when it is next seen at home
     */
    Map<ActorId, Long> atHomeSince() {
        return Map.copyOf(this.homeSince);
    }

    /** @return hill farmers at home whose storehouse round is not over: no field work and no plot step yet */
    Set<ActorId> morningRound() {
        return Set.copyOf(this.morning);
    }

    /** @return hill farmers at their field for whom no storehouse trip is to be started */
    Set<ActorId> noTrip() {
        return Set.copyOf(this.noTrip);
    }

    /**
     * @param actorId a farmer whose session would store its surplus now
     * @param dayTime the world's time of day
     * @param surplus how many surplus items it carries
     * @return whether that deposit is put off: a hill farmer at its field before {@link #EVENING_TICK} carrying
     *     less than {@link #FULL_SURPLUS}
     */
    boolean defersDeposit(final ActorId actorId, final long dayTime, final int surplus) {
        return this.atField.contains(actorId) && dayTime < EVENING_TICK && surplus < FULL_SURPLUS;
    }

    /** Forgets every stay. */
    void stop() {
        this.stayStart.clear();
        this.away.clear();
        this.stuckSaid.clear();
        this.needSince.clear();
        this.morning.clear();
        this.noTrip.clear();
        this.atField.clear();
        this.homeSince.clear();
    }

    /** A tick by resident. */
    @FunctionalInterface
    interface ToLongFunctionOfActor {
        /** @return the tick for a resident */
        long applyAsLong(ActorId actorId);
    }
}
