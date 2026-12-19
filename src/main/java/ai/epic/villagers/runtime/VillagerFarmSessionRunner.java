package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.inventory.ContainerTransferRequestId;
import ai.epic.core.api.inventory.ContainerTransferState;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.inventory.PickupState;
import ai.epic.core.api.navigation.ArrivalEnvelope;
import ai.epic.core.api.navigation.NavigationConstraints;
import ai.epic.core.api.navigation.NavigationMode;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.navigation.NavigationState;
import ai.epic.core.api.navigation.NavigationStatus;
import ai.epic.core.api.navigation.SurfaceRoutePreference;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.core.api.world.WorldActionState;
import ai.epic.villagers.subject.VillagerOwnership;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.role.VillagerWorkTool;
import java.time.Instant;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.Item;
import org.bukkit.entity.LivingEntity;

/**
 * Advances one {@link VillagerFarmSession} through its stages with Core's directed mechanisms.
 *
 * <p>{@link #start} begins with the harvest and each call to {@link #advance} acts on the
 * stage's in-flight request once it has ended and submits the next: one {@code BREAK_BLOCK} per
 * ripe crop of the patch; then exact, origin-bound pickups from the completed break receipts (at most
 * {@link #MAX_PICKUPS_PER_ITEM} stacks per item per crop break). An off-field farmer requests a protected stance
 * for a visible original over farmland or in an irrigation channel. Core keeps the original break, body, item and supporting
 * ground bound through the pickup. Before starting a walk to the bank, a moving original about to
 * leave its reach, temporarily hidden from the farmer or without a safe bank can settle for up to 40 server ticks. Direct field
 * pickups also wait for grounded loot so navigation does not target its airborne position.
 * Refused banks log native contact and support. A grounded original on the session’s own dry
 * farmland can use ordinary pickup when the protected bank is absent or refuses admission. A pre-transfer
 * no-route result or movement beyond the selected reach during travel permits one other dry bank
 * for the same original. An ordinary take that lost reach can also reobserve the original once.
 * Every attempt observes it anew. For waterborne originals, a farmer standing on farmland
 * may first take one short, separate dry-bank walk. The same original stays reserved and
 * the protected pickup is selected again after arrival. A failed walk permits one additional
 * walk excluding the failed bank, then a protected pickup from dry ground. The session owns that route and cancels it on release.
 * A bank Core's protected approach found no way to is not offered again that day, and an original that could not be
 * taken (out of the farmer's sight, no bank, a second failed approach) is set aside for the farmer's next pass instead of
 * given up: it is offered again once a harvest, from where the farmer then stands, while Core's window for it is open
 * ({@link VillagerFarmDropMemory}). A refusal is logged once for each change of reason.
 * The accepted field pickup log records the original item's
 * position and motion and the farmer's feet at selection. Core reports the subsequent outcome. Normal hoe work follows, holding a hoe
 * ({@link VillagerWorkTools}: only a carried one; with none the farmer skips tilling and wishes
 * for one), one {@code USE_ITEM_ON_BLOCK} per trampled cell; then, holding the chosen seed, one {@code USE_ITEM_ON_BLOCK} per open cell;
 * then, when {@link VillagerFarmProduce#worthStoring} says so, the farmer deposits carried surplus in the village storage nearest
 * the patch (not at its village's food cap, nor while more patches wait at a far field it walked out to). A full chest or a confirmed partial deposit can send the remaining item to the
 * next chest. Only Core's original completed quantity counts toward the admitted surplus. Every world action asks for Core's approach, so Core
 * walks the farmer within reach first. A cell whose block changed is skipped; one Core's approach
 * cannot reach (refused {@code no_interaction_standpoint} or failed while walking) is skipped and
 * recorded as unreachable, and {@link #MAX_CONSECUTIVE_UNREACHABLE} of those in a row end the
 * session; a refusal that says the gates closed or the body is gone, or a stage that
 * outlives {@link #STAGE_TIMEOUT_TICKS}, sets the session {@code DONE}. Only Core's
 * {@code actor_navigation_active} refusal is waited out, and only until the stage's deadline;
 * any other conflict, such as a storage with no reachable stand point, is final. Request ends
 * come from {@link VillagerWorkOutcomes}. Server-thread only.</p>
 */
final class VillagerFarmSessionRunner {
    static final long STAGE_TIMEOUT_TICKS = 1_200L;
    static final int MAX_PICKUPS_PER_ITEM = 4;
    private static final long DROP_SETTLE_TICKS = 40L;
    private static final String DROP_SETTLING = "farm_drop_settling";
    /** Core's refusal while another navigation request drives the actor; worth waiting out. */
    static final String NAVIGATION_ACTIVE = "actor_navigation_active";
    /** Approach failures in a row after which a session gives up its patch. */
    static final int MAX_CONSECUTIVE_UNREACHABLE = 3;

    /** How a session start went. */
    enum Start {
        /** Work is under way. */
        STARTED,
        /** Another request still drives the farmer; try again soon, it is no failure. */
        RETRY,
        /** There was nothing the farmer could do. */
        FAILED
    }

    private final java.util.logging.Logger logger;
    private DeferDeposit defersDeposit = (actorId, dayTime, surplus) -> false;
    private final java.util.function.Function<VillagerFarmCell, Optional<VillagerCropKind>> intended;
    private static final double BANK_WALK_RANGE = 3.0D;
    private static final long BANK_WALK_TICKS = 120L;
    private NavigationService bankNavigation;
    /** Banks that failed today and originals set aside for their farmer's next pass. */
    private final VillagerFarmDropMemory drops = new VillagerFarmDropMemory();
    private final WorldActionService worldActions;
    private final InventoryService inventory;
    private final VillagerWorkTools tools;
    private final VillagerWorkOutcomes workOutcomes;
    private final VillagerFarmPlotSurvey survey;
    private final VillagerVillageFeatureCatalog features;
    private final Supplier<Instant> clock;

    VillagerFarmSessionRunner(
        final WorldActionService worldActions,
        final InventoryService inventory,
        final VillagerWorkOutcomes workOutcomes,
        final VillagerFarmPlotSurvey survey,
        final VillagerVillageFeatureCatalog features,
        final Supplier<Instant> clock,
        final java.util.logging.Logger logger,
        final java.util.function.Function<VillagerFarmCell, Optional<VillagerCropKind>> intended
    ) {
        this.logger = java.util.Objects.requireNonNull(logger, "logger");
        this.intended = java.util.Objects.requireNonNull(intended, "intended");
        this.worldActions = worldActions;
        this.inventory = inventory;
        this.tools = new VillagerWorkTools(inventory);
        this.workOutcomes = workOutcomes;
        this.survey = survey;
        this.features = features;
        this.clock = clock;
    }

    /** Binds the server-thread route service before scheduling farm sessions. */
    void bankNavigation(final NavigationService navigation) {
        this.bankNavigation = java.util.Objects.requireNonNull(navigation, "navigation");
    }

    /** @return what the pickups remember beyond one collection, for the coordinator's reservations and its stop */
    VillagerFarmDropMemory drops() {
        return this.drops;
    }

    /**
     * Starts a session with the first work its patch has.
     *
     * @return whether work is under way, should be retried, or there was none
     */
    Start start(final VillagerFarmSession session, final long currentTick) {
        session.reach.stream()
            .filter(cell -> session.harvests && this.survey.read(session.world, cell).harvestable())
            .forEach(session.harvestQueue::add);
        session.enter(VillagerFarmSession.Stage.HARVEST, currentTick, STAGE_TIMEOUT_TICKS);
        this.harvest(session, currentTick);
        if (session.pending != null) {
            return Start.STARTED;
        }
        return session.stage == VillagerFarmSession.Stage.DONE ? Start.FAILED : Start.RETRY;
    }

    /** Acts on the session's ended request and submits the next one. */
    void advance(final VillagerFarmSession session, final long currentTick) {
        switch (session.stage) {
            case HARVEST -> this.harvest(session, currentTick);
            case COLLECT -> this.collect(session, currentTick);
            case TILL -> this.till(session, currentTick);
            case PLANT -> this.plant(session, currentTick);
            case DEPOSIT -> this.deposit(session, currentTick);
            case DONE -> {
            }
        }
    }

    /**
     * Stops tracking the session's request. One still walking the farmer is cancelled in Core first
     * through its original submission family. A genuinely committing or unavailable operation stays pending.
     *
     * @return the id of that still-running request, to keep the farmer driven until its end
     *     event, or empty
     */
    Optional<UUID> release(final VillagerFarmSession session) {
        final boolean carried = this.carries(session);
        final UUID pending = session.pending;
        session.pending = null;
        if (carried) {
            boolean stopped = switch (session.pendingFamily) {
                case WORLD_ACTION -> this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY,
                    new WorldActionRequestId(pending)).value()
                    .filter(status -> status.state() == WorldActionState.FAILED).isPresent();
                case PICKUP -> VillagerCoreCancels.pickup(this.inventory,pending);
                case BANK_WALK -> this.bankNavigation.cancel(VillagerOwnership.PLUGIN_KEY, session.actorId,
                    new NavigationRequestId(pending)).value().filter(status -> terminalNavigation(status.state())).isPresent();
                case CONTAINER_TRANSFER -> VillagerCoreCancels.transfer(this.inventory,pending);
            };
            if (!stopped) { return Optional.of(pending); }
        }
        this.workOutcomes.forget(pending);
        return Optional.empty();
    }

    /**
     * @return true while a request that walks the farmer is unfinished, so until it ends or
     *     {@link #release} cancels it no resident request can stop the body
     */
    boolean carries(final VillagerFarmSession session) {
        return session.pending != null && this.pendingOutcome(session.pending, session.pendingFamily).isEmpty();
    }

    private void harvest(final VillagerFarmSession session, final long currentTick) {
        if (session.pending != null) {
            final WorldActionRequestId originalBreak = new WorldActionRequestId(session.pending);
            final Optional<VillagerWorkOutcomes.Outcome> outcome = this.awaitPending(session, currentTick);
            if (outcome.isEmpty() || this.settled(session, outcome.orElseThrow())) {
                return;
            }
            if (outcome.orElseThrow().completed()) {
                session.harvested.put(session.pendingCell, session.pendingCrop);
                session.pickupsStarted.clear();
                session.collectQueue.addAll(this.originalDrops(session, originalBreak));
                if (!session.collectQueue.isEmpty()) {
                    session.enter(VillagerFarmSession.Stage.COLLECT, currentTick, STAGE_TIMEOUT_TICKS);
                    this.collect(session, currentTick);
                    return;
                }
            }
        }
        // Originals set aside on an earlier tick are offered again from where the farmer stands now.
        final List<VillagerFarmSession.Drop> again = this.drops.reoffer(session.actorId, currentTick);
        if (!again.isEmpty()) {
            session.collectQueue.addAll(again);
            session.enter(VillagerFarmSession.Stage.COLLECT, currentTick, STAGE_TIMEOUT_TICKS);
            this.collect(session, currentTick);
            return;
        }
        while (!session.harvestQueue.isEmpty()) {
            final VillagerFarmCell cell = session.harvestQueue.peek();
            final VillagerFarmPlotSurvey.FieldState state = this.survey.read(session.world, cell);
            if (!state.harvestable()) {
                session.harvestQueue.poll();
                continue;
            }
            final VillagerCropKind crop = state.crop().orElseThrow();
            final ApiResult<WorldActionRequestId> result = this.worldActions.submit(
                VillagerFarmRequests.harvest(session, cell, crop, this.clock.get())
            );
            if (this.tracked(session, session.harvestQueue, result, crop, currentTick)) {
                return;
            }
        }
        this.beginTilling(session, currentTick);
    }

    /** Only the completed break of this crop can supply drops for this farmer's collection. */
    private List<VillagerFarmSession.Drop> originalDrops(final VillagerFarmSession session,
                                                         final WorldActionRequestId originalBreak) {
        final VillagerFarmCell cell = session.pendingCell;
        final var expected = VillagerWorldPositions.blockCenter(session.world, cell.x(), cell.y() + 1, cell.z());
        final var crop = session.pendingCrop;
        return this.worldActions.receipt(originalBreak).value()
            .filter(receipt -> receipt.requestId().equals(originalBreak) && receipt.actorId().equals(session.actorId)
                && receipt.kind() == WorldActionKind.BREAK_BLOCK && receipt.target().equals(expected)
                && receipt.beforeBlockKey().equals(crop.blockKey()))
            .stream().flatMap(receipt -> receipt.breakDrops().stream())
            .filter(drop -> drop.worldId().equals(cell.worldId()) && crop.produce().contains(drop.item()))
            .map(drop -> new VillagerFarmSession.Drop(originalBreak, drop)).toList();
    }

    private void collect(final VillagerFarmSession session, final long currentTick) {
        if (session.pending != null && session.pendingFamily == VillagerFarmSession.PendingFamily.BANK_WALK) {
            final var status = this.bankWalkStatus(session.pending);
            if (status.isEmpty()) {
                if (session.overdue(currentTick)) session.stage = VillagerFarmSession.Stage.DONE;
                return;
            }
            this.clearPending(session);
            final var original = session.collectQueue.removeFirst();
            final var walk = status.orElseThrow();
            if (walk.state() == NavigationState.ARRIVED) {
                session.collectQueue.addFirst(new VillagerFarmSession.Drop(original.harvest(), original.stack(), 0,
                    original.failedBank(), original.retry()));
            } else if (walk.state() == NavigationState.FAILED && !original.retried() && session.pendingPickupBank != null) {
                session.bankWalkDrop = null;
                session.collectQueue.addFirst(new VillagerFarmSession.Drop(original.harvest(), original.stack(), 0,
                    Optional.of(session.pendingPickupBank), VillagerFarmSession.DropRetry.BANK_WALK));
            } else {
                this.drops.setAside(session.world, session.actorId, original, walk.detailCode(), currentTick);
            }
            if (walk.state() == NavigationState.FAILED && session.pendingPickupBank != null) {
                this.drops.bankFailed(session.world, session.pendingPickupBank);
            }
            session.pendingPickupBank = null;
            this.logger.info("Farm bank walk ended: entity=" + original.stack().entityId()
                + " code=" + walk.detailCode());
            session.deadlineTick = currentTick + STAGE_TIMEOUT_TICKS;
        } else if (session.pending != null) {
            final PickupRequestId previous = new PickupRequestId(session.pending);
            final Optional<VillagerWorkOutcomes.Outcome> outcome = this.awaitPending(session, currentTick);
            if (outcome.isEmpty()) {
                return;
            }
            final var original = session.collectQueue.removeFirst();
            if (!outcome.orElseThrow().completed()) {
                final boolean tryOtherBank = !original.retried() && this.failedOriginalApproach(session, original, previous);
                this.logger.info("Farm pickup ended: actor=" + session.actorId + " break=" + original.harvest().value()
                    + " pickup=" + previous.value() + " entity=" + original.stack().entityId()
                    + " code=" + outcome.orElseThrow().code() + " checkDifferentBank=" + tryOtherBank);
                if (session.pendingPickupBank != null && this.noWayToBank(previous)) {
                    this.drops.bankFailed(session.world, session.pendingPickupBank);
                }
                if (tryOtherBank) {
                    session.collectQueue.addFirst(new VillagerFarmSession.Drop(original.harvest(), original.stack(), 0L,
                        Optional.ofNullable(session.pendingPickupBank), VillagerFarmSession.DropRetry.PICKUP));
                } else {
                    this.drops.setAside(session.world, session.actorId, original, outcome.orElseThrow().code(), currentTick);
                }
            }
            session.pendingPickupBank = null;
        }
        while (!session.collectQueue.isEmpty()) {
            final var drop = session.collectQueue.peek();
            if ((drop.settleUntilTick() > 0 && currentTick >= drop.settleUntilTick())
                || (drop.newPickup() && session.pickupsStarted.getOrDefault(drop.stack().item(), 0) >= MAX_PICKUPS_PER_ITEM)) {
                session.collectQueue.remove();
                continue;
            }
            final ApiResult<PickupRequestId> result = this.submitOriginal(session, drop, currentTick);
            if (session.pending != null) return;
            if (accepted(result)) {
                if (drop.newPickup()) {
                    session.pickupsStarted.merge(drop.stack().item(), 1, Integer::sum);
                }
                final var request = result.value().orElseThrow();
                this.logger.info("Farm pickup requested: actor=" + session.actorId + " break=" + drop.harvest().value()
                    + " pickup=" + request.value() + " entity=" + drop.stack().entityId()
                    + " item=" + drop.stack().item().value() + " spawned=" + drop.stack().amount());
                this.followPending(session, request.value(), VillagerFarmSession.PendingFamily.PICKUP, currentTick);
                return;
            }
            if (DROP_SETTLING.equals(result.code()) && !session.overdue(currentTick)) {
                if (drop.settleUntilTick() == 0L) {
                    session.collectQueue.removeFirst();
                    session.collectQueue.addFirst(new VillagerFarmSession.Drop(drop.harvest(), drop.stack(),
                        Math.min(session.deadlineTick, currentTick + DROP_SETTLE_TICKS), drop.failedBank(), drop.retry()));
                }
                return;
            }
            if (this.waitOut(session, result, currentTick)) {
                return;
            }
            if (this.drops.setAside(session.world, session.actorId, drop, result.code(), currentTick)) {
                this.logger.info("Farm pickup not admitted: actor=" + session.actorId + " break=" + drop.harvest().value()
                    + " entity=" + drop.stack().entityId() + " item=" + drop.stack().item().value() + " code=" + result.code());
            }
            session.collectQueue.remove();
        }
        session.enter(VillagerFarmSession.Stage.HARVEST, currentTick, STAGE_TIMEOUT_TICKS);
        this.harvest(session, currentTick);
    }

    /** Core identifies whether one fresh attempt can follow a failed approach to the same original. */
    private boolean failedOriginalApproach(final VillagerFarmSession session, final VillagerFarmSession.Drop drop,
                                           final PickupRequestId prior) {
        return this.inventory.pickupStatus(prior).value().filter(status ->
            status.requestId().equals(prior) && status.actorId().equals(session.actorId)
                && status.itemEntity().filter(drop.stack().entityId()::equals).isPresent()
                && status.state() == PickupState.FAILED && status.eligibleAmount() == 0
                && (session.pendingPickupBank == null ? status.detailCode().equals("item_out_of_reach")
                    : status.detailCode().equals("approach_failed_no_route")
                    || status.detailCode().startsWith("approach_failed_no_route ")
                    || status.detailCode().equals("pickup_stance_changed stage=travel check=item_outside_selected_reach")
                    || status.detailCode().equals("pickup_stance_changed stage=travel check=forbidden_support"))).isPresent();
    }

    /** Whether Core's protected walk found no way to the selected bank or left its allowed ground: the bank's fault, not the drop's. */
    private boolean noWayToBank(final PickupRequestId prior) {
        return this.inventory.pickupStatus(prior).value().filter(status -> status.state() == PickupState.FAILED
            && (status.detailCode().equals("approach_failed_no_route") || status.detailCode().startsWith("approach_failed_no_route ")
                || status.detailCode().equals("pickup_stance_changed stage=travel check=forbidden_support"))).isPresent();
    }

    /** Classifies this exact loaded drop at its current position. Selects only a presently legal bank for this exact drop. */
    private ApiResult<PickupRequestId> submitOriginal(final VillagerFarmSession session, final VillagerFarmSession.Drop drop,
                                                       final long currentTick) {
        if (!(session.world.getEntity(drop.stack().entityId()) instanceof Item item) || !item.isValid()) {
            return ApiResult.failure(ApiOutcome.NOT_FOUND, "farm_drop_gone", "The original drop is gone.");
        }
        final Location at = item.getLocation();
        if (!session.world.isChunkLoaded(at.getBlockX() >> 4, at.getBlockZ() >> 4)) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "farm_drop_unloaded", "The original drop is outside the loaded field.");
        }
        final WorldPosition position = VillagerWorldPositions.of(at);
        final var original = VillagerFarmRequests.pickup(session, drop);
        // A bouncing original may have air beneath it on the first observation too.
        // Only confirmed dry, grounded originals can leave the protected field branch.
        // An irrigation-channel original can rest on adjacent tilled soil even with its center in water.
        final boolean water = session.world.getBlockAt(at.getBlockX(), at.getBlockY(), at.getBlockZ()).isLiquid();
        if (drop.failedBank().isEmpty() && item.isOnGround() && !water && !VillagerGleaning.onAField(session.world, position)) {
            return this.inventory.submitPickup(original);
        }
        if (!(session.world.getEntity(drop.stack().bodyId()) instanceof LivingEntity farmer) || !farmer.isValid()) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "farm_body_gone", "The original farmer is unavailable.");
        }
        final Location feet = farmer.getLocation();
        if (!session.world.isChunkLoaded(feet.getBlockX() >> 4, feet.getBlockZ() >> 4)) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "farm_body_unloaded", "The farmer's ground is unavailable.");
        }
        if (drop.failedBank().isEmpty() && !water && farmer.isOnGround() && VillagerGleaning.onAField(session.world, VillagerWorldPositions.of(feet))) {
            return item.isOnGround() ? this.inventory.submitPickup(original) : waitingForDrop();
        }
        if (!farmer.hasLineOfSight(item)) {
            // A bouncing original can dip below the bank before it settles.
            if (!item.isOnGround()) {
                return waitingForDrop();
            }
            return ApiResult.failure(ApiOutcome.CONFLICT, "farm_drop_hidden", "The farmer cannot see the original drop.");
        }
        final boolean ownDryField = !water && item.isOnGround()
            && session.reach.stream().anyMatch(cell -> restsOnAssignedFarmland(session, at, cell));
        final var avoided = this.drops.failedBanks(session.world);
        drop.failedBank().ifPresent(avoided::add);
        final var stance = VillagerFieldPickup.choose(feet, farmer.getWidth(), position, avoided);
        if (stance.isEmpty()) {
            if (!item.isOnGround()) {
                return waitingForDrop();
            }
            if (ownDryField) {
                return this.inventory.submitPickup(original);
            }
            this.logBankRefusal("farm_edge_unavailable", farmer, item, null);
            return ApiResult.failure(ApiOutcome.CONFLICT, "farm_edge_unavailable", "No dry standing place reaches the original drop.");
        }
        final var selected = stance.orElseThrow();
        final var velocity = item.getVelocity();
        final boolean grounded = item.isOnGround();
        if (leavingBankReach(feet, selected.feet(), at, velocity, grounded)) {
            return waitingForDrop();
        }
        if (water && farmer.isOnGround() && VillagerGleaning.onAField(session.world, VillagerWorldPositions.of(feet))
            && this.bankNavigation != null && !drop.stack().entityId().equals(session.bankWalkDrop)) {
            final var bank = selected.feet();
            final Location destination = new Location(session.world, bank.x(), bank.y(), bank.z());
            if (feet.distanceSquared(destination) <= BANK_WALK_RANGE * BANK_WALK_RANGE) {
                final var walk = this.bankNavigation.submit(new NavigationRequest(VillagerOwnership.PLUGIN_KEY,
                    session.actorId, bank, NavigationPriority.ROUTINE, NavigationMode.PHYSICAL,
                    new NavigationConstraints(false, false, false, false, false, false, 0.25D,
                        SurfaceRoutePreference.DIRECT, false), new ArrivalEnvelope(0.25D, 0.125D, true)));
                if (accepted(walk)) {
                    session.bankWalkDrop = drop.stack().entityId();
                    session.pendingPickupBank = bank;
                    session.pending = walk.value().orElseThrow().value();
                    session.pendingFamily = VillagerFarmSession.PendingFamily.BANK_WALK;
                    session.deadlineTick = currentTick + BANK_WALK_TICKS;
                    this.logger.info("Farm bank walk started: route=" + session.pending + " entity=" + session.bankWalkDrop
                        + " bank=" + bank.x() + "," + bank.y() + "," + bank.z());
                    return waitingForDrop();
                }
                return ApiResult.failure(ApiOutcome.CONFLICT, walk.code(), walk.message());
            }
        }
        final var result = this.inventory.submitPickup(original, selected);
        if ("pickup_stance_unavailable".equals(result.code())) {
            this.logBankRefusal(result.code(), farmer, item, selected.feet());
            if (ownDryField) {
                return this.inventory.submitPickup(original);
            }
            if (!grounded) {
                return waitingForDrop();
            }
        }
        if (accepted(result)) {
            session.pendingPickupBank = selected.feet();
            this.logger.info("Farm pickup from beside the field: pickup=" + result.value().orElseThrow().value()
                + " feet=" + selected.feet().x() + "," + selected.feet().y() + "," + selected.feet().z()
                + " itemAt=" + at.getX() + "," + at.getY() + "," + at.getZ()
                + " farmerAt=" + feet.getX() + "," + feet.getY() + "," + feet.getZ()
                + " itemVelocity=" + velocity.getX() + "," + velocity.getY() + "," + velocity.getZ()
                + " itemGrounded=" + grounded);
        }
        return result;
    }

    /** Withhold a walk if one measured tick of outward motion takes the original beyond
     * the chosen bank. The projection cannot admit an item, select a stance or move the farmer. */
    static boolean leavingBankReach(final Location farmer, final WorldPosition bank, final Location item,
                                    final org.bukkit.util.Vector velocity, final boolean grounded) {
        if (grounded || (farmer.getX() == bank.x() && farmer.getY() == bank.y() && farmer.getZ() == bank.z())) return false;
        final double dx = item.getX() - bank.x(), dy = item.getY() - bank.y(), dz = item.getZ() - bank.z();
        final double vx = velocity.getX(), vy = velocity.getY(), vz = velocity.getZ();
        if (dx * vx + dy * vy + dz * vz <= 0.0D) return false;
        final double x = dx + vx, y = dy + vy, z = dz + vz;
        // choose() has already checked the present three-dimensional reach.
        return x * x + y * y + z * z > VillagerFieldPickup.REACH * VillagerFieldPickup.REACH;
    }

    private static boolean restsOnAssignedFarmland(VillagerFarmSession session, Location at, VillagerFarmCell cell) {
        if (cell.x() != at.getBlockX() || cell.z() != at.getBlockZ()) return false;
        var support = session.world.getBlockAt(cell.x(), cell.y(), cell.z());
        return support.getType() == Material.FARMLAND && support.getCollisionShape().getBoundingBoxes().stream()
            .anyMatch(shape -> Math.abs(at.getY() - cell.y() - shape.getMaxY()) <= 0.125D);
    }

    private void logBankRefusal(String code, LivingEntity farmer, Item item, WorldPosition bank) {
        this.logger.info("Farm pickup bank refused: code=" + code + " farmer=" + farmer.getUniqueId()
            + " drop=" + item.getUniqueId() + " farmerGrounded=" + farmer.isOnGround()
            + " itemGrounded=" + item.isOnGround() + " itemPickable=" + item.canPlayerPickup()
            + " farmerFeet=" + feetSupport(farmer.getLocation()) + " itemFeet=" + feetSupport(item.getLocation())
            + " bank=" + (bank == null ? "none" : feetSupport(new Location(farmer.getWorld(), bank.x(), bank.y(), bank.z()))));
    }

    private static String feetSupport(Location feet) {
        int y = (int) Math.floor(feet.getY() - 1.0E-5D);
        var world = feet.getWorld();
        int x = feet.getBlockX(), z = feet.getBlockZ();
        String support = world.isChunkLoaded(x >> 4, z >> 4)
            ? world.getBlockAt(x, y, z).getBlockData().getAsString() : "unloaded";
        return feet.getX() + "/" + feet.getY() + "/" + feet.getZ() + ":" + support;
    }

    private static ApiResult<PickupRequestId> waitingForDrop() {
        return ApiResult.failure(ApiOutcome.CONFLICT, DROP_SETTLING, "The original drop has not settled into a reachable position.");
    }

    private void beginTilling(final VillagerFarmSession session, final long currentTick) {
        session.tillQueue.clear();
        // No more cells than there is seed to plant at once: farmland with no water near and no crop on it turns back to
        // dirt within about a minute, so a cell tilled for later is tilled in vain.
        final int seeds = this.inventory.snapshot(session.actorId).value().map(InventorySnapshot::aggregateCounts)
            .map(carried -> ai.epic.villagers.role.VillagerNeedsPolicy.SEEDS.stream().mapToInt(seed -> carried.getOrDefault(seed, 0)).sum())
            .orElse(0);
        session.reach.stream()
            .filter(cell -> session.tills && this.survey.read(session.world, cell).tillable())
            .limit(seeds)
            .forEach(session.tillQueue::add);
        session.enter(VillagerFarmSession.Stage.TILL, currentTick, STAGE_TIMEOUT_TICKS);
        this.till(session, currentTick);
    }

    private void till(final VillagerFarmSession session, final long currentTick) {
        if (session.pending != null && this.awaitAction(session, currentTick)) {
            return;
        }
        while (!session.tillQueue.isEmpty()) {
            final VillagerFarmCell cell = session.tillQueue.peek();
            if (!this.survey.read(session.world, cell).tillable()) {
                session.tillQueue.poll();
                continue;
            }
            final Optional<ItemKey> hoe = this.holdHoe(session);
            if (hoe.isEmpty()) {
                break;
            }
            final ApiResult<WorldActionRequestId> result = this.worldActions.submit(
                VillagerFarmRequests.till(session, cell, hoe.orElseThrow(), this.clock.get())
            );
            if (result.value().isPresent()) {
                session.tilled++;
            }
            if (this.tracked(session, session.tillQueue, result, null, currentTick)) {
                return;
            }
        }
        session.tillQueue.clear();
        this.beginPlanting(session, currentTick);
    }

    /** Takes a carried hoe in hand; empty when the farmer carries none. */
    private Optional<ItemKey> holdHoe(final VillagerFarmSession session) {
        return this.tools.holdTool(session.actorId, VillagerWorkTool.HOE::matches);
    }

    private void beginPlanting(final VillagerFarmSession session, final long currentTick) {
        session.plantQueue.clear();
        session.reach.stream()
            .filter(cell -> this.survey.read(session.world, cell).plantable())
            .forEach(session.plantQueue::add);
        session.enter(VillagerFarmSession.Stage.PLANT, currentTick, STAGE_TIMEOUT_TICKS);
        this.plant(session, currentTick);
    }

    private void plant(final VillagerFarmSession session, final long currentTick) {
        if (session.pending != null && this.awaitAction(session, currentTick)) {
            return;
        }
        while (!session.plantQueue.isEmpty()) {
            final InventorySnapshot carried = this.inventory.snapshot(session.actorId).value().orElse(null);
            if (carried == null) {
                break;
            }
            final VillagerFarmCell cell = session.plantQueue.peek();
            if (!this.survey.read(session.world, cell).plantable()) {
                session.plantQueue.poll();
                continue;
            }
            final VillagerCropKind bore = session.harvested.get(cell);
            final Optional<ItemKey> seed = VillagerFarmProduce.chooseSeed(
                bore != null ? bore : this.intended.apply(cell).orElse(null), carried.aggregateCounts()
            );
            if (seed.isEmpty() || !this.tools.holdCarried(session.actorId, seed.orElseThrow())) {
                session.lastRefusal = seed.isEmpty() ? "no seed for " + (bore == null ? "the cell" : bore.blockKey())
                    : "could not hold " + seed.orElseThrow().value();
                break;
            }
            final ApiResult<WorldActionRequestId> result = this.worldActions.submit(
                VillagerFarmRequests.plant(session, cell, seed.orElseThrow(), this.clock.get())
            );
            if (this.tracked(session, session.plantQueue, result, null, currentTick)) {
                session.planted++;
                session.sown.add(cell);
                return;
            }
        }
        session.plantQueue.clear();
        this.beginDeposit(session, currentTick);
    }

    /** @param defers whether a farmer's deposit is put off for now, its surplus carried on ({@link VillagerHillErrands#defersDeposit}) */
    void deferDeposits(final DeferDeposit defers) {
        this.defersDeposit = java.util.Objects.requireNonNull(defers, "defers");
    }

    /** Whether a farmer's deposit is put off. */
    @FunctionalInterface
    interface DeferDeposit {
        /** @return whether the farmer carries its surplus on for now, at this time of the world's day */
        boolean test(ai.epic.core.api.actor.ActorId actorId, long dayTime, int surplus);
    }

    private void beginDeposit(final VillagerFarmSession session, final long currentTick) {
        final InventorySnapshot carried = this.inventory.snapshot(session.actorId).value().orElse(null);
        final Map<ItemKey, Integer> surplus = carried == null
            ? Map.of() : VillagerFarmProduce.surplus(carried.aggregateCounts());
        final int spare = surplus.values().stream().mapToInt(Integer::intValue).sum();
        if (session.world != null && this.defersDeposit.test(session.actorId, session.world.getTime(), spare)
            || session.carriesOn && spare < VillagerHillErrands.FULL_SURPLUS) {
            // A hill farmer carries its harvest until the evening: the climb to the chests is its walk home. So does a
            // farmer at a far field with patches left there, unless its pockets are as full as a hill farmer's may get.
            session.stage = VillagerFarmSession.Stage.DONE;
            return;
        }
        // At the food cap nothing more goes into the chests, as before tilling and sowing went on there.
        if (!session.harvests || !VillagerFarmProduce.worthStoring(surplus)) {
            session.stage = VillagerFarmSession.Stage.DONE;
            return;
        }
        session.depositQueue.addAll(surplus.entrySet());
        session.enter(VillagerFarmSession.Stage.DEPOSIT, currentTick, STAGE_TIMEOUT_TICKS);
        this.submitDeposit(session, currentTick, surplus);
    }

    private void deposit(final VillagerFarmSession session, final long currentTick) {
        if (session.pending != null && !this.settleDeposit(session, currentTick)) {
            return;
        }
        if (session.depositQueue.isEmpty() || session.overdue(currentTick)) {
            session.stage = VillagerFarmSession.Stage.DONE;
            return;
        }
        this.inventory.aggregateCounts(session.actorId).value()
            .ifPresent(counts -> this.submitDeposit(session, currentTick, VillagerFarmProduce.surplus(counts)));
    }

    /** Waits for the original completion amount. A full chest returned all unaccepted goods to the farmer. */
    private boolean settleDeposit(final VillagerFarmSession session, final long currentTick) {
        final var ended = this.workOutcomes.outcome(session.pending);
        if (ended.isEmpty()) {
            if (session.overdue(currentTick)) {
                session.stage = VillagerFarmSession.Stage.DONE;
            }
            return false;
        }
        final var original = session.depositRequest;
        final var next = session.depositQueue.getFirst();
        if (ended.orElseThrow().completed()) {
            final var id = new ContainerTransferRequestId(session.pending);
            final var chest = original.container();
            final String containerId = chest.worldKey() + "@" + (int) Math.floor(chest.x()) + ","
                + (int) Math.floor(chest.y()) + "," + (int) Math.floor(chest.z());
            final var status = this.inventory.containerTransferStatus(id).value()
                .filter(actual -> id.equals(actual.requestId()) && session.actorId.equals(actual.actorId())
                    && containerId.equals(actual.containerId()) && actual.state() == ContainerTransferState.COMPLETED
                    && actual.movedAmount() > 0 && actual.movedAmount() <= original.amount());
            if (status.isEmpty()) {
                if (session.overdue(currentTick)) {
                    session.stage = VillagerFarmSession.Stage.DONE;
                }
                return false;
            }
            final int moved = status.get().movedAmount();
            this.logger.info("Farmer's surplus stored: " + moved + " " + original.item().value() + ".");
            session.depositQueue.removeFirst();
            if (moved < next.getValue()) {
                session.depositQueue.addFirst(Map.entry(next.getKey(), next.getValue() - moved));
                if (moved < original.amount()) {
                    session.fullDepositContainers.add(chest);
                }
            } else {
                session.fullDepositContainers.clear();
            }
        } else if (("container_transfer_failed_" + VillagerQuarry.CONTAINER_FULL).equals(ended.orElseThrow().code())) {
            session.fullDepositContainers.add(original.container());
        } else {
            this.logger.info("Farmer's surplus not stored (" + ended.orElseThrow().code() + "): " + original.item().value() + ".");
            session.depositQueue.removeFirst();
            session.fullDepositContainers.clear();
        }
        this.workOutcomes.forget(session.pending);
        session.pending = null;
        session.depositRequest = null;
        return true;
    }

    private void submitDeposit(final VillagerFarmSession session, final long currentTick,
                               final Map<ItemKey, Integer> currentSurplus) {
        final var spot = VillagerFarmRequests.spot(session);
        final var chests = this.features.features(session.villageKey, VillagerVillageFeatureKind.STORAGE).stream()
            .filter(chest -> chest.worldId().equals(session.world.getUID()) && !this.features.passedOver(chest))
            .sorted(Comparator.comparingDouble(chest -> spot.distanceSquared(chest.target())))
            .map(chest -> VillagerWorldPositions.blockCenter(session.world, chest.x(), chest.y(), chest.z())).toList();
        while (!session.depositQueue.isEmpty()) {
            final var next = session.depositQueue.getFirst();
            final int amount = Math.min(next.getValue(), currentSurplus.getOrDefault(next.getKey(), 0));
            final Optional<WorldPosition> target = chests.stream()
                .filter(chest -> !session.fullDepositContainers.contains(chest)).findFirst();
            if (amount <= 0 || target.isEmpty()) {
                session.depositQueue.removeFirst();
                session.fullDepositContainers.clear();
                continue;
            }
            final var request = VillagerFarmRequests.deposit(session, target.get(), next.getKey(), amount);
            final var result = this.inventory.submitContainerTransfer(request);
            if (accepted(result)) {
                session.depositRequest = request;
                this.logger.info("Farmer's surplus goes to the village storage: " + request.amount() + " " + next.getKey().value() + ".");
                this.followPending(session, result.value().orElseThrow().value(),
                    VillagerFarmSession.PendingFamily.CONTAINER_TRANSFER, currentTick);
            } else if (VillagerQuarry.CONTAINER_FULL.equals(result.code())) {
                session.fullDepositContainers.add(request.container());
            } else if (!this.waitOut(session, result, currentTick)) {
                session.stage = VillagerFarmSession.Stage.DONE;
            }
            return;
        }
        session.stage = VillagerFarmSession.Stage.DONE;
    }

    /**
     * Reports whether a refusal is worth trying again next pass: Core's navigation conflict, or
     * its pause for server pressure, before the stage's deadline. An overdue stage ends the session.
     */
    private boolean waitOut(final VillagerFarmSession session, final ApiResult<?> result, final long currentTick) {
        if (session.overdue(currentTick)) {
            session.stage = VillagerFarmSession.Stage.DONE;
            return true;
        }
        return result.outcome() == ApiOutcome.CONFLICT && NAVIGATION_ACTIVE.equals(result.code())
            || VillagerMutations.paused(result.code());
    }

    /** Waits for the in-flight request; an overdue one ends the session. */
    private Optional<VillagerWorkOutcomes.Outcome> awaitPending(
        final VillagerFarmSession session,
        final long currentTick
    ) {
        final Optional<VillagerWorkOutcomes.Outcome> outcome = this.pendingOutcome(session.pending, session.pendingFamily);
        if (outcome.isEmpty()) {
            if (session.overdue(currentTick)) {
                session.stage = VillagerFarmSession.Stage.DONE;
            }
            return Optional.empty();
        }
        this.clearPending(session);
        return outcome;
    }

    private void clearPending(final VillagerFarmSession session) {
        this.workOutcomes.forget(session.pending);
        session.pending = null;
    }

    Optional<VillagerWorkOutcomes.Outcome> pendingOutcome(final UUID request,
                                                        final VillagerFarmSession.PendingFamily family) {
        if (family != VillagerFarmSession.PendingFamily.BANK_WALK) return this.workOutcomes.outcome(request);
        return this.bankWalkStatus(request)
            .map(status -> new VillagerWorkOutcomes.Outcome(status.state() == NavigationState.ARRIVED, status.detailCode()));
    }

    private Optional<NavigationStatus> bankWalkStatus(final UUID request) {
        return this.bankNavigation.status(new NavigationRequestId(request)).value()
            .filter(status -> terminalNavigation(status.state()));
    }

    private static boolean terminalNavigation(final NavigationState state) {
        return state == NavigationState.ARRIVED || state == NavigationState.CANCELLED || state == NavigationState.FAILED;
    }

    /**
     * Waits for the in-flight world action of a till or a planting.
     *
     * @return whether the stage must stop here this pass: still running, or the session ended
     */
    private boolean awaitAction(final VillagerFarmSession session, final long currentTick) {
        final Optional<VillagerWorkOutcomes.Outcome> outcome = this.awaitPending(session, currentTick);
        return outcome.isEmpty() || this.settled(session, outcome.orElseThrow());
    }

    /**
     * Records an ended world action's cell as unreachable when Core's approach could not get the
     * farmer there; {@link #MAX_CONSECUTIVE_UNREACHABLE} such ends in a row end the session.
     *
     * @return whether the session ended
     */
    private boolean settled(final VillagerFarmSession session, final VillagerWorkOutcomes.Outcome outcome) {
        if (!outcome.completed() && VillagerMutations.playerPlaced(outcome.code())) {
            // the maintainer's rule: a player's block is not an actor's to break; the cell rests as an unreachable one does,
            // without counting toward the session's end.
            if (session.pendingCell != null) {
                session.playerPlaced.add(session.pendingCell);
            }
            if (session.pendingCell != null && session.unreachable.add(session.pendingCell)) {
                this.logger.warning("The field cell at " + session.pendingCell.x() + "," + session.pendingCell.y() + ","
                    + session.pendingCell.z() + " is left alone: a player placed what grows there.");
            }
            return false;
        }
        if (outcome.completed() || !unreachable(outcome.code())) {
            session.consecutiveUnreachable = 0;
            return false;
        }
        this.markUnreachable(session, session.pendingCell);
        return session.stage == VillagerFarmSession.Stage.DONE;
    }

    private void markUnreachable(final VillagerFarmSession session, final VillagerFarmCell cell) {
        if (cell != null) {
            session.unreachable.add(cell);
        }
        if (++session.consecutiveUnreachable >= MAX_CONSECUTIVE_UNREACHABLE) {
            session.stage = VillagerFarmSession.Stage.DONE;
        }
    }

    /**
     * Whether an end or refusal says Core's approach found or kept no way to the block: refused
     * at submission ({@code no_interaction_standpoint}) or failed while walking
     * ({@code approach_failed_*}, {@code approach_lost_*}, ...).
     */
    static boolean unreachable(final String code) {
        return !VillagerMutations.paused(code)
            && (code.contains("no_interaction_standpoint") || code.contains("_approach_") || code.startsWith("approach_"));
    }

    /**
     * Acts on Core's answer to the world action for the cell at the head of a queue: an
     * accepted one is followed and leaves the queue, a navigation conflict keeps it at the head
     * to try next pass, a closed gate or a lost body ends the session, and any other refusal
     * (the block changed, no stand point reaches it) skips the cell.
     *
     * @return whether the stage must stop here this pass
     */
    private boolean tracked(
        final VillagerFarmSession session,
        final Deque<VillagerFarmCell> queue,
        final ApiResult<WorldActionRequestId> result,
        final VillagerCropKind crop,
        final long currentTick
    ) {
        if (accepted(result)) {
            session.pendingCell = queue.poll();
            session.pendingCrop = crop;
            this.followPending(session, result.value().orElseThrow().value(), VillagerFarmSession.PendingFamily.WORLD_ACTION, currentTick);
            return true;
        }
        session.lastRefusal = result.code();
        if (!VillagerMutations.paused(result.code()) && (result.outcome() == ApiOutcome.UNAVAILABLE
            || result.outcome() == ApiOutcome.UNAUTHORIZED || result.outcome() == ApiOutcome.UNSUPPORTED)) {
            session.stage = VillagerFarmSession.Stage.DONE;
            return true;
        }
        if (this.waitOut(session, result, currentTick)) {
            return true;
        }
        final VillagerFarmCell skipped = queue.poll();
        if (unreachable(result.code())) {
            this.markUnreachable(session, skipped);
            return session.stage == VillagerFarmSession.Stage.DONE;
        }
        return false;
    }

    /** Follows a request; every farm request may walk the farmer until it ends or is cancelled. */
    private void followPending(final VillagerFarmSession session, final UUID requestId,
                               final VillagerFarmSession.PendingFamily family, final long currentTick) {
        session.pending = requestId;
        session.pendingFamily = family;
        this.workOutcomes.watch(requestId);
        session.deadlineTick = currentTick + STAGE_TIMEOUT_TICKS;
    }

    private static boolean accepted(final ApiResult<?> result) {
        return result.outcome() == ApiOutcome.ACCEPTED || result.succeeded();
    }
}
