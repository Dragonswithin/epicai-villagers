package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.core.api.world.WorldActionState;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.plan.VillagerPlanBlocks;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Opens a bush for {@link VillagerForestWorkCoordinator}: a tree base whose log has a natural leaf on top and no open
 * side has the leaves of one side broken first, so the felling that follows can see the log and stand in the gap.
 *
 * <p>Live 2026-11-30 on the test server, Stonefield's forester Anna was refused 11 fellings in 21 minutes, each
 * {@code no_interaction_standpoint} at once, and the same bases again after every restart. Core read the saved blocks:
 * each is a vanilla jungle bush, a single jungle log with natural oak leaves ({@code persistent=false}) on its four
 * sides and above it, and Core's stand-point search needs a clear sight line to a face of the block being broken, as a
 * player does. the maintainer's tree rule (2026-11-17, "No trees should be excluded") keeps bushes in; so the forester opens one
 * side, an ordinary Core {@code BREAK_BLOCK} with approach (Core walks it to a stance that sees the leaf) for each leaf,
 * and the base, then in sight through that gap, is felled as any tree. A side is open when neither its cell beside the
 * log nor the cell above that holds a natural leaf: Core noted that at 811,70,581 the leaf above the opened side still
 * crosses every sight line from the grass beyond and leaves no head room in the gap. Of a bush with no open side, the
 * side nearest the forester whose two cells are each a natural leaf or open air is opened, its lower leaf first, one
 * break a turn; a bush with no such side is left to the felling and its refusal.</p>
 *
 * <p>{@link #sealingLeaf} reads loaded blocks through {@link Blocks} (block data with states, since only a natural
 * leaf counts: a leaf a player placed is {@code persistent=true} and is never broken here). {@link #open} submits the
 * break and remembers it per actor; {@link #poll} ends it from Core's receipt (broken), a {@code FAILED} or
 * {@code REVIEW_REQUIRED} status (failed), or {@link #TIMEOUT_TICKS} (cancelled, failed). Nothing is saved: a restart
 * forgets a running break, and the bush is simply judged again. Server thread only.</p>
 */
final class VillagerBushOpening {
    /** How long a leaf break may run, approach included, before it is cancelled. */
    static final long TIMEOUT_TICKS = 1_200L;
    private static final String PURPOSE = "villagers/forester-bush-leaf";
    private static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(2);
    private static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    /** Reads block data, with states, in loaded chunks; replaceable in tests. */
    interface Blocks {
        /** @return the block data, empty when the chunk is not loaded */
        Optional<String> blockData(World world, int x, int y, int z);

        /** @return the production reader over Paper blocks in loaded chunks */
        static Blocks paper() {
            return (world, x, y, z) -> world.isChunkLoaded(x >> 4, z >> 4)
                ? Optional.of(world.getBlockAt(x, y, z).getBlockData().getAsString()) : Optional.empty();
        }
    }

    /** A leaf break under way: whose, which tree it opens, which leaf, and since when. */
    record Opening(ActorId actor, VillagerTreeFellingIntent intent, BlockCoordinate leaf, String leafKey, UUID request,
                   long startedTick) {}

    /** How a leaf break ended. */
    enum End { RUNNING, BROKEN, FAILED }

    /** A finished or running break as {@link #poll} found it. */
    record Polled(Opening opening, End end, String code) {}

    private final WorldActionService worldActions;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final Map<ActorId, Opening> openings = new HashMap<>();
    private Blocks blocks = Blocks.paper();

    VillagerBushOpening(final WorldActionService worldActions, final Supplier<Instant> clock, final Logger logger) {
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** Replaces the block reader, for tests. */
    void blocks(final Blocks blocks) {
        this.blocks = Objects.requireNonNull(blocks, "blocks");
    }

    /**
     * @param data a block's data with states
     * @return whether it is a leaf block the world grew, not one a player placed
     */
    static boolean naturalLeaf(final String data) {
        return VillagerLeafEscape.leaf(VillagerPlanBlocks.key(data)) && data.contains("persistent=false");
    }

    /**
     * The next leaf to break to open a bush: a base with a natural leaf on top and no open side.
     *
     * @param world the base's world
     * @param base the felling base
     * @param fromX the forester's x, for the nearest side
     * @param fromZ the forester's z
     * @return the lower natural leaf of the openable side nearest the forester, or empty when the base is no bush, has
     *     an open side, has no side that can be opened, or a block is not loaded
     */
    Optional<BlockCoordinate> sealingLeaf(final World world, final BlockCoordinate base, final double fromX, final double fromZ) {
        if (!this.natural(world, base.x(), base.y() + 1, base.z())) {
            return Optional.empty();
        }
        final List<BlockCoordinate> openable = new ArrayList<>();
        for (int[] side : SIDES) {
            final int x = base.x() + side[0];
            final int z = base.z() + side[1];
            final Optional<String> beside = this.blocks.blockData(world, x, base.y(), z);
            final Optional<String> above = this.blocks.blockData(world, x, base.y() + 1, z);
            if (beside.isEmpty() || above.isEmpty()) {
                return Optional.empty();
            }
            final boolean leafBeside = naturalLeaf(beside.orElseThrow());
            final boolean leafAbove = naturalLeaf(above.orElseThrow());
            if (!leafBeside && !leafAbove) {
                return Optional.empty();
            }
            if ((leafBeside || air(beside.orElseThrow())) && (leafAbove || air(above.orElseThrow()))) {
                openable.add(new BlockCoordinate(x, leafBeside ? base.y() : base.y() + 1, z));
            }
        }
        return openable.stream().min(Comparator.comparingDouble((BlockCoordinate cell) -> {
            final double dx = cell.x() + 0.5D - fromX;
            final double dz = cell.z() + 0.5D - fromZ;
            return dx * dx + dz * dz;
        }).thenComparingInt(BlockCoordinate::x).thenComparingInt(BlockCoordinate::z));
    }

    private boolean natural(final World world, final int x, final int y, final int z) {
        return this.blocks.blockData(world, x, y, z).filter(VillagerBushOpening::naturalLeaf).isPresent();
    }

    private static boolean air(final String data) {
        return VillagerPlanBlocks.key(data).endsWith("air");
    }

    /**
     * Asks Core to break the leaf, walking the forester to a stance that sees it.
     *
     * @param view the forester
     * @param intent the felling the leaf opens the way for
     * @param leaf the leaf from {@link #sealingLeaf}
     * @param tick the server tick
     * @return the refusal code, or empty when the break was accepted
     */
    Optional<String> open(final VillagerResidentView view, final VillagerTreeFellingIntent intent, final BlockCoordinate leaf,
                          final long tick) {
        final String key = this.blocks.blockData(view.world(), leaf.x(), leaf.y(), leaf.z()).map(VillagerPlanBlocks::key)
            .orElse("minecraft:air");
        final UUID id = UUID.randomUUID();
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(id), view.actorId(), WorldActionKind.BREAK_BLOCK,
            VillagerWorldPositions.blockCenter(view.world(), leaf.x(), leaf.y(), leaf.z()), Optional.empty(), key,
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, view.resident().owner().ownerKey(),
                Set.of(WorldActionKind.BREAK_BLOCK), PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)),
            VillagerMutations.forBreak(1), true,
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()
        ));
        final String what = "Forester " + view.resident().identityName() + " opens the bush at " + at(intent.base())
            + " by breaking the " + key + " at " + at(leaf);
        if (submitted.value().isEmpty()) {
            this.logger.info(what + "; refused: " + submitted.code() + ".");
            return Optional.of(submitted.code());
        }
        this.openings.put(view.actorId(), new Opening(view.actorId(), intent, leaf, key, id, tick));
        this.logger.info(what + " (request " + id + ").");
        return Optional.empty();
    }

    /**
     * Ends the breaks Core has ended, or that ran past {@link #TIMEOUT_TICKS}, and reports every break.
     *
     * @param tick the server tick
     * @return each break: still running, or how it ended (an ended one is forgotten)
     */
    List<Polled> poll(final long tick) {
        final List<Polled> polled = new ArrayList<>();
        for (Opening opening : List.copyOf(this.openings.values())) {
            final WorldActionRequestId id = new WorldActionRequestId(opening.request());
            if (this.worldActions.receipt(id).value().isPresent()) {
                polled.add(this.end(opening, End.BROKEN, "broken"));
                continue;
            }
            final Optional<WorldActionState> state = this.worldActions.status(id).value().map(status -> status.state());
            if (state.filter(found -> found == WorldActionState.FAILED || found == WorldActionState.REVIEW_REQUIRED).isPresent()) {
                final String code = this.worldActions.status(id).value().map(status -> status.detailCode()).orElse("failed");
                polled.add(this.end(opening, End.FAILED, code));
            } else if (tick >= opening.startedTick() + TIMEOUT_TICKS) {
                this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY, id);
                polled.add(this.end(opening, End.FAILED, "timed_out"));
            } else {
                polled.add(new Polled(opening, End.RUNNING, "running"));
            }
        }
        return polled;
    }

    private Polled end(final Opening opening, final End end, final String code) {
        this.openings.remove(opening.actor());
        this.logger.info("Bush leaf " + at(opening.leaf()) + " for the tree at " + at(opening.intent().base())
            + (end == End.BROKEN ? " is broken; the tree is felled next." : " was not broken: " + code + "; that tree waits."));
        return new Polled(opening, end, code);
    }

    /** @return whether a leaf break of this actor runs */
    boolean opening(final ActorId actor) {
        return this.openings.containsKey(actor);
    }

    /**
     * Cancels an actor's running break, when another owner takes the forester or forestry stops.
     *
     * @param actor the forester
     */
    void cancel(final ActorId actor) {
        final Opening opening = this.openings.remove(actor);
        if (opening != null) {
            this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY, new WorldActionRequestId(opening.request()));
        }
    }

    /** Cancels every running break. */
    void stop() {
        for (ActorId actor : List.copyOf(this.openings.keySet())) {
            this.cancel(actor);
        }
    }

    private static String at(final BlockCoordinate cell) {
        return cell.x() + "," + cell.y() + "," + cell.z();
    }
}
