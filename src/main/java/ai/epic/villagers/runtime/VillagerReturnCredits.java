package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.villagers.api.VillagerRequestId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/** Durable return-receipt usage. Fresh GIVE provenance is explicit; only startup legacy LOAD returns may be adopted. */
final class VillagerReturnCredits {
    enum State { PENDING, MOVED, REVIEW }

    record Credit(UUID id, UUID identityId, Optional<UUID> worldId, UUID playerId, ItemKey item, int amount,
        ExchangeRequestId outgoing, Optional<ExchangeRequestId> incoming, UUID sourceRow,
        Optional<VillagerRequestId> sourceRequest, State state, String evidence, long atMillis) {
        Credit {
            if (id == null || identityId == null || worldId == null || playerId == null || item == null || amount <= 0
                || outgoing == null || incoming == null || sourceRow == null || sourceRequest == null || state == null
                || evidence == null || atMillis < 0L) {
                throw new IllegalArgumentException("complete return-credit evidence is required");
            }
        }

        Credit withState(final State next) {
            return new Credit(this.id, this.identityId, this.worldId, this.playerId, this.item, this.amount,
                this.outgoing, this.incoming, this.sourceRow, this.sourceRequest, next, this.evidence, this.atMillis);
        }
    }

    /** Empty value means removal; new/changed values are written in the same transaction as the debt rows. */
    record Change(UUID id, Optional<Credit> value) { }

    private final Map<UUID, Credit> credits = new HashMap<>();
    private Function<UUID, Optional<UUID>> worlds = identity -> Optional.empty();
    private boolean readable;
    private List<VillagerObligationStore.Row> legacyLoads = List.of();

    void loaded(final List<Credit> values, final List<VillagerObligationStore.Row> startupRows) {
        values.forEach(value -> this.credits.put(value.id(), value));
        // Only rows that predate this run can lack a return journal. LOAD is never a craft-delivery purpose.
        this.legacyLoads = startupRows.stream().filter(row -> row.state() == VillagerObligationStore.State.PENDING_OUT
            && row.purpose() == VillagerObligationStore.Purpose.LOAD && row.playerId().isPresent() && row.exchange().isPresent()).toList();
        this.readable = true;
    }

    void worlds(final Function<UUID, Optional<UUID>> worlds) { this.worlds = java.util.Objects.requireNonNull(worlds, "worlds"); }
    boolean readable() { return this.readable; }
    List<Credit> values() { return List.copyOf(this.credits.values()); }

    boolean known(final ExchangeRequestId exchange) {
        return this.credits.values().stream().anyMatch(credit -> credit.outgoing().equals(exchange));
    }

    List<Change> preparing(final List<VillagerObligationStore.Step> steps, final ExchangeRequestId exchange, final long now,
        final String provenance) {
        final Map<ItemKey, List<VillagerObligationStore.Row>> byItem = new HashMap<>();
        for (VillagerObligationStore.Step step : steps) {
            final VillagerObligationStore.Row row = step.row();
            if (!step.delete() && row.state() == VillagerObligationStore.State.PENDING_OUT && row.playerId().isPresent()) {
                byItem.computeIfAbsent(row.item(), ignored -> new ArrayList<>()).add(row);
            }
        }
        final List<Change> changes = new ArrayList<>();
        for (List<VillagerObligationStore.Row> rows : byItem.values()) {
            final VillagerObligationStore.Row first = rows.getFirst();
            final Credit credit = new Credit(UUID.randomUUID(), first.identityId(), this.worlds.apply(first.identityId()),
                first.playerId().orElseThrow(), first.item(), rows.stream().mapToInt(VillagerObligationStore.Row::amount).sum(),
                exchange, Optional.empty(), first.id(), first.request(), State.PENDING, provenance + ":" + rows, now);
            changes.add(new Change(credit.id(), Optional.of(credit)));
        }
        return List.copyOf(changes);
    }

    List<Change> settling(final ExchangeRequestId exchange, final VillagerObligations.Settled answer,
        final List<VillagerObligationStore.Row> pending, final long now) {
        if (!this.readable) { return List.of(); }
        final List<Credit> claimed = this.credits.values().stream()
            .filter(credit -> credit.outgoing().equals(exchange) && credit.state() == State.PENDING).toList();
        final List<VillagerObligationStore.Step> legacy = this.legacyLoads.stream()
            .filter(row -> row.exchange().equals(Optional.of(exchange)) && pending.contains(row))
            .map(row -> new VillagerObligationStore.Step(row, false)).toList();
        // This is not a general PENDING_OUT inference: fresh sending() deliveries carry no return provenance.
        final List<Credit> settling = claimed.isEmpty() && !this.known(exchange) && answer != VillagerObligations.Settled.NOT_MOVED
            ? this.preparing(legacy, exchange, now, "legacy_load_return").stream().map(change -> change.value().orElseThrow()).toList()
            : claimed;
        return settling.stream().map(credit -> new Change(credit.id(), answer == VillagerObligations.Settled.NOT_MOVED ? Optional.empty()
            : Optional.of(credit.withState(answer == VillagerObligations.Settled.MOVED ? State.MOVED : State.REVIEW)))).toList();
    }

    void finished(final ExchangeRequestId exchange) {
        this.legacyLoads = this.legacyLoads.stream().filter(row -> !row.exchange().equals(Optional.of(exchange))).toList();
    }

    java.util.Set<ExchangeRequestId> pendingExchanges() {
        return this.credits.values().stream().filter(credit -> credit.state() == State.PENDING).map(Credit::outgoing)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    void committed(final List<Change> changes) {
        for (Change change : changes) {
            if (change.value().isPresent()) {
                this.credits.put(change.id(), change.value().orElseThrow());
            } else {
                this.credits.remove(change.id());
            }
        }
    }
}
