package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.control.ControlRequestId;
import ai.epic.core.api.control.ControlService;
import ai.epic.core.api.inventory.ContainerTransferRequestId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.role.VillagerWorkTool;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Advances one {@link VillagerHerdSession} through its stages with Core's directed mechanisms.
 *
 * <p>A breeding session whose keeper carries less feed than it has animals first withdraws
 * {@link VillagerHerdRequests#FEED_WITHDRAWAL} of the kind's first feed (only the missing pair
 * quantity for a crop farmer) from the village storage
 * nearest the keeper; storage that lacks it ends the session. Each animal is then re-read
 * ({@link VillagerHerdSurvey#read}) and, while still ready, dry and within its village's band
 * ({@link VillagerAnimal#withinBand}), gets one {@code USE_HELD_ITEM} entity
 * interaction: shears in hand ({@link VillagerWorkTools}: only carried shears; a shepherd or weaver
 * without them wishes for them) for a
 * sheep to shear, a carried feed item in hand for an adult to breed. A shearing session then
 * picks up each wool color that fell (at most {@link #MAX_PICKUPS_PER_ITEM} stacks of each) and,
 * once {@link #WOOL_DEPOSIT_THRESHOLD} wool is carried, deposits it in the storage nearest the
 * keeper. An animal that is gone, no longer ready, or refused is skipped; a refusal that says
 * the capability is gone or the body is lost, or a stage that outlives
 * {@link #STAGE_TIMEOUT_TICKS}, sets the session {@code DONE}. Core's refusals while another walk
 * or interaction drives the keeper ({@link #WAITABLE}) are waited out until the stage's deadline.
 * Request ends come from {@link VillagerWorkOutcomes}. Server-thread only.</p>
 */
final class VillagerHerdSessionRunner {
    static final long STAGE_TIMEOUT_TICKS = 1_200L;
    static final int MAX_PICKUPS_PER_ITEM = 4;
    /**
     * Wool a keeper carries before it walks to the chest with it. It was 32, half a stack; a village's string is made
     * from the wool its chests hold ("Sheep's wool can be crafted into string"), and with a few
     * sheep 32 is many shearings away, so the first rod waited on it. Eight wool is thirty-two string.
     */
    static final int WOOL_DEPOSIT_THRESHOLD = 8;
    /** Core's refusals while another request drives the keeper; worth waiting out. */
    static final Set<String> WAITABLE = Set.of("actor_navigation_active", "navigation_active", "entity_interaction_active");

    /** How a session start went. */
    enum Start {
        /** Work is under way. */
        STARTED,
        /** Another request still drives the keeper; try again soon, it is no failure. */
        RETRY,
        /** The session could not start. */
        FAILED
    }

    private final ControlService control;
    private final InventoryService inventory;
    private final VillagerWorkTools tools;
    private final VillagerWorkOutcomes workOutcomes;
    private final VillagerHerdSurvey survey;
    private final VillagerVillageFeatureCatalog features;

    VillagerHerdSessionRunner(
        final ControlService control,
        final InventoryService inventory,
        final VillagerWorkOutcomes workOutcomes,
        final VillagerHerdSurvey survey,
        final VillagerVillageFeatureCatalog features
    ) {
        this.control = control;
        this.inventory = inventory;
        this.tools = new VillagerWorkTools(inventory);
        this.workOutcomes = workOutcomes;
        this.survey = survey;
        this.features = features;
    }

    /**
     * Starts the session: the feed withdrawal a breeding needs, or the first animal.
     *
     * @return whether work is under way, should be retried, or failed
     */
    Start start(final VillagerHerdSession session, final long currentTick) {
        if(session.product==VillagerHerdSession.Product.EGG) {
            if(!session.productCurrent.getAsBoolean() || !VillagerFarmProducts.eggNeeded(this.counts(session))) { return Start.FAILED; }
            session.enter(VillagerHerdSession.Stage.EGG,currentTick,STAGE_TIMEOUT_TICKS);
            final var result=this.inventory.submitPickup(new ai.epic.core.api.inventory.PickupRequest(
                ai.epic.villagers.subject.VillagerOwnership.PLUGIN_KEY,session.actorId,Optional.of(session.animals.getFirst()),
                Optional.of(session.dropItem),32,1,Optional.empty(),Optional.empty()));
            if(accepted(result)) { this.follow(session,result.value().orElseThrow().value(),currentTick); return Start.STARTED; }
            return waitable(result) ? Start.RETRY : Start.FAILED;
        }
        if (session.product==VillagerHerdSession.Product.NONE && !session.shearing && this.carriedFeed(session) < session.animals.size()) {
            if(session.farmer) { session.feedWithdrawal=session.animals.size()-this.carriedFeed(session); }
            final Optional<VillagerVillageFeatureCatalog.Feature> storage = this.features.nearest(
                session.villageKey, VillagerVillageFeatureKind.STORAGE, session.from
            );
            if (storage.isEmpty()) {
                session.stage = VillagerHerdSession.Stage.DONE;
                return Start.FAILED;
            }
            final VillagerVillageFeatureCatalog.Feature chest = storage.orElseThrow();
            session.enter(VillagerHerdSession.Stage.SUPPLY, currentTick, STAGE_TIMEOUT_TICKS);
            final ApiResult<ContainerTransferRequestId> withdrawal = this.inventory.submitContainerTransfer(
                VillagerHerdRequests.withdrawFeed(
                    session, VillagerWorldPositions.blockCenter(session.world, chest.x(), chest.y(), chest.z())
                )
            );
            if (accepted(withdrawal)) {
                this.follow(session, withdrawal.value().orElseThrow().value(), currentTick);
                return Start.STARTED;
            }
            session.stage = VillagerHerdSession.Stage.DONE;
            return waitable(withdrawal) ? Start.RETRY : Start.FAILED;
        }
        session.enter(VillagerHerdSession.Stage.TEND, currentTick, STAGE_TIMEOUT_TICKS);
        this.tend(session, currentTick);
        if (session.pending != null) {
            return Start.STARTED;
        }
        return session.stage == VillagerHerdSession.Stage.DONE ? Start.FAILED : Start.RETRY;
    }

    /** Acts on the session's ended request and submits the next one. */
    void advance(final VillagerHerdSession session, final long currentTick) {
        switch (session.stage) {
            case SUPPLY -> this.supply(session, currentTick);
            case TEND -> this.tend(session, currentTick);
            case COLLECT -> this.collect(session, currentTick);
            case DEPOSIT -> this.deposit(session, currentTick);
            case EGG -> {
                if(this.awaitPending(session,currentTick).isPresent()) { session.stage=VillagerHerdSession.Stage.DONE; }
            }
            case DONE -> {
            }
        }
    }

    /**
     * Stops tracking the session's request. One still running, which may be walking the keeper, is
     * cancelled in Core first ({@link VillagerCoreCancels#any}); only one the cancel did not stop is
     * kept.
     *
     * @return the id of that still-running request, to keep the keeper driven until its end
     */
    Optional<UUID> release(final VillagerHerdSession session) {
        final boolean carried = this.carries(session);
        final UUID pending = session.pending;
        session.pending = null;
        if (carried && !VillagerCoreCancels.any(this.inventory, this.control, null, pending)) {
            return Optional.of(pending);
        }
        this.workOutcomes.forget(pending);
        return Optional.empty();
    }

    /**
     * @return true while the keeper's request is unfinished; it may be walking the keeper, so until
     *     it ends or {@link #release} cancels it no resident request can stop the body
     */
    boolean carries(final VillagerHerdSession session) {
        return session.pending != null && this.workOutcomes.outcome(session.pending).isEmpty();
    }

    private void supply(final VillagerHerdSession session, final long currentTick) {
        final Optional<VillagerWorkOutcomes.Outcome> outcome = this.awaitPending(session, currentTick);
        if (outcome.isEmpty()) {
            return;
        }
        if (!outcome.orElseThrow().completed()) {
            session.stage = VillagerHerdSession.Stage.DONE;
            return;
        }
        session.enter(VillagerHerdSession.Stage.TEND, currentTick, STAGE_TIMEOUT_TICKS);
        this.tend(session, currentTick);
    }

    private void tend(final VillagerHerdSession session, final long currentTick) {
        if (session.pending != null) {
            final Optional<VillagerWorkOutcomes.Outcome> outcome = this.awaitPending(session, currentTick);
            if (outcome.isEmpty()) {
                return;
            }
            if (outcome.orElseThrow().completed()) {
                session.tended++;
                if (session.pendingWool != null) {
                    session.woolSeen.add(session.pendingWool);
                }
            }
            session.pendingWool = null;
        }
        while (!session.tendQueue.isEmpty()) {
            final UUID target = session.tendQueue.peek();
            final Optional<VillagerAnimal> animal = this.survey.read(session.world, target)
                .filter(read -> read.withinBand(session.villageY))
                .filter(session.admissible)
                .filter(read -> session.product==VillagerHerdSession.Product.MILK ? read.milkable() : session.shearing ? read.shearable() : read.breedable());
            if (animal.isEmpty()) {
                session.tendQueue.poll();
                continue;
            }
            if (!this.holdForWork(session)) {
                break;
            }
            final ApiResult<ControlRequestId> result =
                this.control.submitEntityInteraction(VillagerHerdRequests.use(session, target));
            if (accepted(result)) {
                session.tendQueue.poll();
                session.pendingWool = animal.orElseThrow().wool().orElse(null);
                this.follow(session, result.value().orElseThrow().value(), currentTick);
                return;
            }
            if (closed(result)) {
                session.stage = VillagerHerdSession.Stage.DONE;
                return;
            }
            if (this.waitOut(session, result, currentTick)) {
                return;
            }
            session.tendQueue.poll();
        }
        session.tendQueue.clear();
        if (session.shearing && !session.woolSeen.isEmpty()) {
            session.collectQueue.addAll(session.woolSeen);
            session.pickupsOfItem = 0;
            session.enter(VillagerHerdSession.Stage.COLLECT, currentTick, STAGE_TIMEOUT_TICKS);
            this.collect(session, currentTick);
            return;
        }
        this.beginDeposit(session, currentTick);
    }

    /** Takes shears or a carried feed item in hand. */
    private boolean holdForWork(final VillagerHerdSession session) {
        if(session.product==VillagerHerdSession.Product.MILK) {
            return VillagerFarmProducts.milkNeeded(this.counts(session))
                && this.tools.holdCarried(session.actorId,VillagerFarmProducts.BUCKET);
        }
        if (session.shearing) {
            return this.tools.holdTool(session.actorId, VillagerWorkTool.SHEARS::matches).isPresent();
        }
        final Map<ItemKey, Integer> counts = this.counts(session);
        return session.kind.feed().stream()
            .filter(feed -> counts.getOrDefault(feed, 0) > 0)
            .findFirst()
            .filter(feed -> this.tools.holdCarried(session.actorId, feed))
            .isPresent();
    }

    private void collect(final VillagerHerdSession session, final long currentTick) {
        if (session.pending != null) {
            final Optional<VillagerWorkOutcomes.Outcome> outcome = this.awaitPending(session, currentTick);
            if (outcome.isEmpty()) {
                return;
            }
            session.dropEntity = null;
            session.dropItem = null;
            session.pickupsOfItem++;
            if (!outcome.orElseThrow().completed() || session.pickupsOfItem >= MAX_PICKUPS_PER_ITEM) {
                session.collectQueue.poll();
                session.pickupsOfItem = 0;
            }
        }
        while (!session.collectQueue.isEmpty()) {
            final ItemKey wool = session.collectQueue.peek();
            final var source = session.dropOrigins.get().stream()
                .filter(fact -> VillagerFarmProducts.availableDrop(fact, wool)).findFirst();
            if (source.isEmpty()) {
                session.collectQueue.poll();
                session.pickupsOfItem = 0;
                continue;
            }
            session.dropItem = wool;
            session.dropEntity = source.orElseThrow().entityId();
            final ApiResult<PickupRequestId> result = this.inventory.submitPickup(
                VillagerHerdRequests.pickup(session, wool, session.dropEntity)
            );
            if (accepted(result)) {
                this.follow(session, result.value().orElseThrow().value(), currentTick);
                return;
            }
            session.dropEntity = null;
            session.dropItem = null;
            if (this.waitOut(session, result, currentTick)) {
                return;
            }
            session.collectQueue.poll();
            session.pickupsOfItem = 0;
        }
        this.beginDeposit(session, currentTick);
    }

    private void beginDeposit(final VillagerHerdSession session, final long currentTick) {
        final Map<ItemKey, Integer> wool = new LinkedHashMap<>();
        if (session.shearing) {
            this.counts(session).forEach((item, count) -> {
                if (isWool(item) && count > 0) {
                    wool.put(item, count);
                }
            });
        }
        final int carried = wool.values().stream().mapToInt(Integer::intValue).sum();
        final Optional<VillagerVillageFeatureCatalog.Feature> storage = carried >= WOOL_DEPOSIT_THRESHOLD
            ? this.features.nearest(session.villageKey, VillagerVillageFeatureKind.STORAGE, session.from)
            : Optional.empty();
        if (storage.isEmpty()) {
            session.stage = VillagerHerdSession.Stage.DONE;
            return;
        }
        final VillagerVillageFeatureCatalog.Feature chest = storage.orElseThrow();
        session.container = VillagerWorldPositions.blockCenter(session.world, chest.x(), chest.y(), chest.z());
        session.depositQueue.addAll(wool.entrySet());
        session.enter(VillagerHerdSession.Stage.DEPOSIT, currentTick, STAGE_TIMEOUT_TICKS);
        this.deposit(session, currentTick);
    }

    private void deposit(final VillagerHerdSession session, final long currentTick) {
        if (session.pending != null) {
            if (this.awaitPending(session, currentTick).isEmpty()) {
                return;
            }
            session.depositQueue.poll();
        }
        if (session.depositQueue.isEmpty()) {
            session.stage = VillagerHerdSession.Stage.DONE;
            return;
        }
        final Map.Entry<ItemKey, Integer> next = session.depositQueue.peek();
        final ApiResult<ContainerTransferRequestId> result = this.inventory.submitContainerTransfer(
            VillagerHerdRequests.deposit(session, next.getKey(), next.getValue())
        );
        if (accepted(result)) {
            this.follow(session, result.value().orElseThrow().value(), currentTick);
        } else if (!this.waitOut(session, result, currentTick)) {
            session.stage = VillagerHerdSession.Stage.DONE;
        }
    }

    private int carriedFeed(final VillagerHerdSession session) {
        final Map<ItemKey, Integer> counts = this.counts(session);
        return session.kind.feed().stream().mapToInt(feed -> counts.getOrDefault(feed, 0)).sum();
    }

    private Map<ItemKey, Integer> counts(final VillagerHerdSession session) {
        return this.inventory.snapshot(session.actorId).value()
            .map(snapshot -> snapshot.aggregateCounts())
            .orElse(Map.of());
    }

    private Optional<VillagerWorkOutcomes.Outcome> awaitPending(
        final VillagerHerdSession session,
        final long currentTick
    ) {
        final Optional<VillagerWorkOutcomes.Outcome> outcome = this.workOutcomes.outcome(session.pending);
        if (outcome.isEmpty()) {
            if (session.overdue(currentTick)) {
                session.stage = VillagerHerdSession.Stage.DONE;
            }
            return Optional.empty();
        }
        this.workOutcomes.forget(session.pending);
        session.pending = null;
        return outcome;
    }

    /** Waits out Core's conflict while another request drives the keeper; an overdue stage ends the session. */
    private boolean waitOut(final VillagerHerdSession session, final ApiResult<?> result, final long currentTick) {
        if (session.overdue(currentTick)) {
            session.stage = VillagerHerdSession.Stage.DONE;
            return true;
        }
        return waitable(result);
    }

    private void follow(final VillagerHerdSession session, final UUID requestId, final long currentTick) {
        session.pending = requestId;
        this.workOutcomes.watch(requestId);
        session.deadlineTick = currentTick + STAGE_TIMEOUT_TICKS;
    }

    static boolean isWool(final ItemKey item) {
        return item.value().startsWith("minecraft:") && item.value().endsWith("_wool");
    }

    private static boolean waitable(final ApiResult<?> result) {
        return result.outcome() == ApiOutcome.CONFLICT && WAITABLE.contains(result.code()) || VillagerMutations.paused(result.code());
    }

    private static boolean closed(final ApiResult<?> result) {
        return !VillagerMutations.paused(result.code()) && (result.outcome() == ApiOutcome.UNAVAILABLE
            || result.outcome() == ApiOutcome.UNAUTHORIZED || result.outcome() == ApiOutcome.UNSUPPORTED);
    }

    private static boolean accepted(final ApiResult<?> result) {
        return result.outcome() == ApiOutcome.ACCEPTED || result.succeeded();
    }
}
