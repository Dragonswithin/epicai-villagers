package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.core.api.world.MutationConstraints;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * The stages of {@code PLACE} requests (Villagers API 3.9), for {@link VillagerRequestRunner}'s staged loop: the player's
 * blocks are handed over first ({@code taking_blocks}); then the resident takes them in hand and Core places them one by
 * one in the cells {@link VillagerResidentRequests} fixed at acceptance ({@link #place}), walking it there
 * ({@code worldActions().submit}, {@code PLACE_BLOCK}; {@code placing}), each cell read again just before its block goes
 * ({@link #blocks}): still air or only what a placing replaces ({@link VillagerPlaceRule#REPLACED}) on solid ground, its
 * read key the one Core is told to expect, or the placing ends {@code place_cell_changed} and what is not placed goes back
 * by the ledger (Minds, as director, 2026-11-15, from villagers-review on 17efb8f: Core's own test is vanilla's, which
 * lets a block replace water, lava or fire); each end from
 * {@link VillagerWorkOutcomes}, a failure reading {@code place_failed_<code>} and a refusal as busy or for Core's pause
 * asked again for up to {@link VillagerRequestRunner#BUSY_LIMIT_TICKS}; done, {@code placed}. Each block Core reports placed
 * is discharged in the ledger ({@link VillagerObligations#usedOne}); what is not placed stays owed and goes back by the
 * ledger after the end ({@link #forget}). Memory only, keyed by request. Server-thread only.
 */
final class VillagerPlaceErrands implements VillagerStagedErrands {
    /** How long one placement is followed before it is cancelled, in ticks. */
    static final long PLACE_LIMIT_TICKS = VillagerStorehouse.TRANSFER_TIMEOUT_TICKS;
    private static final String PURPOSE = "villagers_place_for_player";
    private static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(10);

    private final InventoryService inventory;
    private final WorldActionService worldActions;
    private final VillagerWorkOutcomes outcomes;
    private final Supplier<Instant> clock;
    private final Map<VillagerRequestId, List<int[]>> cells = new HashMap<>();
    private final Map<VillagerRequestId, Placing> running = new HashMap<>();
    private VillagerObligations obligations;
    /** Reads a cell's block where loaded, for the check before each block; none set, each cell is taken for air. */
    private VillagerQuarrySites.Ground blocks;

    /** @param blocks reads a cell's block where its chunk is loaded */
    void blocks(final VillagerQuarrySites.Ground blocks) {
        this.blocks = Objects.requireNonNull(blocks, "blocks");
    }

    /** @param obligations the ledger each placed block is written to */
    void obligations(final VillagerObligations obligations) {
        this.obligations = Objects.requireNonNull(obligations, "obligations");
    }

    /**
     * @param inventory Core inventory, to take the block in hand and read what the resident carries
     * @param worldActions Core world actions, to place
     * @param outcomes placement ends from Core events
     * @param clock the time, for Core's authorization
     */
    VillagerPlaceErrands(
        final InventoryService inventory, final WorldActionService worldActions, final VillagerWorkOutcomes outcomes, final Supplier<Instant> clock
    ) {
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Records where an accepted placing's blocks go.
     *
     * @param requestId the request
     * @param where the cells, in order
     */
    void place(final VillagerRequestId requestId, final List<int[]> where) {
        this.cells.put(requestId, List.copyOf(where));
    }

    @Override
    public Next advance(
        final VillagerRequestId requestId, final VillagerResidentView resident, final VillagerResidentCapture capture,
        final VillagerRequestAction request, final long currentTick
    ) {
        final VillagerRequestAction.Place action = (VillagerRequestAction.Place) request;
        final List<int[]> where = this.cells.get(requestId);
        if (where == null) {
            return Next.failure(VillagerPlantRule.NO_PLACE);
        }
        final Placing placing = this.running.computeIfAbsent(requestId, id -> new Placing());
        if (!placing.taken) {
            return Next.exchange(List.of(), List.of(action.blocks()), false, "taking_blocks");
        }
        if (placing.action != null) {
            final Optional<VillagerWorkOutcomes.Outcome> end = this.outcomes.outcome(placing.action)
                .filter(outcome -> !"not_watched".equals(outcome.code()));
            if (end.isEmpty()) {
                if (currentTick - placing.since > PLACE_LIMIT_TICKS) {
                    this.settle(placing);
                    return Next.failure("place_timed_out");
                }
                return Next.working("placing");
            }
            this.outcomes.forget(placing.action);
            placing.action = null;
            if (!end.orElseThrow().completed()) {
                return Next.failure("place_failed_" + VillagerRequestRunner.code(end.orElseThrow().code()).replaceFirst("^world_action_failed_", ""));
            }
            placing.placed++;
            // Placed: the block it used is discharged, in the step Core reported it.
            if (this.obligations != null) {
                try {
                    this.obligations.usedOne(requestId, action.blocks().item());
                } catch (java.io.IOException failure) {
                    java.util.logging.Logger.getLogger(VillagerPlaceErrands.class.getName())
                        .warning("What placing " + requestId + " used was not written (" + failure.getMessage() + ").");
                }
            }
        }
        if (placing.placed >= where.size()) {
            return Next.done(VillagerPlaceRule.PLACED);
        }
        final int[] cell = where.get(placing.placed);
        String expected = "minecraft:air";
        if (this.blocks != null) {
            final Optional<String> here = this.blocks.key(resident.world(), cell[0], cell[1], cell[2]);
            final Optional<String> below = this.blocks.key(resident.world(), cell[0], cell[1] - 1, cell[2]);
            if (here.isEmpty() || below.isEmpty()) {
                return Next.working("placing");
            }
            if (!VillagerPlaceRule.REPLACED.contains(here.orElseThrow()) || VillagerPlaceRule.NO_GROUND.contains(below.orElseThrow())) {
                return Next.failure("place_cell_changed");
            }
            expected = here.orElseThrow();
        }
        if (!this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, resident.actorId(), Optional.of(action.blocks().item())).succeeded()) {
            return Next.failure("place_failed_not_in_hand");
        }
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()), resident.actorId(), WorldActionKind.PLACE_BLOCK,
            VillagerWorldPositions.blockCenter(resident.world(), cell[0], cell[1], cell[2]), Optional.of(action.blocks().item()), expected,
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, resident.resident().owner().ownerKey(), Set.of(WorldActionKind.PLACE_BLOCK),
                PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)),
            MutationConstraints.strictSingleBlock(), true, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()));
        if (submitted.value().isEmpty()) {
            if (submitted.outcome() == ApiOutcome.CONFLICT || VillagerMutations.paused(submitted.code())) {
                if (placing.busySince < 0L) {
                    placing.busySince = currentTick;
                }
                if (currentTick - placing.busySince <= VillagerRequestRunner.BUSY_LIMIT_TICKS) {
                    return Next.working("waiting_busy");
                }
            }
            return Next.failure("place_failed_" + VillagerRequestRunner.code(submitted.code()));
        }
        placing.busySince = -1L;
        placing.action = submitted.value().orElseThrow().value();
        placing.since = currentTick;
        this.outcomes.watch(placing.action);
        return Next.working("placing");
    }

    @Override
    public void exchanged(final VillagerRequestId requestId) {
        final Placing placing = this.running.get(requestId);
        if (placing != null) {
            placing.taken = true;
        }
    }

    @Override
    public void forget(final VillagerRequestId requestId, final ActorId resident) {
        this.cells.remove(requestId);
        final Placing placing = this.running.remove(requestId);
        if (placing != null) {
            this.settle(placing);
        }
    }

    private void settle(final Placing placing) {
        if (placing.action != null) {
            this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY, new WorldActionRequestId(placing.action));
            this.outcomes.forget(placing.action);
            placing.action = null;
        }
    }

    /** One placing's progress. */
    private static final class Placing {
        private boolean taken;
        private int placed;
        private UUID action;
        private long since;
        private long busySince = -1L;
    }
}
