package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.core.api.navigation.NavigationFailureReason;
import ai.epic.core.api.navigation.NavigationState;
import ai.epic.core.api.navigation.StartExit;
import ai.epic.core.api.state.ActorPose;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Function;
import java.util.logging.Logger;
import org.bukkit.Location;

/**
 * Tells a resident trapped where it stands from one whose walks merely fail, and keeps every owner from asking it walks
 * that can only fail (Minds, 2026-11-14, as director, with core-scout: Raymond, crawling on a potted dead bush under a
 * slab, failed twelve walks, each a full planning attempt in Core, and was read as on a perch and given a drop walk;
 * a trap is reported and freed by hand, and no body breaks a fixture to get out).
 *
 * <p>{@link #onEvent} counts each resident's walks that end {@code FAILED} with Core's {@code NO_ROUTE},
 * {@code PLANNING_LIMIT} or {@code INCOMPLETE_WORLD_DATA} since one last arrived, leaving out a failure whose detail says
 * the goal's column holds no stance ({@link #BAD_GOAL}): that is a bad target, not a trapped body. A failure whose
 * {@code NavigationEnded.startExit} Core reads {@link StartExit#CERTIFIED} (API 2.121) is no trap's either: Core found a
 * way off where the body stood, so it clears the count and frees a trap as an arrival does. Every
 * {@link #CHECK_PERIOD_TICKS} each new failure is placed where the body stands at that check, and only failures in a row
 * from within {@link #SAME_START_BLOCKS} of one place count (villagers-scout and core-scout, 2026-11-14: Annette's two
 * failures came from different places, and a retreat had put her down on her bed under a low roof, where she crawled for
 * a moment). A resident is trapped in one of two ways:</p>
 * <ul>
 * <li>Crawling: {@link #FAILED_WALKS} such failures, and its body read {@link ActorPose#CRAWLING}
 * ({@code state().physical}) at two checks in a row. It is {@link #heldActorIds held} from every owner, the perch and
 * leaf exits included, and neither is asked for it ({@link #trappedActorIds}): a crawl niche is no perch, and its drop
 * walk costs health for nothing. The hole's way out still reads it, since it breaks only natural ground and leaves, never
 * a fixture (live 2026-11-15: Leon crawled in a leaf pocket an hour, held from every exit). Standing up frees it.</li>
 * <li>With no way off ({@link #NO_EXIT}): {@link #FAILED_WALKS} of the failures read {@link StartExit#NONE}, whatever its
 * pose (Minds, 2026-11-14, as director: Emma standing in a cauldron could not be told from Core's status before 2.121).
 * It is held from the errands, work and routine walks, but not from the hole, leaf and perch exits
 * ({@link #heldFromExitsActorIds}), which read the world themselves: a body in a pit, inside leaves or on a roof reads
 * {@code NONE} too, and their way out through the world is the one it has.</li>
 * </ul>
 * <p>One warning names a trapped resident and its place. It is held for a minute, then twice as long after each time it
 * is found trapped again where it was, at most {@link #MAX_WAIT_TICKS}. When the wait is over it is let try once: a
 * walk that fails again from the same place traps it again, a walk that arrives or one Core certified a way off for
 * frees it, and a body that has moved half a block is free at the next check. Core's {@code NONE} is evidence from one
 * request's planning, not a guarantee: a body behind a barricaded door reads it until the barricade is broken, which
 * the barricade owners still do, being held by no trap. Memory only. Server-thread only.</p>
 */
final class VillagerTrappedBodies {
    static final long CHECK_PERIOD_TICKS = 100L;
    /** Failed walks since one arrived before a crawling body is taken as trapped. */
    static final int FAILED_WALKS = 2;
    /** The first wait before a trapped body is let try again: a minute. */
    static final long FIRST_WAIT_TICKS = 1_200L;
    /** The longest wait between two tries of a body trapped where it stands: ten minutes. */
    static final long MAX_WAIT_TICKS = 12_000L;
    /** How far a body may stand from its trapped place and still be the same trap, in blocks. */
    static final double SAME_PLACE_BLOCKS = 0.5D;
    /** How near two failed walks' starts must lie to count as failures from one place, in blocks. */
    static final double SAME_START_BLOCKS = 0.25D;
    /** Core's detail for a goal whose column holds nowhere to stand: the target is at fault, not the body. */
    static final String BAD_GOAL = "goal_column_holds_no_stance";
    /** Core's evidence that a failed walk's planning judged every way off its start and certified none (API 2.121). */
    static final StartExit NO_EXIT = StartExit.NONE;
    private static final Set<NavigationFailureReason> TRAPPING = EnumSet.of(
        NavigationFailureReason.NO_ROUTE, NavigationFailureReason.PLANNING_LIMIT, NavigationFailureReason.INCOMPLETE_WORLD_DATA);

    private final Function<ActorId, Optional<ActorPose>> pose;
    private final Logger logger;
    /** Failed walks counted since the last check, not yet placed, and how many of them read {@link #NO_EXIT}. */
    private final Map<ActorId, Integer> fresh = new HashMap<>();
    private final Map<ActorId, Integer> freshNoExit = new HashMap<>();
    /** Failed walks in a row from one place, how many of them read {@link #NO_EXIT}, and that place. */
    private final Map<ActorId, Integer> failed = new HashMap<>();
    private final Map<ActorId, Integer> failedNoExit = new HashMap<>();
    private final Map<ActorId, Location> failedAt = new HashMap<>();
    /** Checks in a row at which the body was read crawling. */
    private final Map<ActorId, Integer> crawled = new HashMap<>();
    private final Map<ActorId, Trap> traps = new HashMap<>();
    private long nextCheckTick = Long.MIN_VALUE;

    /**
     * @param pose a resident's body pose as Core reads it, empty when it cannot be read
     * @param logger where a trap is said
     */
    VillagerTrappedBodies(final Function<ActorId, Optional<ActorPose>> pose, final Logger logger) {
        this.pose = Objects.requireNonNull(pose, "pose");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Counts a resident's walks that fail in a way a trapped body's do, and forgets them, and any trap, when one arrives.
     *
     * @param event a Core navigation event
     */
    void onEvent(final CoreEvent event) {
        if (event.actorId().isEmpty() || !(event.detail().orElse(null) instanceof CoreEventDetail.NavigationEnded ended)) {
            return;
        }
        final ActorId actorId = event.actorId().orElseThrow();
        if (ended.state() == NavigationState.ARRIVED) {
            this.forget(actorId, "a walk arrived");
        } else if (ended.state() == NavigationState.FAILED && ended.startExit().filter(StartExit.CERTIFIED::equals).isPresent()) {
            // Core found a way off where the body stood: whatever else made the walk fail, it is not trapped there.
            this.forget(actorId, "Core found a way off where it stood");
        } else if (ended.state() == NavigationState.FAILED && ended.failure().filter(TRAPPING::contains).isPresent()
            && !ended.detail().orElse("").contains(BAD_GOAL) && !event.code().contains(BAD_GOAL)) {
            this.fresh.merge(actorId, 1, Integer::sum);
            if (ended.startExit().filter(NO_EXIT::equals).isPresent()) {
                this.freshNoExit.merge(actorId, 1, Integer::sum);
            }
        }
    }

    private void forget(final ActorId actorId, final String why) {
        this.fresh.remove(actorId);
        this.freshNoExit.remove(actorId);
        this.failed.remove(actorId);
        this.failedNoExit.remove(actorId);
        this.failedAt.remove(actorId);
        final Trap freed = this.traps.remove(actorId);
        if (freed != null) {
            this.logger.info(freed.name() + " is out of its trap: " + why + ".");
        }
    }

    /**
     * Reads, once a check is due, whoever keeps failing to walk, and frees a trapped body that moved or stood up.
     *
     * @param currentTick server tick
     * @param capture the resident capture
     */
    void tick(final long currentTick, final VillagerResidentCapture capture) {
        if (currentTick < this.nextCheckTick) {
            return;
        }
        this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        for (VillagerResidentView view : capture.residents()) {
            final ActorId actorId = view.actorId();
            final Trap trap = this.traps.get(actorId);
            final boolean crawling = view.position() != null && this.pose.apply(actorId).filter(ActorPose.CRAWLING::equals).isPresent();
            final int streak = crawling ? this.crawled.merge(actorId, 1, Integer::sum) : 0;
            if (!crawling) {
                this.crawled.remove(actorId);
            }
            final Integer counted = this.fresh.remove(actorId);
            final int countedNoExit = Objects.requireNonNullElse(this.freshNoExit.remove(actorId), 0);
            if (counted != null && view.position() != null) {
                // Failures in a row from one place: one from elsewhere starts the count again from there.
                final Location last = this.failedAt.get(actorId);
                final boolean sameStart = last != null && last.getWorld() != null && last.getWorld().equals(view.position().getWorld())
                    && last.distanceSquared(view.position()) <= SAME_START_BLOCKS * SAME_START_BLOCKS;
                this.failed.put(actorId, (sameStart ? this.failed.getOrDefault(actorId, 0) : 0) + counted);
                this.failedNoExit.put(actorId, (sameStart ? this.failedNoExit.getOrDefault(actorId, 0) : 0) + countedNoExit);
                this.failedAt.put(actorId, view.position().clone());
            }
            if (trap != null && (view.position() == null || !same(trap.place(), view.position()) || trap.crawling() && !crawling)) {
                this.traps.remove(actorId);
                this.failed.remove(actorId);
                this.failedNoExit.remove(actorId);
                this.logger.info(trap.name() + " is out of its trap: it " + (trap.crawling() && !crawling ? "stands up again" : "has moved") + ".");
                continue;
            }
            final int failures = this.failed.getOrDefault(actorId, 0);
            final int noExit = this.failedNoExit.getOrDefault(actorId, 0);
            final boolean crawlTrap = crawling && streak >= 2 && failures >= FAILED_WALKS;
            if (trap == null && view.position() != null && (crawlTrap || noExit >= FAILED_WALKS)) {
                this.failed.remove(actorId);
                this.failedNoExit.remove(actorId);
                final Location place = view.position().clone();
                this.traps.put(actorId, new Trap(view.resident().identityName(), place, crawlTrap, 0, currentTick + FIRST_WAIT_TICKS));
                this.logger.warning(view.resident().identityName() + " is trapped at " + place.getBlockX() + "," + place.getBlockY() + ","
                    + place.getBlockZ() + ": " + (crawlTrap ? "it crawls there and " + failures + " walks from it failed in Core"
                        : noExit + " walks from it failed with Core finding no way off where it stands")
                    + ". Nobody is sent for it;" + (crawlTrap ? "" : " a way out of a hole, leaves or a perch may still be;")
                    + " it is let try again after " + FIRST_WAIT_TICKS / 1_200L + " minute(s), then less often, at once if it moves,"
                    + " and a player may free it.");
            } else if (trap != null && currentTick >= trap.untilTick() && counted != null) {
                // Let try and failed again from the same place: twice the wait, at most ten minutes, without another line.
                this.failed.remove(actorId);
                this.failedNoExit.remove(actorId);
                final int tries = trap.tries() + 1;
                this.traps.put(actorId, new Trap(trap.name(), trap.place(), trap.crawling(), tries,
                    currentTick + Math.min(MAX_WAIT_TICKS, FIRST_WAIT_TICKS << Math.min(tries, 8))));
            }
        }
        final Set<ActorId> seen = capture.residents().stream().map(VillagerResidentView::actorId).collect(java.util.stream.Collectors.toSet());
        this.traps.keySet().retainAll(seen);
        this.failed.keySet().retainAll(seen);
        this.failedNoExit.keySet().retainAll(seen);
        this.failedAt.keySet().retainAll(seen);
        this.crawled.keySet().retainAll(seen);
    }

    /**
     * @param currentTick server tick
     * @return residents trapped where they stand, either way, whose wait is not over: no errand, work or routine walk is
     *     asked of them
     */
    Set<ActorId> heldActorIds(final long currentTick) {
        return this.held(currentTick, false);
    }

    /**
     * @param currentTick server tick
     * @return residents trapped crawling whose wait is not over: not even a hole, leaf or perch exit has them
     */
    Set<ActorId> heldFromExitsActorIds(final long currentTick) {
        return this.held(currentTick, true);
    }

    /**
     * @return every resident trapped crawling, held or let try: no perch or hole exit is asked for it. One trapped with no
     *     way off is left out: the exits read the world and may yet walk it out of a hole or down from a perch.
     */
    Set<ActorId> trappedActorIds() {
        final Set<ActorId> crawling = new java.util.HashSet<>();
        this.traps.forEach((actorId, trap) -> {
            if (trap.crawling()) {
                crawling.add(actorId);
            }
        });
        return Set.copyOf(crawling);
    }

    /**
     * @param actorId a resident
     * @param currentTick server tick
     * @return how many ticks longer it is held where it is trapped, at most; empty for one not held
     */
    OptionalLong heldFor(final ActorId actorId, final long currentTick) {
        final Trap trap = this.traps.get(actorId);
        return trap == null || currentTick >= trap.untilTick() ? OptionalLong.empty() : OptionalLong.of(trap.untilTick() - currentTick);
    }

    private Set<ActorId> held(final long currentTick, final boolean crawlingOnly) {
        final Set<ActorId> held = new java.util.HashSet<>();
        this.traps.forEach((actorId, trap) -> {
            if (currentTick < trap.untilTick() && (trap.crawling() || !crawlingOnly)) {
                held.add(actorId);
            }
        });
        return Set.copyOf(held);
    }

    /** Forgets every count and trap. */
    void stop() {
        this.fresh.clear();
        this.freshNoExit.clear();
        this.failed.clear();
        this.failedNoExit.clear();
        this.failedAt.clear();
        this.crawled.clear();
        this.traps.clear();
        this.nextCheckTick = Long.MIN_VALUE;
    }

    private static boolean same(final Location trapped, final Location now) {
        return trapped.getWorld() != null && trapped.getWorld().equals(now.getWorld())
            && trapped.distanceSquared(now) <= SAME_PLACE_BLOCKS * SAME_PLACE_BLOCKS;
    }

    /** One trapped body: whose, where, whether crawling or with no way off, how often it was let try in vain, and until when it is held. */
    private record Trap(String name, Location place, boolean crawling, int tries, long untilTick) {
    }
}
