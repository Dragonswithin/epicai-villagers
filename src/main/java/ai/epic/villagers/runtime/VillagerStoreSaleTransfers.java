package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.SubmissionKey;
import ai.epic.core.api.inventory.ExactContainerTransfer;
import ai.epic.core.api.inventory.InventoryService;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

/**
 * Adopts original Core transfer observations for store trade and village cooking on the main thread. The caller supplies
 * fresh village and original-body permission on each real submission. Queries survive
 * a restart through Core's durable key. A refused, mismatched or uncertain operation has
 * no monetary authority. Leaving an order only discards this observer's volatile cache.
 */
final class VillagerStoreSaleTransfers implements AutoCloseable {
    enum State { LOOKING, ABSENT, PENDING, COMPLETE, REFUSED, REVIEW }

    /** A confirmed physical receipt is available only in COMPLETE. */
    record Read(State state, Optional<ExactContainerTransfer.Receipt> confirmed) {
        Read(State state) { this(state,Optional.empty()); }
    }

    private static final class Pending {
        final ExactContainerTransfer.Request request;
        final UUID body;
        Read result = new Read(State.LOOKING);
        ExactContainerTransfer.Receipt observed;
        boolean waiting;
        long again;
        Pending(ExactContainerTransfer.Request request, UUID body) { this.request=request; this.body=body; }
    }

    private final InventoryService core;
    private final Map<SubmissionKey,Pending> entries = new HashMap<>();
    private boolean active = true;

    VillagerStoreSaleTransfers(InventoryService core) { this.core = Objects.requireNonNull(core); }

    /** Polls one original. A true submission permission is used only for an original known to be absent. */
    Read read(ExactContainerTransfer.Request request, UUID body, long tick, Supplier<Boolean> maySubmit) {
        if (!active) { return new Read(State.LOOKING); }
        var entry = entries.computeIfAbsent(request.key(),ignored -> new Pending(request,body));
        if (!entry.request.equals(request) || !entry.body.equals(body)) { return new Read(State.REVIEW); }
        if (entry.waiting || entry.result.state() == State.COMPLETE || entry.result.state() == State.REVIEW
                || entry.result.state() == State.REFUSED) { return entry.result; }
        if (entry.result.state() != State.ABSENT && tick >= entry.again) {
            begin(entry,tick,false);
        }
        if (!entry.waiting && entry.result.state() == State.ABSENT && maySubmit.get()) {
            // No asynchronous gap between this fresh permission and Core's synchronous binding of the body.
            entry.result = new Read(State.LOOKING);
            begin(entry,tick,true);
        }
        return entry.result;
    }

    private void begin(Pending entry, long tick, boolean submit) {
        entry.waiting = true;
        entry.again = tick + 10;
        try {
            CompletionStage<ApiResult<ExactContainerTransfer.Receipt>> stage = submit
                ? core.submitExactContainerTransfer(entry.request) : core.exactContainerTransfer(entry.request.owner(),entry.request.key());
            stage.whenComplete((answer,error) -> {
                if (!active || entries.get(entry.request.key()) != entry) { return; }
                entry.waiting = false;
                if (error != null || answer == null) { entry.result = new Read(State.LOOKING); return; }
                if (!submit && answer.outcome() == ApiOutcome.NOT_FOUND && "exact_container_not_found".equals(answer.code())) {
                    entry.result = new Read(State.ABSENT);
                    return;
                }
                if (answer.value().isEmpty()) {
                    // On an uncertain submit, always read the same original key again. A
                    // pre-admission refusal cannot establish an observed physical quantity.
                    entry.result = new Read(!submit && answer.outcome() == ApiOutcome.CONFLICT ? State.REVIEW : State.LOOKING);
                    return;
                }
                var receipt = answer.value().orElseThrow();
                if (!receipt.original().equals(entry.request) || !receipt.body().equals(entry.body)) {
                    entry.result = new Read(State.REVIEW);
                    return;
                }
                entry.observed = receipt;
                entry.result = switch (receipt.state()) {
                    case COMPLETED -> new Read(State.COMPLETE,Optional.of(receipt));
                    case PENDING -> new Read(State.PENDING);
                    case REFUSED -> new Read(State.REFUSED);
                    case REVIEW -> new Read(State.REVIEW);
                };
            });
        } catch (RuntimeException unavailable) {
            entry.waiting = false;
            entry.result = new Read(State.LOOKING);
        }
    }

    /** The last original Core receipt allows cancellation of its actual still-approaching transfer. */
    Optional<ExactContainerTransfer.Receipt> original(SubmissionKey key) {
        return Optional.ofNullable(entries.get(key)).map(entry -> entry.observed);
    }

    void release(SubmissionKey key) { entries.remove(key); }

    void release(UUID session) {
        var prefix = "store/" + session + "/";
        entries.keySet().removeIf(key -> key.value().startsWith(prefix));
    }

    @Override public void close() { active=false; entries.clear(); }
}
