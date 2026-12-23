package ai.epic.villagers.runtime;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.NavigationFailureReason;
import ai.epic.core.api.navigation.NavigationStatus;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.Location;

/**
 * Tells a resident cut off from where a walk is to take it from one whose walk merely failed, and keeps its owners from
 * asking the same dry walk again and again (Minds, as director, 2026-11-15: Stonewatch's miner Patrick stood on a
 * lakeshore strip with a channel between him and his growing field, and the field watch asked the same walk seven times
 * in seven minutes, each one exploring the strip for a minute and coming no nearer).
 *
 * <p>An owner reports each of its walks that ends {@code FAILED} ({@link #failed}): one whose failure is a routing one
 * (Core's {@code NO_ROUTE}, {@code PLANNING_LIMIT} or {@code INCOMPLETE_WORLD_DATA}) and whose body ended no nearer its
 * goal than {@link #PROGRESS_BLOCKS} than where the first of the failed walks in a row began counts as cut off. A body
 * that only moves about its trap between the walks, swimming or retreating, thus gains nothing (live 2026-11-28 on
 * the test server: Hope, sealed under Firholt, ended each failed walk home more than four blocks nearer it after Core's retreat,
 * and was never read as cut off). An arrival or a new shelter
 * destination clears the previous route's failure and backoff. What follows is by the walk's {@link Purpose}:
 * a walk home, to shelter or to food is asked once more with
 * water allowed ({@link Verdict#WADE}, so the body may swim out, as the maintainer's rule has the stuck get out through the world:
 * Core's swim and its drowning guards carry it), and when that fails too, a dig out ({@link Verdict#DIG}: to the
 * nearest ground above the body, {@link VillagerDigOutGoal}, under Core's route mutation, API 2.68, breaking only
 * natural ground and placing only a carried plain block, never a block a player placed; the ordinary dry walk then
 * takes it on; Minds, as director, 2026-11-15: Sandwall's miner Valerie stood in the top of her own stair, two below the
 * ground beside it, for eight hours); one for work or free time never swims or digs. The next such failure, the
 * third of a walk home and the second of any other, backs off ({@link Verdict#BACK_OFF}): the owner asks nothing of that
 * purpose for {@link #FIRST_WAIT_TICKS}, doubled after each further one up to {@link #MAX_WAIT_TICKS} ({@link #mayAsk}), and
 * one line says the resident is cut off, where it stands and where it was going; a walk home asked again after its wait
 * digs at once. Nothing here moves a body. Memory only. Server-thread only.</p>
 */
final class VillagerCutOff {
    /** How much nearer its goal a failed walk must have brought its body for the failure to be no cut-off, in blocks. */
    static final double PROGRESS_BLOCKS = 4.0D;
    /** The first wait after a second cut-off: a minute. */
    static final long FIRST_WAIT_TICKS = 1_200L;
    /** The longest wait between two tries: ten minutes. */
    static final long MAX_WAIT_TICKS = 12_000L;
    private static final Set<NavigationFailureReason> ROUTING = EnumSet.of(
        NavigationFailureReason.NO_ROUTE, NavigationFailureReason.PLANNING_LIMIT, NavigationFailureReason.INCOMPLETE_WORLD_DATA);

    /** What a walk is for, which decides whether it may be asked with water. */
    enum Purpose {
        /** Home or bed. */
        HOME("its home", true),
        /** Out of the rain or an alarm. */
        SHELTER("shelter", true),
        /** Food. */
        FOOD("food", true),
        /** Work: a field, a tree, a plot. */
        WORK("its work", false),
        /** Free time: a stroll, an outing, a visit. */
        FREE_TIME("its free time", false);

        private final String words;
        private final boolean wades;

        Purpose(final String words, final boolean wades) {
            this.words = words;
            this.wades = wades;
        }

        /** @return what the walk is to, for a line */
        String words() {
            return this.words;
        }

        /** @return whether a walk for this may be asked once more with water allowed */
        boolean wades() {
            return this.wades;
        }
    }

    /** What an owner does after a failed walk. */
    enum Verdict {
        /** Nothing of a cut-off: the owner goes on as it would. */
        NONE,
        /** Ask the same walk once more with water allowed. */
        WADE,
        /** Ask the same walk once more with digging allowed ({@link VillagerNavigationRequests#diggingOut}). */
        DIG,
        /** Ask nothing of this purpose until {@link #mayAsk} says so. */
        BACK_OFF
    }

    private record Key(ActorId actorId, Purpose purpose) {
    }

    private final Logger logger;
    /** Cut-off walks in a row, by resident and purpose. */
    private final Map<Key, Integer> cutOff = new HashMap<>();
    /** Where the first of a resident's failed walks in a row began, by purpose: what progress is measured from. */
    private final Map<Key, Location> origin = new HashMap<>();
    /** Until when nothing of a purpose is asked, and the last wait. */
    private final Map<Key, Long> until = new HashMap<>();
    private final Map<Key, Long> waited = new HashMap<>();

    /** @param logger where a cut-off resident is said */
    VillagerCutOff(final Logger logger) {
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * @param actorId the resident
     * @param purpose what the walk would be for
     * @param currentTick server tick
     * @return whether a walk for it may be asked now
     */
    boolean mayAsk(final ActorId actorId, final Purpose purpose, final long currentTick) {
        return currentTick >= this.until.getOrDefault(new Key(actorId, purpose), Long.MIN_VALUE);
    }

    /**
     * @param actorId the resident
     * @param purpose what the walk would be for
     * @param currentTick server tick
     * @return ticks until a walk for it may be asked again, 0 when it may be asked now ({@link #mayAsk})
     */
    long askedAgainIn(final ActorId actorId, final Purpose purpose, final long currentTick) {
        return this.mayAsk(actorId, purpose, currentTick) ? 0L : this.until.get(new Key(actorId, purpose)) - currentTick;
    }

    /**
     * @param actorId the resident
     * @param purpose what the walk is for
     * @return whether its next walk for it is to be asked with water allowed: a purpose that wades, after a cut-off
     */
    boolean wading(final ActorId actorId, final Purpose purpose) {
        return purpose.wades() && this.cutOff.getOrDefault(new Key(actorId, purpose), 0) == 1;
    }

    /**
     * @param actorId the resident
     * @param purpose what the walk is for
     * @return whether its next walk for it is to be asked with digging allowed: a purpose that wades, after a walk with
     *     water allowed was cut off too, and every walk of it after a wait
     */
    boolean digging(final ActorId actorId, final Purpose purpose) {
        return purpose.wades() && this.cutOff.getOrDefault(new Key(actorId, purpose), 0) >= 2;
    }

    /**
     * Reads a walk that ended {@code FAILED}.
     *
     * @param name the resident's name, for the line
     * @param actorId the resident
     * @param purpose what the walk was for
     * @param from where its body stood when it was asked
     * @param status Core's status of the ended walk: its failure, its goal and where the body is now
     * @param currentTick server tick
     * @return what the owner is to do
     */
    Verdict failed(
        final String name, final ActorId actorId, final Purpose purpose, final Location from, final NavigationStatus status,
        final long currentTick
    ) {
        final Key key = new Key(actorId, purpose);
        final WorldPosition goal = status.target();
        final Optional<WorldPosition> at = status.currentPosition();
        final boolean routing = status.failure().filter(ROUTING::contains).isPresent();
        final Location start = this.origin.getOrDefault(key, from);
        final double gained = at.map(now -> distance(start.getX(), start.getY(), start.getZ(), goal)
            - distance(now.x(), now.y(), now.z(), goal)).orElse(0.0D);
        if (!routing || gained >= PROGRESS_BLOCKS) {
            if (this.cutOff.remove(key) != null) {
                this.logger.info(name + "'s failed walk to " + purpose.words + " is not counted as cut off ("
                    + status.failure().map(Enum::name).orElse("no typed reason") + ", " + Math.round(gained) + " blocks nearer); its count starts again.");
            }
            this.origin.remove(key);
            return Verdict.NONE;
        }
        this.origin.putIfAbsent(key, from.clone());
        final int times = this.cutOff.merge(key, 1, Integer::sum);
        if (times == 1) {
            return purpose.wades() ? Verdict.WADE : Verdict.NONE;
        }
        if (times == 2 && purpose.wades()) {
            this.logger.info(name + " found no way to " + purpose.words + " on foot or swimming (" + Math.round(gained)
                + " blocks nearer in 2 walks); it is asked to dig out.");
            return Verdict.DIG;
        }
        final WorldPosition stands = at.orElse(ai.epic.villagers.core.VillagerWorldPositions.of(from));
        this.backOff(key, currentTick, name + " is cut off at " + block(stands.x()) + "," + block(stands.y()) + "," + block(stands.z())
            + " from " + purpose.words + " at " + block(goal.x()) + "," + block(goal.y()) + "," + block(goal.z()) + ": "
            + (purpose.wades() ? "no way there on foot, swimming or digging" : "no dry way there") + " came nearer in " + times
            + " walks");
        return Verdict.BACK_OFF;
    }

    /**
     * Reads a bed entry that failed while its body stood away from the bed, as a failed walk home: Core walks a body to
     * its bed itself, so at bedtime this is the only walk home a resident makes (live 2026-11-28 on the test server: Hope, sealed
     * under Firholt, failed three bed entries a night and never reached the dig out). Progress is measured as for a walk,
     * from where the first failed walk in a row began; Core's typed reason is not read, since a failed entry has none here.
     *
     * @param name the resident's name, for the line
     * @param actorId the resident
     * @param at where its body stands now
     * @param bed where its bed is
     * @param currentTick server tick
     * @return what the owner is to do, as for {@link #failed}
     */
    Verdict bedEntryFailed(final String name, final ActorId actorId, final Location at, final Location bed, final long currentTick) {
        final Key key = new Key(actorId, Purpose.HOME);
        final Location start = this.origin.getOrDefault(key, at);
        final double gained = start.distance(bed) - at.distance(bed);
        if (gained >= PROGRESS_BLOCKS) {
            if (this.cutOff.remove(key) != null) {
                this.logger.info(name + "'s failed bed entry is not counted as cut off (" + Math.round(gained)
                    + " blocks nearer its bed); its count starts again.");
            }
            this.origin.remove(key);
            return Verdict.NONE;
        }
        this.origin.putIfAbsent(key, at.clone());
        final int times = this.cutOff.merge(key, 1, Integer::sum);
        if (times == 1) {
            return Verdict.WADE;
        }
        if (times == 2) {
            this.logger.info(name + " found no way to its bed on foot or swimming (" + Math.round(gained)
                + " blocks nearer in 2 tries); it is asked to dig out.");
            return Verdict.DIG;
        }
        this.backOff(key, currentTick, name + " is cut off at " + at.getBlockX() + "," + at.getBlockY() + "," + at.getBlockZ()
            + " from its bed at " + bed.getBlockX() + "," + bed.getBlockY() + "," + bed.getBlockZ()
            + ": no way there on foot, swimming or digging came nearer in " + times + " tries");
        return Verdict.BACK_OFF;
    }

    /**
     * Backs a purpose off at once, for a dig-out that has nowhere to dig to: no surface cell above the body in reach.
     *
     * @param name the resident's name, for the line
     * @param actorId the resident
     * @param purpose what the walk was for
     * @param at where the body stands
     * @param currentTick server tick
     */
    void nowhereToDig(final String name, final ActorId actorId, final Purpose purpose, final Location at, final long currentTick) {
        this.backOff(new Key(actorId, purpose), currentTick, name + " is cut off at " + at.getBlockX() + "," + at.getBlockY() + ","
            + at.getBlockZ() + " from " + purpose.words + ", and no ground to stand on lies within " + VillagerDigOutGoal.REACH_BLOCKS
            + " blocks across and " + VillagerDigOutGoal.RIM_BLOCKS + " above it to dig out to");
    }

    private void backOff(final Key key, final long currentTick, final String line) {
        final long wait = Math.min(MAX_WAIT_TICKS, this.waited.containsKey(key) ? this.waited.get(key) * 2L : FIRST_WAIT_TICKS);
        this.waited.put(key, wait);
        this.until.put(key, currentTick + wait);
        this.logger.info(line + "; it is asked again in " + wait / 20L + " s.");
    }

    /**
     * Forgets the previous route's failures and wait after arrival or reassignment to another destination.
     *
     * @param actorId the resident
     * @param purpose what the walk was for
     */
    void clear(final ActorId actorId, final Purpose purpose) {
        final Key key = new Key(actorId, purpose);
        this.cutOff.remove(key);
        this.origin.remove(key);
        this.until.remove(key);
        this.waited.remove(key);
    }

    private static double distance(final double x, final double y, final double z, final WorldPosition goal) {
        return Math.sqrt((x - goal.x()) * (x - goal.x()) + (y - goal.y()) * (y - goal.y()) + (z - goal.z()) * (z - goal.z()));
    }

    private static int block(final double coordinate) {
        return (int) Math.floor(coordinate);
    }
}
