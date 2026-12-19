package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ContainerTransferRequest;
import ai.epic.core.api.inventory.ContainerTransferRequestId;
import ai.epic.core.api.inventory.ContainerTransferStatus;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * The chest work of requests that take the village's store goods (Villagers API 3.4: a sale, and a craft order's or a
 * planting's goods from the store), for {@link VillagerRequestRunner} and its staged owners: takes the goods out of the
 * village's chests, checking current stock keeps for the unsent remainder before each new withdrawal, one Core container transfer at a time ({@code inventory().submitContainerTransfer}, {@code WITHDRAW};
 * Core walks the resident to the chest), and writes each withdrawal into the ledger as the store's goods the resident
 * owes back ({@link VillagerObligations#fetched}) in the step it is reported moved. Nothing is put back here when a request
 * ends: what the ledger still says the resident owes the store goes back later by {@link #deposit}, when the resident is
 * free and fed (Minds, as director, 2026-11-15), so a request never waits on it, a park or a restart loses nothing of it,
 * and the store's goods meanwhile count as the village's, never the resident's own spare.
 *
 * <p>Each transfer's end comes from {@link VillagerWorkOutcomes}, and what it moved from the same actor's bounded terminal status. A completion event carries no quantity: pending reads stay on the original transfer. A transfer that
 * moved less than asked, or a plan the chests no longer cover, fails {@code store_short}; one Core refuses as busy or for
 * its pause is asked again for up to {@link VillagerRequestRunner#BUSY_LIMIT_TICKS}; any other refusal or failure fails
 * with Core's code. The original confirmed transfer and its exact-chest debt update are recorded together. An unavailable
 * ledger retains the confirmed amount for another accounting attempt. A transfer cancelled at a request's end counts
 * what Core had moved. The fetch plans are memory only,
 * keyed by request. Server-thread only.</p>
 */
final class VillagerStoreErrands {
    /** Longest one transfer is followed before it is cancelled, in ticks: Core's approach may take three minutes. */
    static final long TRANSFER_LIMIT_TICKS = VillagerStorehouse.TRANSFER_TIMEOUT_TICKS;

    /** Where a step of a fetch or a deposit stands. */
    enum Step {
        /** Still working. */
        WORKING,
        /** Done. */
        DONE,
        /** Failed; see {@link Progress#code}. */
        FAILED
    }

    /**
     * How a fetch or a deposit stands.
     *
     * @param step where it stands
     * @param code the failure's code, or the working state's progress code
     */
    record Progress(Step step, String code) {
    }

    private final InventoryService inventory;
    private final VillagerWorkOutcomes outcomes;
    private final VillagerStoreStock stock;
    private final Logger logger;
    private final Map<VillagerRequestId, Errand> errands = new HashMap<>();
    /** Each character's deposit of store goods under way. */
    private final Map<UUID, Errand> deposits = new HashMap<>();
    /** Terminal native facts still needing debt accounting after their request ended. */
    private final Map<UUID, Errand> detachedAccounts = new HashMap<>();
    private VillagerObligations obligations;

    /**
     * @param inventory Core inventory, for container transfers and their status
     * @param outcomes transfer ends from Core events
     * @param stock the village's store, for the fetch plan
     * @param logger where a failed transfer is said
     */
    VillagerStoreErrands(
        final InventoryService inventory, final VillagerWorkOutcomes outcomes, final VillagerStoreStock stock, final Logger logger
    ) {
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.stock = Objects.requireNonNull(stock, "stock");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** @param obligations the ledger each withdrawal and deposit is written to */
    void obligations(final VillagerObligations obligations) {
        this.obligations = Objects.requireNonNull(obligations, "obligations");
    }

    /**
     * Advances a fetch, planning it on its first call.
     *
     * @param requestId the request
     * @param seller the resident, as captured now
     * @param capture current whole village capture for the withdrawal reserve recheck
     * @param lines what the store gives
     * @param currentTick server tick
     * @return {@code WORKING fetching_from_store}, {@code DONE} once every line is carried, or {@code FAILED}
     */
    Progress fetch(final VillagerRequestId requestId, final VillagerResidentView seller, final VillagerResidentCapture capture,
                   final List<ExchangeLine> lines, final long currentTick) {
        if (this.detachedAccounts.values().stream().anyMatch(e -> e.identityId.equals(seller.resident().identityId()))) {
            return new Progress(Step.WORKING, "waiting_for_store_accounting");
        }
        Errand errand = this.errands.get(requestId);
        if (errand == null) {
            final Optional<List<VillagerStoreStock.Fetch>> plan = this.stock.fetches(seller, lines);
            if (plan.isEmpty()) {
                return new Progress(Step.FAILED, VillagerStoreStock.STORE_SHORT);
            }
            errand = new Errand(seller.actorId(), seller.resident().identityId(), Optional.of(requestId), plan.orElseThrow());
            this.errands.put(requestId, errand);
        }
        return this.advance(errand, ContainerTransferDirection.WITHDRAW, currentTick, "fetching_from_store",
            pending -> stock.withdrawalRefusal(seller, capture, pending));
    }

    /**
     * Forgets a request's fetch at its end, cancelling a transfer under way; what Core had moved is written as owed.
     *
     * @param requestId the request
     */
    void forget(final VillagerRequestId requestId) {
        final Errand errand = this.errands.remove(requestId);
        if (errand != null) {
            this.settleInFlight(errand);
        }
    }

    /**
     * Advances a deposit of store goods a character owes back (from {@link VillagerObligations#deposits}), starting it on its
     * first call; each transfer that moved is written into the ledger as put back.
     *
     * @param deposit what to put back, and where
     * @param actorId the character's actor now
     * @param currentTick server tick
     * @return how it stands
     */
    Progress deposit(final VillagerObligations.Deposit deposit, final ActorId actorId, final long currentTick) {
        Errand errand = this.deposits.get(deposit.identityId());
        if (errand == null) {
            errand = new Errand(actorId, deposit.identityId(), Optional.empty(),
                List.of(new VillagerStoreStock.Fetch(deposit.chest(), deposit.item(), deposit.amount())));
            this.deposits.put(deposit.identityId(), errand);
        }
        final Progress progress = this.advance(errand, ContainerTransferDirection.DEPOSIT, currentTick, "returning_to_store", pending -> Optional.empty());
        if (progress.step() != Step.WORKING) {
            this.deposits.remove(deposit.identityId());
        }
        return progress;
    }

    /** @return the characters' actors walking store goods back now */
    java.util.Set<ActorId> depositing() {
        final java.util.Set<ActorId> walking = new java.util.HashSet<>();
        this.deposits.values().forEach(errand -> walking.add(errand.actorId));
        return walking;
    }

    /** @return whether a character's deposit is under way */
    boolean depositing(final UUID identityId) {
        return this.deposits.containsKey(identityId)
            || this.detachedAccounts.values().stream().anyMatch(e -> e.identityId.equals(identityId));
    }

    /** Follows admitted deposits independently of eligibility for a new one; a completed transfer is never resubmitted. */
    void pollDepositsAndAccounts(long currentTick) {
        this.detachedAccounts.values().removeIf(errand -> this.written(errand, errand.confirmed.getAsInt()));
        this.deposits.entrySet().removeIf(entry ->
            this.advance(entry.getValue(), ContainerTransferDirection.DEPOSIT, currentTick, "returning_to_store", pending -> Optional.empty()).step() != Step.WORKING);
    }

    /** Cancels every deposit under way, for a park or a stop; what Core had moved is written as put back. */
    void stopDeposits() {
        this.deposits.values().forEach(this::settleInFlight);
        this.deposits.clear();
    }

    private Progress advance(final Errand errand, final ContainerTransferDirection direction, final long currentTick, final String working,
                             final Function<Deque<VillagerStoreStock.Fetch>, Optional<String>> beforeSubmission) {
        if (errand.transfer != null) {
            if (errand.confirmed.isEmpty()) {
                final Optional<VillagerWorkOutcomes.Outcome> end = this.outcomes.outcome(errand.transfer)
                    .filter(outcome -> !"not_watched".equals(outcome.code()))
                    .or(() -> this.statusEnd(errand.transfer));
                if (end.isEmpty()) {
                    if (currentTick - errand.transferSince > TRANSFER_LIMIT_TICKS) {
                        this.settleInFlight(errand);
                        return new Progress(Step.FAILED, "store_transfer_timed_out");
                    }
                    return new Progress(Step.WORKING, working);
                }
                errand.confirmed = this.moved(errand);
                if (errand.confirmed.isEmpty()) {
                    return new Progress(Step.WORKING, "waiting_for_store_transfer_quantity");
                }
                errand.end = end.get();
            }
            final int moved = errand.confirmed.getAsInt();
            if (!this.written(errand, moved)) { return new Progress(Step.WORKING, "waiting_for_store_accounting"); }
            this.outcomes.forget(errand.transfer);
            final VillagerStoreStock.Fetch done = errand.current;
            final VillagerWorkOutcomes.Outcome result = errand.end;
            errand.transfer = null;
            errand.current = null;
            errand.confirmed = OptionalInt.empty();
            errand.end = null;
            if (moved < done.amount()) {
                return new Progress(Step.FAILED, direction == ContainerTransferDirection.DEPOSIT ? "store_deposit_short"
                    : result.completed() || moved > 0 ? VillagerStoreStock.STORE_SHORT : VillagerRequestRunner.code(result.code()));
            }
        }
        final VillagerStoreStock.Fetch next = errand.queue.peekFirst();
        if (next == null) {
            return new Progress(Step.DONE, "");
        }
        var refused = beforeSubmission.apply(errand.queue);
        if (refused.isPresent()) {
            return new Progress(Step.FAILED, refused.orElseThrow());
        }
        final ApiResult<ContainerTransferRequestId> submitted = this.inventory.submitContainerTransfer(new ContainerTransferRequest(
            VillagerOwnership.PLUGIN_KEY, errand.actorId, next.chest(), direction, next.item(), next.amount(),
            Optional.empty(), Optional.empty(), Optional.empty()));
        if (submitted.value().isEmpty()) {
            if (submitted.outcome() == ApiOutcome.CONFLICT || VillagerMutations.paused(submitted.code())) {
                if (errand.busySince < 0L) {
                    errand.busySince = currentTick;
                }
                if (currentTick - errand.busySince <= VillagerRequestRunner.BUSY_LIMIT_TICKS) {
                    return new Progress(Step.WORKING, "waiting_busy");
                }
            }
            errand.queue.pollFirst();
            return new Progress(Step.FAILED, VillagerRequestRunner.code(submitted.code()));
        }
        errand.queue.pollFirst();
        errand.busySince = -1L;
        errand.current = next;
        errand.warned = false;
        errand.direction = direction;
        errand.transfer = submitted.value().orElseThrow().value();
        errand.transferSince = currentTick;
        this.outcomes.watch(errand.transfer);
        return new Progress(Step.WORKING, working);
    }

    /** Writes what a transfer moved into the ledger: a withdrawal as owed to the store, a deposit as put back. */
    private boolean written(final Errand errand, final int moved) {
        if (moved == 0) { return true; }
        if (this.obligations == null) { return false; }
        try {
            this.obligations.storeMoved(errand.transfer, errand.actorId, errand.identityId, errand.request, errand.current.chest(),
                errand.current.item(), errand.direction, moved);
            return true;
        } catch (IOException failure) {
            if (!errand.warned) {
                this.logger.warning("Store transfer " + errand.transfer + " moved " + moved + " " + errand.current.item().value()
                    + "; accounting awaits the original receipt: " + failure.getMessage());
                errand.warned = true;
            }
            return false;
        }
    }

    /** Core's end of a transfer from its status, should the event be missed. */
    private Optional<VillagerWorkOutcomes.Outcome> statusEnd(final UUID transfer) {
        return this.inventory.containerTransferStatus(new ContainerTransferRequestId(transfer)).value()
            .flatMap(status -> switch (status.state()) {
                case COMPLETED -> Optional.of(new VillagerWorkOutcomes.Outcome(true, "completed"));
                case FAILED -> Optional.of(new VillagerWorkOutcomes.Outcome(false, "store_transfer_" + status.detailCode()));
                default -> Optional.empty();
            });
    }

    /** A completion event alone cannot distinguish full, partial and unknown transfers. */
    private OptionalInt moved(final Errand errand) {
        final var id = new ContainerTransferRequestId(errand.transfer);
        return this.moved(errand, this.inventory.containerTransferStatus(id).value());
    }

    private OptionalInt moved(final Errand errand, final Optional<ContainerTransferStatus> status) {
        if (status.isEmpty()) {
            return OptionalInt.empty();
        }
        final var end = status.orElseThrow();
        final var chest = errand.current.chest();
        final String container = chest.worldKey() + "@" + (int) Math.floor(chest.x()) + ","
            + (int) Math.floor(chest.y()) + "," + (int) Math.floor(chest.z());
        if (!end.requestId().value().equals(errand.transfer) || !end.actorId().equals(errand.actorId)
            || !end.containerId().equals(container) || end.movedAmount() > errand.current.amount()) {
            return OptionalInt.empty();
        }
        return switch (end.state()) {
            // Core can end a throw during the native move with a completion and no known count.
            case COMPLETED -> end.movedAmount() > 0 ? OptionalInt.of(end.movedAmount()) : OptionalInt.empty();
            case FAILED -> end.movedAmount() == 0 ? OptionalInt.of(0) : OptionalInt.empty();
            default -> OptionalInt.empty();
        };
    }

    /** Cancels a transfer still under way and records only a confirmed amount from its original outcome. */
    private void settleInFlight(final Errand errand) {
        if (errand.transfer == null) {
            return;
        }
        if (errand.confirmed.isEmpty()) {
            final var end = this.inventory.cancelContainerTransfer(VillagerOwnership.PLUGIN_KEY, new ContainerTransferRequestId(errand.transfer));
            errand.confirmed = this.moved(errand, end.value());
            if (errand.confirmed.isEmpty()) { errand.confirmed = this.moved(errand); }
        }
        if (errand.confirmed.isEmpty()) {
            this.logger.warning("Store transfer " + errand.transfer + " for actor " + errand.actorId.value() + " ended with no confirmed quantity.");
        } else if (!this.written(errand, errand.confirmed.getAsInt())) {
            this.detachedAccounts.put(errand.transfer, errand);
        }
        this.outcomes.forget(errand.transfer);
    }

    /** One request's fetch, or one character's deposit. */
    private static final class Errand {
        private final ActorId actorId;
        private final UUID identityId;
        private final Optional<VillagerRequestId> request;
        private final Deque<VillagerStoreStock.Fetch> queue;
        private VillagerStoreStock.Fetch current;
        private ContainerTransferDirection direction;
        private UUID transfer;
        private OptionalInt confirmed = OptionalInt.empty();
        private VillagerWorkOutcomes.Outcome end;
        private boolean warned;
        private long transferSince;
        private long busySince = -1L;

        private Errand(final ActorId actorId, final UUID identityId, final Optional<VillagerRequestId> request,
            final List<VillagerStoreStock.Fetch> plan) {
            this.actorId = actorId;
            this.identityId = identityId;
            this.request = request;
            this.queue = new ArrayDeque<>(plan);
        }
    }
}
