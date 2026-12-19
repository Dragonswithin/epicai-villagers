package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.trade.CompletedTradeRecord;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.core.api.trade.ExchangeParty;
import ai.epic.core.api.trade.ExchangePartyKind;
import ai.epic.core.api.trade.ExchangeRequestId;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongSupplier;

/** Reviewed historical LOAD settlement. Receipts prove movement; the operator supplies the archived request association. */
final class VillagerLoadReconciliation {
    private static final String USAGE_WARNING = "Pre-journal receipt usage is UNKNOWN: matching parties/items/times or no journal entry cannot prove unused. "
        + "Apply attests the exact archived request linkage and that this receipt was not already credited.";
    record Character(ActorId actor, UUID world, long bornAtMillis) { }
    private record Movement(List<ExchangeLine> actorGave, List<ExchangeLine> playerGave, long checkpoint) { }
    private final VillagerObligations obligations;
    private final Function<UUID, Optional<Character>> characters;
    private final Function<ExchangeRequestId, Optional<CompletedTradeRecord>> receipts;
    private final LongSupplier clock;

    VillagerLoadReconciliation(final VillagerObligations obligations, final Function<UUID, Optional<Character>> characters,
        final Function<ExchangeRequestId, Optional<CompletedTradeRecord>> receipts, final LongSupplier clock) {
        this.obligations = obligations;
        this.characters = characters;
        this.receipts = receipts;
        this.clock = clock;
    }

    List<String> command(final String[] arguments) {
        if (arguments.length != 4 && (arguments.length != 5 || !"apply".equalsIgnoreCase(arguments[4]))) {
            return List.of("Usage: /epicaivillagers reconcile-load <row UUID> <incoming exchange UUID> <return exchange UUID> [apply]",
                "Plan is read-only. Apply attests that archived owner requests associate these exact receipts with this LOAD.", USAGE_WARNING);
        }
        try {
            return List.of(this.reconcile(UUID.fromString(arguments[1]), new ExchangeRequestId(UUID.fromString(arguments[2])),
                new ExchangeRequestId(UUID.fromString(arguments[3])), arguments.length == 5));
        } catch (IllegalArgumentException | IOException failure) {
            return List.of("LOAD reconciliation refused: " + failure.getMessage());
        }
    }

    String reconcile(final UUID rowId, final ExchangeRequestId incomingId, final ExchangeRequestId outgoingId,
        final boolean apply) throws IOException {
        require(this.obligations.returns().readable(), "return journal is unavailable");
        final Optional<VillagerReturnCredits.Credit> prior = this.obligations.returns().values().stream()
            .filter(credit -> credit.sourceRow().equals(rowId) && credit.incoming().equals(Optional.of(incomingId))
                && credit.outgoing().equals(outgoingId) && credit.state() == VillagerReturnCredits.State.MOVED).findFirst();
        if (prior.isPresent()) {
            return "LOAD already reconciled: " + rowId + " return=" + outgoingId.value() + "; no goods moved.";
        }
        final VillagerObligationStore.Row row = this.obligations.rows().stream().filter(value -> value.id().equals(rowId))
            .findFirst().orElseThrow(() -> new IOException("LOAD row not found"));
        require(row.purpose() == VillagerObligationStore.Purpose.LOAD && row.state() == VillagerObligationStore.State.OWED
            && row.playerId().isPresent() && row.request().isPresent() && row.exchange().isEmpty(), "row is not an ended owed LOAD");
        require(!this.obligations.requestLive(row.request().orElseThrow()), "original request is active");
        require(this.obligations.rows().stream().noneMatch(other -> !other.id().equals(rowId)
            && other.identityId().equals(row.identityId()) && other.playerId().equals(row.playerId())
            && other.item().equals(row.item()) && other.purpose() == VillagerObligationStore.Purpose.LOAD),
            "another LOAD for this character, player and item makes the association ambiguous");
        final Character character = this.characters.apply(row.identityId()).orElseThrow(() -> new IOException("current character/world unavailable"));
        final CompletedTradeRecord incoming = this.receipts.apply(incomingId).orElseThrow(() -> new IOException("incoming completed receipt unavailable"));
        final CompletedTradeRecord outgoing = this.receipts.apply(outgoingId).orElseThrow(() -> new IOException("return completed receipt unavailable"));
        require(incoming.requestId().equals(incomingId) && outgoing.requestId().equals(outgoingId)
            && !incomingId.equals(outgoingId), "receipt identity mismatch");
        final Movement taken = movement(incoming, character.actor(), row.playerId().orElseThrow());
        final Movement returned = movement(outgoing, character.actor(), row.playerId().orElseThrow());
        require(taken.actorGave().isEmpty() && amount(taken.playerGave(), row) == row.amount(), "incoming cargo does not exactly match the full LOAD");
        require(returned.playerGave().isEmpty() && amount(returned.actorGave(), row) == row.amount()
            && returned.actorGave().stream().allMatch(line -> line.item().equals(row.item())), "return is not the exact full LOAD alone");
        require(incoming.completedAt().toEpochMilli() >= character.bornAtMillis()
            && outgoing.completedAt().isAfter(incoming.completedAt()) && taken.checkpoint() < returned.checkpoint()
            && outgoing.completedAt().toEpochMilli() <= this.clock.getAsLong(), "receipt chronology/checkpoints do not fit this character");
        require(this.obligations.returns().values().stream().noneMatch(credit -> credit.item().equals(row.item())
            && (credit.outgoing().equals(outgoingId) || credit.incoming().equals(Optional.of(incomingId)))), "receipt item was already used or remains uncertain");
        final String evidence = "operator-reviewed archived request association and no prior receipt credit attested; pre-journal usage not independently provable; world=" + character.world() + "; actor=" + character.actor()
            + "; row=" + row + "; incoming=" + incoming + "; outgoing=" + outgoing;
        if (apply) {
            final VillagerReturnCredits.Credit credit = new VillagerReturnCredits.Credit(UUID.randomUUID(), row.identityId(),
                Optional.of(character.world()), row.playerId().orElseThrow(), row.item(), row.amount(), outgoingId,
                Optional.of(incomingId), rowId, row.request(), VillagerReturnCredits.State.MOVED, evidence, this.clock.getAsLong());
            this.obligations.reconcileReturn(row, credit);
        }
        return "LOAD " + (apply ? "reconciled" : "plan") + ": row=" + rowId + " request=" + row.request().orElseThrow().value()
            + " character=" + row.identityId() + " actor=" + character.actor() + " world=" + character.world()
            + " player=" + row.playerId().orElseThrow() + " item=" + row.item().value() + " amount=" + row.amount()
            + " incoming=" + incomingId.value() + " return=" + outgoingId.value() + "; no goods moved."
            + (apply ? "" : " Apply only after reviewing the exact archived request association.") + " " + USAGE_WARNING;
    }

    private static Movement movement(final CompletedTradeRecord record, final ActorId actor, final UUID player) throws IOException {
        final ExchangeParty actorParty = new ExchangeParty(ExchangePartyKind.ACTOR, actor.toString());
        final ExchangeParty playerParty = new ExchangeParty(ExchangePartyKind.PLAYER, player.toString());
        if (record.first().equals(actorParty) && record.second().equals(playerParty)) {
            return new Movement(record.firstToSecond(), record.secondToFirst(), record.firstCheckpoint());
        }
        require(record.second().equals(actorParty) && record.first().equals(playerParty), "receipt parties do not match this character and player");
        return new Movement(record.secondToFirst(), record.firstToSecond(), record.secondCheckpoint());
    }

    private static long amount(final List<ExchangeLine> lines, final VillagerObligationStore.Row row) {
        return lines.stream().filter(line -> line.item().equals(row.item())).mapToLong(ExchangeLine::amount).sum();
    }

    private static void require(final boolean condition, final String reason) throws IOException {
        if (!condition) { throw new IOException(reason); }
    }
}
