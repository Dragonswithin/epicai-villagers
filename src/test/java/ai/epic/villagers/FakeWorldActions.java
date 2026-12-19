package ai.epic.villagers;

import static ai.epic.villagers.VillagerCoreApiFixture.failure;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.world.WorldActionDrop;
import ai.epic.core.api.world.WorldActionReceipt;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.core.api.world.WorldActionStatus;
import java.util.ArrayList;
import java.util.List;

/**
 * World-action double that accepts or refuses submissions and ends them on command, part of
 * {@link VillagerCoreApiFixture}.
 *
 * <p>Every submission is recorded; {@link #decide} may refuse one request, and while
 * {@link #refusal} is set every other one is refused with it, otherwise it is accepted under its
 * own request id. A test ends an accepted request with
 * {@link #complete} or {@link #fail}, which publish the {@code WORLD_ACTION} event Core
 * publishes; the fake changes no blocks, so a test updates its field state itself. Cancels are
 * recorded in {@link #cancelled}; tests can assign actual break outputs to a receipt.</p>
 */
public final class FakeWorldActions implements WorldActionService {
    public final FakeTrees trees=new FakeTrees();
    @Override public ai.epic.core.api.world.TreeService trees(){return this.trees;}
    public final java.util.Map<WorldActionRequestId, WorldActionStatus> statuses = new java.util.HashMap<>();
    public final java.util.Map<WorldActionRequestId, WorldActionReceipt> receipts = new java.util.HashMap<>();
    public final List<WorldActionRequest> submissions = new ArrayList<>();
    /** Every request a caller cancelled, in order. */
    public final List<WorldActionRequestId> cancelled = new ArrayList<>();
    /** Every random-tick call, in order (Core API 3.1). */
    public final List<ai.epic.core.api.world.RandomTickRequest> randomTicks = new ArrayList<>();
    /** How each random-tick cell is answered: empty applies all its ticks; a code refuses it. */
    public java.util.function.Function<ai.epic.core.api.world.RandomTickCell, java.util.Optional<String>> randomTickRefusal =
        cell -> java.util.Optional.empty();
    /** How many of a refused cell's ticks Core applied before refusing it: none by default. */
    public java.util.function.ToIntFunction<ai.epic.core.api.world.RandomTickCell> randomTicksBeforeRefusal = cell -> 0;
    public ApiResult<WorldActionRequestId> refusal;
    /** Per-request refusal: return a failure to refuse the request, or null to accept it. */
    public java.util.function.Function<WorldActionRequest, ApiResult<WorldActionRequestId>> decide;
    /** Optional exact cancellation result; defaults remain unsupported for existing callers. */
    public java.util.function.Function<WorldActionRequestId,ApiResult<WorldActionStatus>> cancelDecision;
    private final FakeEvents events;

    FakeWorldActions(final FakeEvents events) {
        this.events = events;
    }

    /** @return the newest accepted request */
    public WorldActionRequest last() {
        return this.submissions.getLast();
    }

    /** Ends the current break with the exact native outputs supplied by its test. */
    public void completeBreak(final List<WorldActionDrop> drops) {
        final var request = this.last();
        this.receipts.put(request.requestId(), new WorldActionReceipt(request.requestId(), request.actorId(),
            request.kind(), request.target(), request.expectedBlockKey(), "minecraft:air", java.util.Map.of(),
            "world-fixture", java.time.Instant.EPOCH, drops));
        this.complete();
    }

    /** Ends the newest request as committed. */
    public void complete() {
        final WorldActionRequest request = this.last();
        if (request.kind() == ai.epic.core.api.world.WorldActionKind.BREAK_BLOCK) {
            this.receipts.putIfAbsent(request.requestId(), new WorldActionReceipt(request.requestId(), request.actorId(),
                request.kind(), request.target(), request.expectedBlockKey(), "minecraft:air", java.util.Map.of(),
                "world-fixture", java.time.Instant.EPOCH));
        }
        this.events.publish(CoreEventKind.WORLD_ACTION, request.actorId(), request.requestId().value().toString(), "world_action_completed");
    }

    /** Ends the newest request as failed. */
    public void fail(final String detail) {
        final WorldActionRequest request = this.last();
        this.statuses.put(request.requestId(), new WorldActionStatus(request.requestId(), request.actorId(),
            ai.epic.core.api.world.WorldActionState.FAILED, 0, detail, java.time.Instant.EPOCH));
        this.events.publish(CoreEventKind.WORLD_ACTION, request.actorId(), request.requestId().value().toString(), "world_action_failed_" + detail);
    }

    /** Exact queue withdrawals requested by the owner after player seed edits. */
    public record TickCancellation(ai.epic.core.api.PluginKey owner, String purpose, java.util.UUID world,
        ai.epic.core.api.world.BlockCoordinate position) { }
    public final List<TickCancellation> tickCancellations = new ArrayList<>();

    @Override
    public ApiResult<Long> cancelPendingRandomTicks(ai.epic.core.api.PluginKey owner, String purpose,
        java.util.UUID world, ai.epic.core.api.world.BlockCoordinate position) {
        this.tickCancellations.add(new TickCancellation(owner, purpose, world, position));
        return ApiResult.success(0L);
    }

    @Override
    public ApiResult<ai.epic.core.api.world.RandomTickResult> applyRandomTicks(final ai.epic.core.api.world.RandomTickRequest request) {
        this.randomTicks.add(request);
        final List<ai.epic.core.api.world.RandomTickCellResult> cells = new ArrayList<>();
        int applied = 0;
        for (ai.epic.core.api.world.RandomTickCell cell : request.cells()) {
            final java.util.Optional<String> refusal = this.randomTickRefusal.apply(cell);
            final int ticks = refusal.isEmpty() ? cell.ticks() : this.randomTicksBeforeRefusal.applyAsInt(cell);
            applied += ticks;
            cells.add(new ai.epic.core.api.world.RandomTickCellResult(cell.x(), cell.y(), cell.z(), ticks, refusal));
        }
        return ApiResult.success(new ai.epic.core.api.world.RandomTickResult(cells, applied, 2_048 - applied));
    }

    @Override
    public ApiResult<WorldActionRequestId> submit(final WorldActionRequest request) {
        this.submissions.add(request);
        final ApiResult<WorldActionRequestId> decided = this.decide == null ? null : this.decide.apply(request);
        if (decided != null) {
            return decided;
        }
        return this.refusal != null ? this.refusal : ApiResult.accepted(request.requestId());
    }

    @Override
    public ApiResult<WorldActionStatus> cancel(
        final ai.epic.core.api.PluginKey submitter,
        final WorldActionRequestId requestId
    ) {
        this.cancelled.add(requestId);
        final var decided=this.cancelDecision==null ? null : this.cancelDecision.apply(requestId);
        if (decided!=null) { return decided; }
        return failure(ApiOutcome.UNSUPPORTED, "status_unsupported", "fixture");
    }

    @Override
    public ApiResult<WorldActionStatus> status(final WorldActionRequestId requestId) {
        final var status = this.statuses.get(requestId);
        return status == null ? failure(ApiOutcome.UNSUPPORTED, "status_unsupported", "fixture") : ApiResult.success(status);
    }

    @Override
    public ApiResult<WorldActionReceipt> receipt(final WorldActionRequestId requestId) {
        final var receipt = this.receipts.get(requestId);
        return receipt == null ? failure(ApiOutcome.UNSUPPORTED, "receipt_unsupported", "fixture") : ApiResult.success(receipt);
    }
}
