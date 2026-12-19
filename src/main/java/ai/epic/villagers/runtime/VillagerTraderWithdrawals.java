package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.SubmissionKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ExactContainerTransfer;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.population.VillagerTraderTripStore.LoadStep;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.bukkit.World;

/**
 * Reads and dispatches the head of a trader's durable source queue. Core owns physical movement
 * and original outcome retention. The trip store owns the queue and adoption of confirmed cargo.
 * This helper reads completed immutable replies on the server thread and keeps no world or actor
 * state in worker callbacks. Stopping the scheduler drops its polling state, leaving each original
 * request for Core and its saved key for the next scheduler.
 */
final class VillagerTraderWithdrawals {
    private static final long POLL_TICKS = 10L;

    /** A terminal moved quantity, a wait, or an original requiring review. */
    record Read(OptionalInt moved, boolean review) { }

    /** In-memory polling state for one immutable original. */
    private static final class Pending {
        private CompletableFuture<ApiResult<ExactContainerTransfer.Receipt>> reply;
        private long nextRead;
        private boolean submission;
        private Read terminal;
    }

    private final InventoryService inventory;
    private final Map<UUID, Pending> pending = new HashMap<>();

    VillagerTraderWithdrawals(InventoryService inventory) {
        this.inventory = inventory;
    }

    Read read(ActorId actor, LoadStep step, World world, long tick) {
        if (!world.getUID().equals(step.world())) return new Read(OptionalInt.empty(), true);
        var pendingStep = this.pending.computeIfAbsent(step.id(), ignored -> new Pending());
        if (pendingStep.terminal != null) return pendingStep.terminal;
        var key = new SubmissionKey("trader-withdrawal/" + step.id());
        var cell = step.chest();
        var original = new ExactContainerTransfer.Request(VillagerOwnership.PLUGIN_KEY, key, actor,
            VillagerWorldPositions.blockCenter(world, cell.x(), cell.y(), cell.z()),
            ContainerTransferDirection.WITHDRAW, step.item(), step.amount(), Optional.empty(), Optional.empty());

        if (pendingStep.reply != null && pendingStep.reply.isDone()) {
            var reply = completed(pendingStep.reply);
            pendingStep.reply = null;
            if (reply != null && reply.value().isPresent()) {
                var receipt = reply.value().orElseThrow();
                if (!original.equals(receipt.original())) {
                    pendingStep.terminal = new Read(OptionalInt.empty(), true);
                } else {
                    pendingStep.terminal = switch (receipt.state()) {
                        case COMPLETED -> new Read(OptionalInt.of(receipt.sources().stream()
                            .mapToInt(ExactContainerTransfer.Source::moved).sum()), false);
                        case REFUSED -> new Read(OptionalInt.of(0), false);
                        case REVIEW -> new Read(OptionalInt.empty(), true);
                        case PENDING -> null;
                    };
                }
            } else if (reply != null && (reply.code().equals("exact_container_key_conflict")
                || reply.outcome() == ApiOutcome.UNSUPPORTED)) {
                pendingStep.terminal = new Read(OptionalInt.empty(), true);
            } else if (!pendingStep.submission && reply != null && reply.outcome() == ApiOutcome.NOT_FOUND
                && reply.code().equals("exact_container_not_found")) {
                pendingStep.submission = true;
                pendingStep.nextRead = tick + POLL_TICKS;
                pendingStep.reply = this.inventory.submitExactContainerTransfer(original).toCompletableFuture();
            }
        }
        if (pendingStep.terminal != null) return pendingStep.terminal;
        if (pendingStep.reply == null && tick >= pendingStep.nextRead) {
            pendingStep.submission = false;
            pendingStep.nextRead = tick + POLL_TICKS;
            pendingStep.reply = this.inventory.exactContainerTransfer(original.owner(), key).toCompletableFuture();
        }
        return new Read(OptionalInt.empty(), false);
    }

    private static ApiResult<ExactContainerTransfer.Receipt> completed(
        CompletableFuture<ApiResult<ExactContainerTransfer.Receipt>> reply
    ) {
        try {
            return reply.getNow(null);
        } catch (CompletionException | java.util.concurrent.CancellationException failure) {
            return null;
        }
    }

    void forget(UUID step) {
        this.pending.remove(step);
    }

    void clear() {
        this.pending.clear();
    }
}
