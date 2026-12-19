package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.bukkit.Location;

/**
 * Has a resident whose body stands inside leaves break them with its own hands (Minds, 2026-11-13: a farmer
 * stood inside oak leaves at 721,70,1130, a hundred blocks from its bed, and 108 walks of hers failed in ten
 * minutes; the maintainer's rule for the stranded is that it "walks, swims or digs its way home" and nothing moves it).
 *
 * <p>Every {@link #CHECK_PERIOD_TICKS} the cells each resident's body touches are read: the body is 0.6 wide,
 * so the cells at x and z plus and minus {@link #HALF_WIDTH}, at feet and head height, at most eight. A resident
 * with a leaf block ({@link #leaf}) in one of them is {@link #standingActorIds standing in leaves}, which the
 * host keeps field work from, since a walk asked of it only fails. Once no other owner drives it, the first such
 * cell, feet before head, is broken by an ordinary {@code BREAK_BLOCK} with no approach: Core admits a break of
 * the cell the body stands in, the eyes being inside the block (Core, 2026-11-13). One block a request; the next
 * check finds the next. The break carries {@code naturalBlocksOnly} ({@link VillagerMutations#forBreak}): a leaf
 * a player placed is left ({@link VillagerMutations#PLAYER_PLACED_REST_TICKS}) and the resident stays where it
 * is, a leaf Core cannot judge yet is tried again after {@link VillagerMutations#PROVENANCE_RETRY_TICKS}, and
 * any other failure rests the resident {@link #AFTER_FAILURE_TICKS}. Nothing but leaves is broken here, and
 * nothing walks the resident: with the leaves gone its other work does.</p>
 *
 * <p>Each break's start and end is logged with Core's request id. Memory only; server-thread only.</p>
 */
public final class VillagerLeafEscape {
    static final long CHECK_PERIOD_TICKS = 100L;
    /** Ticks a break may take before it is cancelled; leaves break by hand in about six. */
    static final long BREAK_TIMEOUT_TICKS = 400L;
    static final long AFTER_FAILURE_TICKS = 600L;
    /** Half the width of a body, in blocks. */
    static final double HALF_WIDTH = 0.3D;
    static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(5);
    static final String PURPOSE = "villagers_leaf_escape";

    /** Block key reads in loaded chunks. */
    @FunctionalInterface
    public interface Blocks {
        /** @return the block's namespaced key, empty when its chunk is not loaded */
        Optional<String> key(org.bukkit.World world, int x, int y, int z);
    }

    private final WorldActionService worldActions;
    private final VillagerWorkOutcomes outcomes;
    private final Blocks blocks;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final Map<ActorId, Break> breaking = new HashMap<>();
    private final Map<ActorId, Long> restUntil = new HashMap<>();
    /** Residents whose leaf a player placed, left standing while their rest lasts: the leaf escape will not break it. */
    private final java.util.Set<ActorId> playersLeaf = new java.util.HashSet<>();
    private final Set<ActorId> standing = new HashSet<>();
    private long nextCheckTick = Long.MIN_VALUE;

    /**
     * Creates the owner.
     *
     * @param worldActions Core world actions
     * @param outcomes world action ends learned from Core events
     * @param blocks block key reads
     * @param clock wall clock for authorization expiry
     * @param logger plugin logger
     */
    public VillagerLeafEscape(
        final WorldActionService worldActions,
        final VillagerWorkOutcomes outcomes,
        final Blocks blocks,
        final Supplier<Instant> clock,
        final Logger logger
    ) {
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.blocks = Objects.requireNonNull(blocks, "blocks");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Ends finished breaks and, once a check is due, has whoever stands in leaves break one.
     *
     * @param currentTick server tick
     * @param capture the capture every coordinator reads
     * @param busy residents another owner drives now
     */
    public void tick(final long currentTick, final VillagerResidentCapture capture, final Set<ActorId> busy) {
        for (Map.Entry<ActorId, Break> entry : Map.copyOf(this.breaking).entrySet()) {
            final Break breakNow = entry.getValue();
            final Optional<VillagerWorkOutcomes.Outcome> outcome = this.outcomes.outcome(breakNow.request());
            if (outcome.isEmpty() && currentTick < breakNow.startedTick() + BREAK_TIMEOUT_TICKS) {
                continue;
            }
            if (outcome.isEmpty()) {
                this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY, new WorldActionRequestId(breakNow.request()));
            }
            this.outcomes.forget(breakNow.request());
            this.breaking.remove(entry.getKey());
            final boolean broken = outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false);
            final String code = outcome.map(VillagerWorkOutcomes.Outcome::code).orElse("timed_out");
            if (broken) {
                this.logger.info(breakNow.who() + " broke the " + breakNow.what() + " it stood in at " + breakNow.where()
                    + " (request " + breakNow.request() + ").");
                continue;
            }
            final boolean players = VillagerMutations.playerPlaced(code);
            if (players) {
                this.playersLeaf.add(entry.getKey());
            }
            this.restUntil.put(entry.getKey(), currentTick + (players ? VillagerMutations.PLAYER_PLACED_REST_TICKS
                : VillagerMutations.notYet(code) ? VillagerMutations.PROVENANCE_RETRY_TICKS : AFTER_FAILURE_TICKS));
            this.logger.info(breakNow.who() + " did not break the " + breakNow.what() + " it stands in at " + breakNow.where() + ": " + code
                + (players ? "; a player placed it, so it stays and so does " + breakNow.who() : "") + " (request " + breakNow.request() + ").");
        }
        this.restUntil.values().removeIf(until -> until <= currentTick);
        this.playersLeaf.retainAll(this.restUntil.keySet());
        if (!capture.complete() || currentTick < this.nextCheckTick) {
            return;
        }
        this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        this.standing.clear();
        for (VillagerResidentView view : capture.residents()) {
            if (view.position() == null) {
                continue;
            }
            final Optional<int[]> cell = this.leafCell(view);
            if (cell.isEmpty()) {
                continue;
            }
            this.standing.add(view.actorId());
            if (!busy.contains(view.actorId()) && !this.breaking.containsKey(view.actorId()) && !this.restUntil.containsKey(view.actorId())) {
                this.breakLeaf(view, cell.orElseThrow(), currentTick);
            }
        }
    }

    /** The first cell the body touches that holds a leaf block, feet height before head height. */
    private Optional<int[]> leafCell(final VillagerResidentView view) {
        final Location at = view.position();
        final int feet = at.getBlockY();
        for (int y = feet; y <= feet + 1; y++) {
            for (double dx : new double[] {0.0D, -HALF_WIDTH, HALF_WIDTH}) {
                for (double dz : new double[] {0.0D, -HALF_WIDTH, HALF_WIDTH}) {
                    final int x = (int) Math.floor(at.getX() + dx);
                    final int z = (int) Math.floor(at.getZ() + dz);
                    if (this.blocks.key(view.world(), x, y, z).filter(VillagerLeafEscape::leaf).isPresent()) {
                        return Optional.of(new int[] {x, y, z});
                    }
                }
            }
        }
        return Optional.empty();
    }

    private void breakLeaf(final VillagerResidentView view, final int[] cell, final long currentTick) {
        final String what = this.blocks.key(view.world(), cell[0], cell[1], cell[2]).orElseThrow();
        final String where = cell[0] + "," + cell[1] + "," + cell[2];
        final String who = view.resident().identityName();
        final UUID id = UUID.randomUUID();
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(id), view.actorId(), WorldActionKind.BREAK_BLOCK,
            VillagerWorldPositions.blockCenter(view.world(), cell[0], cell[1], cell[2]), Optional.empty(), what,
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, view.resident().owner().ownerKey(),
                Set.of(WorldActionKind.BREAK_BLOCK), PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)),
            VillagerMutations.forBreak(1), false,
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()
        ));
        if (submitted.value().isEmpty()) {
            this.restUntil.put(view.actorId(), currentTick + (VillagerMutations.paused(submitted.code())
                ? VillagerMutations.PROVENANCE_RETRY_TICKS : AFTER_FAILURE_TICKS));
            this.logger.info(who + " stands in " + what + " at " + where + "; its break was refused: " + submitted.code() + ".");
            return;
        }
        this.outcomes.watch(id);
        this.breaking.put(view.actorId(), new Break(id, who, what, where, currentTick));
        this.logger.info(who + " stands in " + what + " at " + where + " and breaks it to get out (request " + id + ").");
    }

    /**
     * @param blockKey a block's namespaced key
     * @return whether it is a leaf block of any tree kind
     */
    static boolean leaf(final String blockKey) {
        return blockKey.endsWith("_leaves");
    }

    /** @return residents whose leaf a player placed, which the leaf escape leaves standing while their rest lasts */
    public Set<ActorId> leftForAPlayer() {
        return Set.copyOf(this.playersLeaf);
    }

    /** @return residents whose break of a leaf runs in Core */
    public Set<ActorId> activeActorIds() {
        return Set.copyOf(this.breaking.keySet());
    }

    /** @return residents the last check found with a leaf block in a cell their body touches, whoever drives them */
    public Set<ActorId> standingActorIds() {
        return Set.copyOf(this.standing);
    }

    /**
     * Cancels a resident's break because another owner has it now.
     *
     * @param actorId resident actor
     * @param currentTick server tick
     * @return true when a break was cancelled
     */
    public boolean preempt(final ActorId actorId, final long currentTick) {
        final Break breakNow = this.breaking.remove(actorId);
        if (breakNow == null) {
            return false;
        }
        this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY, new WorldActionRequestId(breakNow.request()));
        this.outcomes.forget(breakNow.request());
        return true;
    }

    /** Forgets every break; one already submitted finishes in Core. */
    public void stop() {
        this.breaking.values().forEach(breakNow -> this.outcomes.forget(breakNow.request()));
        this.breaking.clear();
        this.restUntil.clear();
        this.playersLeaf.clear();
        this.standing.clear();
        this.nextCheckTick = Long.MIN_VALUE;
    }

    private record Break(UUID request, String who, String what, String where, long startedTick) {
    }
}
