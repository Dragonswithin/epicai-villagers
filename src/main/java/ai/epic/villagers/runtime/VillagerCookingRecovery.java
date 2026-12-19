package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ExactContainerTransfer;
import ai.epic.core.api.inventory.FurnaceBatch;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.role.VillagerSmeltingRecipes;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * Resumes a resident’s original food or directed smelting order on the server thread using its village
 * journal and Core's native furnace observations. Only an original receipt moves an order
 * forward. Core performs all real transfers, detects replaced or interfered-with ovens and
 * observes native recipe completions. Stock is deposited in the designated chest, and neighbour
 * orders require the original recipient’s physical receipt. Closing cancels owned approach
 * navigation and discards callback caches. Original material and receipt records survive.
 *
 * <p>How an order ends when a step does not complete depends on what Core says moved. A refused input cancels the
 * order, nothing being in the furnace. A fuel, output or storage step Core refused moved nothing: the order is kept,
 * the step is asked again under its next attempt's key after {@link #REFUSED_RETRY_TICKS}, and after
 * {@link #REFUSED_LIMIT} refusals in a row the order is retired at once with a record
 * ({@link VillagerCookingStations#retireNow}), so its furnace is free within minutes. So is an order whose next step
 * cannot be built. Review, which keeps the furnace until {@link VillagerCookingStations#retireOldReviews}, is left for
 * the cases where Core cannot say what moved. A directed product its receiver has stopped needing
 * ({@link VillagerSmeltHandover.State#RETAINED}) is likewise retired at once, its smelter keeping it. No failure of one order leaves the caller's pass.</p>
 */
final class VillagerCookingRecovery implements AutoCloseable {
    /** How long a fuel, output or storage step Core refused waits before it is asked again: half a minute. */
    static final long REFUSED_RETRY_TICKS = 600L;
    /** How many refusals in a row of such steps retire the order with a record. */
    static final int REFUSED_LIMIT = 3;
    private final VillagerCookingJournal journal;
    private final VillagerCookingStations stations;
    private final InventoryService inventory;
    private final VillagerStoreSaleTransfers transfers;
    private final Consumer<ActorId> release;
    private final Logger log;
    private final Map<UUID,ApiResult<FurnaceBatch.Status>> observations = new HashMap<>();
    private final Set<UUID> reading = new HashSet<>();
    private final Set<ActorId> active = new HashSet<>();
    private final Set<ActorId> confirmedInputs = new HashSet<>();
    private final Set<ActorId> cancelInput = new HashSet<>();
    private final Set<UUID> cancellationSent = new HashSet<>();
    private final java.util.function.ToIntBiFunction<VillagerResidentView,ItemKey> stored;
    private final Map<ActorId,VillagerSmeltingRecipes.CookingFuel> fuelWanted = new HashMap<>();
    private final Map<UUID,Long> deferred = new HashMap<>();
    private boolean open = true;
    private VillagerSmeltHandover handover;
    /** The wall clock for a retirement's record, as {@link VillagerCookingStations#retireOldReviews} is given it. */
    private java.util.function.LongSupplier wallClock = System::currentTimeMillis;

    VillagerCookingRecovery(VillagerCookingJournal journal, VillagerCookingStations stations,
                            InventoryService inventory, Consumer<ActorId> release, Logger log,
                            java.util.function.ToIntBiFunction<VillagerResidentView,ItemKey> stored) {
        this.stored = stored;
        this.journal = journal;
        this.stations = stations;
        this.inventory = inventory;
        this.transfers = new VillagerStoreSaleTransfers(inventory);
        this.release = release;
        this.log = log;
    }

    void handover(VillagerSmeltHandover handover) { this.handover=handover; }
    /** @param wallClock epoch milliseconds now, for the record of an order retired at once */
    void wallClock(java.util.function.LongSupplier wallClock) { this.wallClock = java.util.Objects.requireNonNull(wallClock); }
    Set<ActorId> activeActors() {
        if (handover==null) { return Set.copyOf(active); }
        var all=new HashSet<>(active); all.addAll(handover.active()); return Set.copyOf(all);
    }
    Optional<VillagerSmeltingRecipes.CookingFuel> needsFuel(ActorId actor) { return Optional.ofNullable(fuelWanted.get(actor)); }

    /** A subsequent Core read distinguishes an untouched input from one already in the furnace. */
    boolean preempt(ActorId actor) {
        if (handover!=null) { handover.preempt(actor); }
        if (confirmedInputs.contains(actor)) { return false; }
        var order = stations.forActor(actor).filter(row -> row.phase() == VillagerCookingJournal.Phase.ACTIVE);
        if (order.isEmpty()) { return false; }
        var batch = order.get().plan();
        try {
            if (!cancelInput.contains(actor) && !journal.stopBeforeInput(batch)) { confirmedInputs.add(actor); return false; }
            cancelInput.add(actor);
            cancelApproach(batch);
            return true;
        } catch (IOException failure) {
            cancelInput.add(actor);
            cancelApproach(batch);
            log.warning("Cannot persist cancellation of original cooking intake " + batch.id() + ": " + failure.getMessage());
            return true;
        }
    }

    /** Reserve before publishing any physical work. A reopened reservation also recovers a crash before prepare. */
    void admit(VillagerCookingBatch batch) throws IOException { stations.reserve(batch); }

    void advance(VillagerCookingJournal.Order order, Optional<VillagerResidentView> subject, boolean free,
                 boolean villageMayCook, long tick) {
        advance(order,subject,free,villageMayCook,true,tick);
    }

    void advance(VillagerCookingJournal.Order order, Optional<VillagerResidentView> subject, boolean free,
                 boolean villageMayCook, boolean allowIntake, long tick) {
        VillagerCookingBatch batch = order.plan();
        if (order.phase() != VillagerCookingJournal.Phase.ACTIVE || tick < deferred.getOrDefault(batch.id(),0L)) { return; }
        try {
            boolean changed = subject.filter(view -> VillagerCookingBatch.Recipient.of(view).isPresent() && !batch.matches(view)).isPresent();
            boolean canMove = free && subject.filter(batch::matches).isPresent();
            List<VillagerCookingJournal.Move> moves = journal.movements(batch);
            if (moves.isEmpty()) {
                journal.prepare(batch,VillagerCookingJournal.Role.INPUT,batch.input());
                moves = journal.movements(batch);
            }
            var pending = moves.stream().filter(move -> move.state().isEmpty()).findFirst();
            if (pending.isPresent()) {
                reconcile(batch,pending.get(),canMove && (allowIntake || pending.get().role()!=VillagerCookingJournal.Role.INPUT),villageMayCook,changed,tick);
                return;
            }
            // A fuel, output or storage movement Core refused moved nothing: it is a closed attempt, not a failure of the
            // order, and the step is asked again below under its next attempt's key.
            var failed = moves.stream().filter(move -> move.state().filter(state -> state != ExactContainerTransfer.State.COMPLETED).isPresent())
                .filter(move -> move.role() == VillagerCookingJournal.Role.INPUT
                    || move.state().orElseThrow() != ExactContainerTransfer.State.REFUSED).findFirst();
            if (failed.isPresent()) {
                var original = failed.get();
                var end = original.role() == VillagerCookingJournal.Role.INPUT
                    && original.state().orElseThrow() == ExactContainerTransfer.State.REFUSED
                    ? VillagerCookingJournal.Phase.CANCELLED : VillagerCookingJournal.Phase.REVIEW;
                finish(batch,end,"recovered original transfer " + original.state().orElseThrow());
                return;
            }
            if (VillagerCookingJournal.refusedInARow(moves) >= REFUSED_LIMIT) {
                // Recorded before a restart, or before the retirement could be written.
                retire(batch,"Core refused its last " + REFUSED_LIMIT + " steps in a row and nothing moved");
                return;
            }
            var input = moves.getFirst();
            if (input.role() != VillagerCookingJournal.Role.INPUT || input.moved() == 0) {
                finish(batch,VillagerCookingJournal.Phase.REVIEW,"original input has no qualified quantity");
                return;
            }
            confirmedInputs.add(batch.actor());
            cancelInput.remove(batch.actor());
            var shelves = VillagerCookingJournal.remainingStorage(batch,moves);
            if (!shelves.isEmpty()) {
                if (changed) { finish(batch,VillagerCookingJournal.Phase.REVIEW,"original resident changed before storage"); }
                else if (canMove) { journal.prepare(batch,VillagerCookingJournal.Role.STORAGE,shelves.getFirst()); }
                return;
            }
            var deliveries=journal.remainingDeliveries(batch,moves);
            if (!deliveries.isEmpty()) {
                if (handover == null) { return; }
                var due=deliveries.getFirst();
                var result=handover.advance(batch,due,tick);
                if (result.state()==VillagerSmeltHandover.State.COMPLETE) {
                    journal.delivered(batch,due,result.receipt().orElseThrow());
                    handover.settled(batch.id());
                } else if (result.state()==VillagerSmeltHandover.State.REVIEW) {
                    finish(batch,VillagerCookingJournal.Phase.REVIEW,"original worker handover unresolved");
                } else if (result.state()==VillagerSmeltHandover.State.RETAINED) {
                    retire(batch,"its receiver no longer needs the " + due.amount() + " " + batch.cooked().value()
                        + " taken out, so its smelter keeps them");
                }
                return;
            }
            int collected = moves.stream().filter(move -> move.role() == VillagerCookingJournal.Role.OUTPUT)
                .mapToInt(VillagerCookingJournal.Move::moved).sum();
            if (collected == input.moved()) {
                // The original guarded claims and shelf receipts survive later replacement of a completed oven.
                finish(batch,VillagerCookingJournal.Phase.DONE,batch.shelves() ? "original products stored" : batch.recipient().isPresent()
                    ? "original worker received every directed product" : "original products retained by their receiving worker");
                return;
            }
            if (changed) { finish(batch,VillagerCookingJournal.Phase.REVIEW,"original resident changed"); return; }
            var observed = observe(batch);
            if (observed == null || observed.value().isEmpty()) { return; }
            var status = observed.value().orElseThrow();
            if (!status.input().original().equals(batch.input()) || !status.input().body().equals(batch.body())
                    || !input.operation().equals(Optional.of(status.input().operation().value()))
                    || !input.sources().equals(status.input().sources()) || status.state() == FurnaceBatch.State.REVIEW
                    || status.rawRemaining() + status.produced() != input.moved() || status.collected() != collected) {
                finish(batch,VillagerCookingJournal.Phase.REVIEW,status.detail());
                return;
            }
            fuelWanted.remove(batch.actor());
            if (status.state() == FurnaceBatch.State.COMPLETE) {
                finish(batch,VillagerCookingJournal.Phase.REVIEW,"native completion before every original output was claimed");
            } else if (canMove && status.available() > 0) {
                var claim = batch.output(input.operation().orElseThrow(),collected,status.available());
                journal.prepare(batch,VillagerCookingJournal.Role.OUTPUT,
                    VillagerCookingBatch.attempt(claim,VillagerCookingJournal.refused(moves,claim.key())));
            } else if (canMove && !status.fueled() && status.rawRemaining() > 0) {
                var carried = inventory.snapshot(batch.actor()).value().map(value -> value.aggregateCounts()).orElse(Map.of());
                var funding = VillagerSmeltingRecipes.cookingFuel(status.rawRemaining(),carried,
                    key -> stored.applyAsInt(subject.orElseThrow(),key));
                if (funding.isEmpty()) { return; }
                if (!funding.get().inHand()) { fuelWanted.put(batch.actor(),funding.get()); return; }
                var fuel = funding.get().fuel();
                var request = batch.fuel(input.operation().orElseThrow(),status.produced(),fuel.item(),fuel.count());
                if (moves.stream().anyMatch(move -> VillagerCookingBatch.firstKey(move.request().key()).equals(request.key())
                        && move.state().filter(state -> state == ExactContainerTransfer.State.REFUSED).isEmpty())) {
                    // A confirmed deposit may have just been lit. Wait for native production before authorizing more fuel.
                    return;
                }
                journal.prepare(batch,VillagerCookingJournal.Role.FUEL,
                    VillagerCookingBatch.attempt(request,VillagerCookingJournal.refused(moves,request.key())));
            }
        } catch (IllegalArgumentException unbuildable) {
            // A step whose terms cannot be built is not built on a later pass either. Left uncaught it would leave the
            // host's pass for every village on every look (the class of fault of 2026-11-29 on the test server, "Invalid
            // resident cooking order", 187 times in two hours). The order ends with its reason, and its furnace is free.
            try {
                retire(batch,"its next step cannot be built (" + unbuildable.getMessage() + ")");
            } catch (IOException | RuntimeException unwritten) {
                deferred.put(batch.id(),tick + 200);
                log.warning("Resident cooking " + batch.id() + " retained at original furnace: its next step cannot be built ("
                    + unbuildable.getMessage() + "), and its retirement was not written: " + unwritten.getMessage());
            }
        } catch (IOException | IllegalStateException malformed) {
            deferred.put(batch.id(),tick + 200);
            log.warning("Resident cooking " + batch.id() + " retained at original furnace: " + malformed.getMessage());
        }
    }

    private void reconcile(VillagerCookingBatch batch, VillagerCookingJournal.Move move, boolean free,
                           boolean villageMayCook, boolean changed, long tick) throws IOException {
        boolean ingredient = move.role() == VillagerCookingJournal.Role.INPUT;
        if (ingredient && !cancelInput.contains(batch.actor()) && (batch.cooking() && !villageMayCook || journal.stopping(batch))) {
            preempt(batch.actor());
        }
        boolean stopping = ingredient && cancelInput.contains(batch.actor());
        var read = transfers.read(move.request(),batch.body(),tick,() -> {
            if (!free || stopping) { return false; }
            release.accept(batch.actor());
            active.add(batch.actor());
            return true;
        });
        var receipt = transfers.original(move.request().key());
        switch (read.state()) {
            case LOOKING -> { }
            case PENDING -> {
                active.add(batch.actor());
                if (stopping) { cancelApproach(batch); }
            }
            case ABSENT -> {
                active.remove(batch.actor());
                if (changed) {
                    transfers.release(move.request().key());
                    finish(batch,VillagerCookingJournal.Phase.REVIEW,"original body changed before transfer");
                } else if (stopping) {
                    stations.cancelAbsentInput(batch);
                    forget(batch);
                    transfers.release(move.request().key());
                }
            }
            case COMPLETE, REFUSED, REVIEW -> {
                active.remove(batch.actor());
                if (receipt.isPresent() && receipt.get().state() != ExactContainerTransfer.State.PENDING) {
                    journal.observe(batch,receipt.get());
                    if (ingredient && read.state() == VillagerStoreSaleTransfers.State.COMPLETE) {
                        confirmedInputs.add(batch.actor());
                    }
                    cancellationSent.remove(receipt.get().operation().value());
                }
                transfers.release(move.request().key());
                if (read.state() == VillagerStoreSaleTransfers.State.REFUSED && ingredient && receipt.isPresent()) {
                    finish(batch,VillagerCookingJournal.Phase.CANCELLED,"Core refused original input");
                } else if (read.state() == VillagerStoreSaleTransfers.State.REFUSED && receipt.isPresent()
                        && receipt.get().state() == ExactContainerTransfer.State.REFUSED) {
                    refused(batch,move,receipt.get(),tick);
                } else if (read.state() != VillagerStoreSaleTransfers.State.COMPLETE) {
                    finish(batch,VillagerCookingJournal.Phase.REVIEW,"Core could not confirm the original movement");
                }
            }
        }
    }

    /**
     * Keeps an order whose fuel, output or storage step Core refused. A refused receipt says nothing moved (Core marks
     * a transfer refused only before any inventory movement), so nothing is unknown and a review has nothing to wait
     * for. Live 2026-11-29 on the test server: a refused step sent a copper order to review at 21:38:56, and its village's
     * furnace was free again only at 22:00:46, after the game day a review stands. The refused movement stays in the
     * journal; the step is asked again under its next attempt's key once {@link #REFUSED_RETRY_TICKS} have passed, and
     * the {@link #REFUSED_LIMIT}th refusal in a row retires the order at once with a record.
     */
    private void refused(VillagerCookingBatch batch, VillagerCookingJournal.Move move, ExactContainerTransfer.Receipt receipt,
                         long tick) throws IOException {
        int row = VillagerCookingJournal.refusedInARow(journal.movements(batch));
        String step = move.role().name().toLowerCase(java.util.Locale.ROOT) + " step (" + receipt.detail() + ")";
        if (row >= REFUSED_LIMIT) {
            retire(batch,"Core refused its " + step + ", the last of " + row + " refusals in a row, and nothing moved");
            return;
        }
        deferred.put(batch.id(),tick + REFUSED_RETRY_TICKS);
        log.info("Resident cooking " + batch.id() + " at " + batch.furnace() + " for actor " + batch.actor().value()
            + " keeps its order: Core refused its " + step + " and nothing moved; the step is tried again in "
            + REFUSED_RETRY_TICKS / 20L + " s (refusal " + row + " of " + REFUSED_LIMIT + " in a row).");
    }

    /** Ends an order that cannot go on, with the record a retired review gets, and frees its furnace and smelter now. */
    private void retire(VillagerCookingBatch batch, String reason) throws IOException {
        stations.retireNow(batch,wallClock.getAsLong(),reason + "; retired with a record");
        forget(batch);
        log.info("Smelting order " + batch.id() + " for " + batch.cooked().value() + " in village " + batch.village()
            + " is retired with a record: " + reason + ". The furnace at " + batch.furnace().x() + "," + batch.furnace().y() + ","
            + batch.furnace().z() + " is free again, and what it still holds is taken out by the next smelter.");
    }

    private void cancelApproach(VillagerCookingBatch batch) {
        transfers.original(batch.key("input")).filter(original -> original.state() == ExactContainerTransfer.State.PENDING)
            .filter(original -> cancellationSent.add(original.operation().value()))
            .ifPresent(original -> VillagerCoreCancels.transfer(inventory,original.operation().value()));
    }

    /** One server-thread completion per request. A later poll obtains a fresh native station observation. */
    private ApiResult<FurnaceBatch.Status> observe(VillagerCookingBatch batch) {
        var result = observations.remove(batch.id());
        if (result != null || !reading.add(batch.id())) { return result; }
        try {
            inventory.furnaceBatch(VillagerOwnership.PLUGIN_KEY,batch.key("input")).whenComplete((answer,error) -> {
                if (!open) { return; }
                reading.remove(batch.id());
                if (error == null && answer != null) { observations.put(batch.id(),answer); }
            });
        } catch (RuntimeException failure) { reading.remove(batch.id()); }
        return observations.remove(batch.id());
    }

    private void finish(VillagerCookingBatch batch, VillagerCookingJournal.Phase next, String reason) throws IOException {
        stations.finish(batch,next);
        forget(batch);
        log.info("Resident cooking " + batch.id() + " at " + batch.furnace() + " for actor " + batch.actor().value()
            + " reached " + next + ": " + reason);
    }

    private void forget(VillagerCookingBatch batch) {
        active.remove(batch.actor());
        confirmedInputs.remove(batch.actor());
        cancelInput.remove(batch.actor());
        fuelWanted.remove(batch.actor());
        deferred.remove(batch.id());
        observations.remove(batch.id());
        if (handover!=null) { handover.settled(batch.id()); }
    }

    @Override public void close() {
        open = false;
        transfers.close();
        if (handover!=null) { handover.close(); }
        observations.clear();
        reading.clear();
        active.clear();
        confirmedInputs.clear();
        cancelInput.clear();
        cancellationSent.clear();
        fuelWanted.clear();
        deferred.clear();
    }
}
