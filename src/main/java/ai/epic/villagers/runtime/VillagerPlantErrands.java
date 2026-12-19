package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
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
 * The stages of {@code PLANT} requests (Villagers API 3.7), for {@link VillagerRequestRunner}, which makes the exchanges
 * this owner asks for. The player's own sapling or seed is handed over first ({@code taking_seed}); the village's is
 * fetched from its chests through {@link VillagerStoreErrands} ({@code fetching_from_store}) and paid for at the player
 * ({@code exchanging}). Then the resident takes it in hand and Core plants it on the soil the player showed, walking it
 * there ({@code worldActions().submit}, {@code USE_ITEM_ON_BLOCK}, the soil's key expected; {@code planting}), the soil and
 * the cell above it read again just before ({@link #blocks}): still a soil the item grows on, its key the one Core is told
 * to expect, and above it only air or what a planting
 * replaces ({@link VillagerPlaceRule#REPLACED}), or the planting ends {@code plant_place_changed} and its item goes back by
 * the ledger (Minds, as director, 2026-11-15); its end
 * comes from {@link VillagerWorkOutcomes}, a failure reading {@code plant_failed_<code>}, a refusal as busy or for Core's
 * pause asked again for up to {@link VillagerRequestRunner#BUSY_LIMIT_TICKS}.
 *
 * <p>What the player handed over, and the store's sapling, are the ledger's ({@link VillagerObligations}): a planting Core
 * reports done discharges the one it used, the player's own first; what an end leaves owed (its item while carried, the
 * price unless the player ended it) goes back by the ledger, not from here ({@link #forget}). The place is the one
 * {@link VillagerResidentRequests} resolved when it accepted the request ({@link #place}). Memory only, keyed by request.
 * Server-thread only.</p>
 */
final class VillagerPlantErrands implements VillagerStagedErrands {
    /** How long Core's planting is followed before it is cancelled, in ticks. */
    static final long PLANT_LIMIT_TICKS = VillagerStorehouse.TRANSFER_TIMEOUT_TICKS;
    private static final String PURPOSE = "villagers_plant_for_player";
    private static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(10);

    private enum Stage { TAKING, FETCHING, PAYING, PLANTING }

    private final InventoryService inventory;
    private final WorldActionService worldActions;
    private final VillagerWorkOutcomes outcomes;
    private final VillagerStoreErrands store;
    private final Supplier<Instant> clock;
    /** Reads a cell's block where loaded, for the check before planting; none set, the place is taken as judged. */
    private VillagerQuarrySites.Ground blocks;

    /** @param blocks reads a cell's block where its chunk is loaded */
    void blocks(final VillagerQuarrySites.Ground blocks) {
        this.blocks = Objects.requireNonNull(blocks, "blocks");
    }
    private final Map<VillagerRequestId, VillagerPlantRule.Pointed> places = new HashMap<>();
    private final Map<VillagerRequestId, Planting> running = new HashMap<>();
    private VillagerObligations obligations;
    private java.util.logging.Logger logger = java.util.logging.Logger.getLogger(VillagerPlantErrands.class.getName());

    /**
     * @param obligations the ledger each planting's use is written to
     * @param logger where a use not written is said
     */
    void obligations(final VillagerObligations obligations, final java.util.logging.Logger logger) {
        this.obligations = Objects.requireNonNull(obligations, "obligations");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * @param inventory Core inventory, to take the item in hand and read what the resident carries
     * @param worldActions Core world actions, to plant
     * @param outcomes planting ends from Core events
     * @param store fetches the village's sapling or seed and puts it back
     * @param clock the time, for Core's authorization
     */
    VillagerPlantErrands(
        final InventoryService inventory, final WorldActionService worldActions, final VillagerWorkOutcomes outcomes,
        final VillagerStoreErrands store, final Supplier<Instant> clock
    ) {
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.store = Objects.requireNonNull(store, "store");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Records where an accepted planting goes.
     *
     * @param requestId the request
     * @param pointed the soil the player showed
     */
    void place(final VillagerRequestId requestId, final VillagerPlantRule.Pointed pointed) {
        this.places.put(requestId, Objects.requireNonNull(pointed, "pointed"));
    }

    /**
     * Advances a planting.
     *
     * @param requestId the request
     * @param resident the resident, as captured now
     * @param action the planting
     * @param currentTick server tick
     * @return what the runner does next
     */
    @Override
    public Next advance(
        final VillagerRequestId requestId, final VillagerResidentView resident, final VillagerResidentCapture capture,
        final VillagerRequestAction request, final long currentTick
    ) {
        final VillagerRequestAction.Plant action = (VillagerRequestAction.Plant) request;
        final VillagerPlantRule.Pointed at = this.places.get(requestId);
        if (at == null) {
            return Next.failure(VillagerPlantRule.NO_PLACE);
        }
        final boolean own = VillagerPlantRule.playersOwn(action.item(), action.playerGives());
        final Planting planting = this.running.computeIfAbsent(requestId, id -> new Planting(own ? Stage.TAKING : Stage.FETCHING));
        switch (planting.stage) {
            case TAKING -> {
                return Next.exchange(List.of(), action.playerGives(), false, "taking_seed");
            }
            case FETCHING -> {
                final VillagerStoreErrands.Progress fetched = this.store.fetch(requestId, resident, capture, List.of(new ExchangeLine(action.item(), 1)),
                    currentTick);
                if (fetched.step() == VillagerStoreErrands.Step.WORKING) {
                    return Next.working(fetched.code());
                }
                if (fetched.step() == VillagerStoreErrands.Step.FAILED) {
                    return Next.failure(fetched.code());
                }
                planting.stage = Stage.PAYING;
                return Next.exchange(List.of(), action.playerGives(), false, "exchanging");
            }
            case PAYING -> {
                return Next.exchange(List.of(), action.playerGives(), false, "exchanging");
            }
            case PLANTING -> {
                return this.plant(requestId, planting, resident, action.item(), at, currentTick);
            }
            default -> throw new IllegalStateException();
        }
    }

    /**
     * Notes that the exchange a planting asked for completed: the item, or the price, is the resident's now.
     *
     * @param requestId the request
     */
    @Override
    public void exchanged(final VillagerRequestId requestId) {
        final Planting planting = this.running.get(requestId);
        if (planting == null) {
            return;
        }
        if (planting.stage == Stage.TAKING) {
            planting.seedTaken = true;
        } else if (planting.stage == Stage.PAYING) {
            planting.paid = true;
        }
        planting.stage = Stage.PLANTING;
    }

    /** Forgets a planting at its end, planted or not, cancelling Core's planting and a fetch under way. */
    @Override
    public void forget(final VillagerRequestId requestId, final ActorId resident) {
        this.places.remove(requestId);
        final Planting planting = this.running.remove(requestId);
        if (planting != null) {
            this.settle(planting, resident);
        }
        this.store.forget(requestId);
    }

    private Next plant(
        final VillagerRequestId requestId, final Planting planting, final VillagerResidentView resident, final ItemKey item,
        final VillagerPlantRule.Pointed at, final long currentTick
    ) {
        if (planting.action != null) {
            final Optional<VillagerWorkOutcomes.Outcome> end = this.outcomes.outcome(planting.action)
                .filter(outcome -> !"not_watched".equals(outcome.code()));
            if (end.isEmpty()) {
                if (currentTick - planting.since > PLANT_LIMIT_TICKS) {
                    this.settle(planting, resident.actorId());
                    return Next.failure("plant_timed_out");
                }
                return Next.working("planting");
            }
            this.outcomes.forget(planting.action);
            planting.action = null;
            if (end.orElseThrow().completed()) {
                // Planted: the sapling or seed it used is discharged, the player's own first, in the step Core reported it.
                if (this.obligations != null) {
                    try {
                        this.obligations.usedOne(requestId, item);
                    } catch (java.io.IOException failure) {
                        this.logger.warning("What planting " + requestId + " used was not written (" + failure.getMessage() + ").");
                    }
                }
                return Next.done(VillagerPlantRule.PLANTED);
            }
            final String code = VillagerRequestRunner.code(end.orElseThrow().code()).replaceFirst("^world_action_failed_", "");
            return Next.failure("plant_failed_" + code);
        }
        String soilKey = at.blockKey();
        if (this.blocks != null) {
            final Optional<String> soil = this.blocks.key(resident.world(), at.x(), at.y(), at.z());
            final Optional<String> above = this.blocks.key(resident.world(), at.x(), at.y() + 1, at.z());
            if (soil.isEmpty() || above.isEmpty()) {
                return Next.working("planting");
            }
            // Still a soil it grows on, whatever kind (villagers-review on 5995838: grass turned to dirt is still soil).
            final boolean grows = VillagerCropKind.forSeed(item).isPresent() ? VillagerCropKind.FARMLAND.equals(soil.orElseThrow())
                : VillagerPlantRule.SAPLING_SOILS.contains(soil.orElseThrow());
            if (!grows || !VillagerPlaceRule.REPLACED.contains(above.orElseThrow())) {
                return Next.failure("plant_place_changed");
            }
            soilKey = soil.orElseThrow();
        }
        if (!this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, resident.actorId(), Optional.of(item)).succeeded()) {
            return Next.failure("plant_failed_not_in_hand");
        }
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()), resident.actorId(), WorldActionKind.USE_ITEM_ON_BLOCK,
            VillagerWorldPositions.blockCenter(resident.world(), at.x(), at.y(), at.z()), Optional.of(item), soilKey,
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, resident.resident().owner().ownerKey(),
                Set.of(WorldActionKind.USE_ITEM_ON_BLOCK), PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)),
            VillagerMutations.forAction(WorldActionKind.USE_ITEM_ON_BLOCK, soilKey), true,
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()));
        if (submitted.value().isEmpty()) {
            if (submitted.outcome() == ApiOutcome.CONFLICT || VillagerMutations.paused(submitted.code())) {
                if (planting.busySince < 0L) {
                    planting.busySince = currentTick;
                }
                if (currentTick - planting.busySince <= VillagerRequestRunner.BUSY_LIMIT_TICKS) {
                    return Next.working("waiting_busy");
                }
            }
            return Next.failure("plant_failed_" + VillagerRequestRunner.code(submitted.code()));
        }
        planting.busySince = -1L;
        planting.action = submitted.value().orElseThrow().value();
        planting.since = currentTick;
        this.outcomes.watch(planting.action);
        return Next.working("planting");
    }

    private void settle(final Planting planting, final ActorId resident) {
        if (planting.action != null) {
            this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY, new WorldActionRequestId(planting.action));
            this.outcomes.forget(planting.action);
            planting.action = null;
        }
    }

    /** One planting's progress. */
    private static final class Planting {
        private Stage stage;
        private boolean seedTaken;
        private boolean paid;
        private UUID action;
        private long since;
        private long busySince = -1L;

        private Planting(final Stage stage) {
            this.stage = stage;
        }
    }
}
