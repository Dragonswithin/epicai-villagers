package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.CompletedTradeRecord;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.core.api.trade.ExchangeParty;
import ai.epic.core.api.trade.ExchangePartyKind;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ai.epic.villagers.storage.VillagerTestDatabase.class)
final class VillagerLoadReconciliationTest {
    private final UUID identity = UUID.randomUUID();
    private final UUID player = UUID.randomUUID();
    private final UUID world = UUID.randomUUID();
    private final ActorId actor = new ActorId(UUID.randomUUID());
    private final ItemKey stone = new ItemKey("minecraft:cobblestone");
    private final VillagerRequestId request = VillagerRequestId.random();
    private final ExchangeRequestId incoming = new ExchangeRequestId(UUID.randomUUID());
    private final ExchangeRequestId outgoing = new ExchangeRequestId(UUID.randomUUID());
    private final Map<ExchangeRequestId, CompletedTradeRecord> records = new HashMap<>();
    private long born = 1_000L;

    private VillagerObligations ledger(final VillagerDatabase database) {
        final VillagerObligations ledger = new VillagerObligations(new VillagerObligationStore(database), () -> 10_000L, Logger.getLogger("test"));
        ledger.returnWorlds(identity -> Optional.of(this.world));
        return ledger;
    }

    private VillagerObligationStore.Row seed(final VillagerObligations ledger) throws IOException {
        ledger.receiving(this.incoming, this.request, this.identity, this.player,
            List.of(new VillagerObligations.Line(this.stone, 16, VillagerObligationStore.Purpose.LOAD)));
        ledger.settled(this.incoming, VillagerObligations.Settled.MOVED, identity -> Optional.of(Map.of(this.stone, 16)));
        this.records.put(this.incoming, this.record(this.incoming, this.player, 16, true, 16, 2_000));
        this.records.put(this.outgoing, this.record(this.outgoing, this.player, 16, false, 17, 3_000));
        return ledger.rows().getFirst();
    }

    private CompletedTradeRecord record(final ExchangeRequestId id, final UUID recipient, final int amount,
        final boolean incoming, final long checkpoint, final long at) {
        return new CompletedTradeRecord(id, new ExchangeParty(ExchangePartyKind.ACTOR, this.actor.toString()),
            new ExchangeParty(ExchangePartyKind.PLAYER, recipient.toString()), incoming ? List.of() : List.of(new ExchangeLine(this.stone, amount)),
            incoming ? List.of(new ExchangeLine(this.stone, amount)) : List.of(), checkpoint, 0, Instant.ofEpochMilli(at));
    }

    private VillagerLoadReconciliation repair(final VillagerObligations ledger) {
        return new VillagerLoadReconciliation(ledger, identity -> Optional.of(new VillagerLoadReconciliation.Character(this.actor, this.world, this.born)),
            id -> Optional.ofNullable(this.records.get(id)), () -> 10_000L);
    }

    @Test
    void planDoesNothingApplyClosesOnlyProvenOldRowAndReplayOutlastsRestart(final VillagerDatabase database) throws IOException {
        final VillagerObligations ledger = this.ledger(database);
        final var old = this.seed(ledger);
        final UUID currentPlayer = UUID.randomUUID();
        final ExchangeRequestId current = new ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(current, VillagerRequestId.random(), this.identity, currentPlayer,
            List.of(new VillagerObligations.Line(this.stone, 16, VillagerObligationStore.Purpose.LOAD)));
        ledger.settled(current, VillagerObligations.Settled.MOVED, identity -> Optional.of(Map.of(this.stone, 16)));
        final String plan=this.repair(ledger).reconcile(old.id(), this.incoming, this.outgoing, false);
        assertTrue(plan.contains("plan"));
        assertTrue(plan.contains("Pre-journal receipt usage is UNKNOWN"));
        assertTrue(plan.contains("cannot prove unused"));
        assertEquals(2, this.ledger(database).rows().size());
        assertTrue(ledger.returns().values().isEmpty());
        assertTrue(this.repair(ledger).reconcile(old.id(), this.incoming, this.outgoing, true).contains("reconciled"));
        final VillagerObligations restarted = this.ledger(database);
        assertEquals(1, restarted.rows().size());
        assertEquals(Optional.of(currentPlayer), restarted.rows().getFirst().playerId());
        assertEquals(16, restarted.rows().getFirst().amount());
        assertEquals(Optional.of(this.world), restarted.returns().values().getFirst().worldId());
        assertTrue(restarted.returns().values().getFirst().evidence().contains(old.request().orElseThrow().value().toString()));
        assertTrue(this.repair(restarted).reconcile(old.id(), this.incoming, this.outgoing, true).contains("already reconciled"));
        assertEquals(1, restarted.returns().values().size());
        // The same physical return cannot close a newly introduced debt with the same player/item.
        final var another = this.seed(restarted);
        assertThrows(IOException.class, () -> this.repair(restarted).reconcile(another.id(), this.incoming, this.outgoing, true));
    }

    @Test
    void wrongPartiesAmountsDirectionsOrderLifetimeAndMissingEvidenceAreRefused(final VillagerDatabase database) throws IOException {
        final VillagerObligations ledger = this.ledger(database);
        final var row = this.seed(ledger);
        final CompletedTradeRecord valid = this.records.get(this.outgoing);
        final List<CompletedTradeRecord> invalid = List.of(
            this.record(this.outgoing, UUID.randomUUID(), 16, false, 17, 3_000),
            this.record(this.outgoing, this.player, 15, false, 17, 3_000),
            this.record(this.outgoing, this.player, 17, false, 17, 3_000),
            this.record(this.outgoing, this.player, 16, true, 17, 3_000),
            this.record(this.outgoing, this.player, 16, false, 16, 3_000),
            this.record(this.outgoing, this.player, 16, false, 17, 1_999),
            this.record(this.outgoing, this.player, 16, false, 17, 10_001));
        for (CompletedTradeRecord record : invalid) {
            this.records.put(this.outgoing, record);
            assertThrows(IOException.class, () -> this.repair(ledger).reconcile(row.id(), this.incoming, this.outgoing, true));
        }
        this.records.remove(this.outgoing);
        assertThrows(IOException.class, () -> this.repair(ledger).reconcile(row.id(), this.incoming, this.outgoing, true));
        this.records.put(this.outgoing, valid);
        this.born = 2_001;
        assertThrows(IOException.class, () -> this.repair(ledger).reconcile(row.id(), this.incoming, this.outgoing, true));
        assertEquals(List.of(row), ledger.rows());
        assertTrue(ledger.returns().values().isEmpty());
    }

    @Test
    void activeAndAmbiguousLoadCannotBeReconciled(final VillagerDatabase database) throws IOException {
        final VillagerObligations ledger = this.ledger(database);
        final var row = this.seed(ledger);
        ledger.live(request -> true);
        assertThrows(IOException.class, () -> this.repair(ledger).reconcile(row.id(), this.incoming, this.outgoing, true));
        ledger.live(request -> false);
        final var other = new VillagerObligationStore.Row(UUID.randomUUID(), this.identity, Optional.of(this.player), this.stone, 16,
            VillagerObligationStore.State.OWED, Optional.empty(), Optional.of(VillagerRequestId.random()), VillagerObligationStore.Purpose.LOAD,
            "", 0, 0, 0, false);
        new VillagerObligationStore(database).change(List.of(new VillagerObligationStore.Step(other, false)));
        assertThrows(IOException.class, () -> this.repair(this.ledger(database)).reconcile(row.id(), this.incoming, this.outgoing, true));
    }

    @Test
    void failedJournalWriteRollsBackDebtAndMemory(final VillagerDatabase database) throws IOException {
        final VillagerObligations ledger = this.ledger(database);
        final var row = this.seed(ledger);
        database.write(connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE TRIGGER reject_return BEFORE INSERT ON obligation_returns BEGIN SELECT RAISE(ABORT, 'fixture failure'); END");
            }
        });
        assertThrows(IOException.class, () -> this.repair(ledger).reconcile(row.id(), this.incoming, this.outgoing, true));
        assertEquals(List.of(row), ledger.rows());
        assertEquals(List.of(row), this.ledger(database).rows());
        assertTrue(ledger.returns().values().isEmpty());
        assertTrue(this.ledger(database).returns().values().isEmpty());
    }

    @Test
    void ordinaryGiveClaimsReceiptAtomicallyAndKeepsRejectedPendingAndReviewDistinct(final VillagerDatabase database) throws IOException {
        final VillagerObligations ledger = this.ledger(database);
        this.seed(ledger);
        ledger.givingOut(this.identity, this.player, List.of(new ExchangeLine(this.stone, 16)), this.outgoing);
        assertEquals(VillagerReturnCredits.State.PENDING, this.ledger(database).returns().values().getFirst().state());
        ledger.settled(this.outgoing, VillagerObligations.Settled.NOT_MOVED, identity -> Optional.of(Map.of(this.stone, 16)));
        assertTrue(this.ledger(database).returns().values().isEmpty());
        ledger.givingOut(this.identity, this.player, List.of(new ExchangeLine(this.stone, 16)), this.outgoing);
        ledger.settled(this.outgoing, VillagerObligations.Settled.REVIEW, identity -> Optional.of(Map.of(this.stone, 16)));
        assertEquals(VillagerReturnCredits.State.REVIEW, this.ledger(database).returns().values().getFirst().state());
        // An uncertain physical return is never reusable as historical evidence.
        final var row = ledger.rows().getFirst();
        assertThrows(IOException.class, () -> this.repair(ledger).reconcile(row.id(), this.incoming, this.outgoing, true));
        final ExchangeRequestId actual = new ExchangeRequestId(UUID.randomUUID());
        ledger.givingOut(this.identity, this.player, List.of(new ExchangeLine(this.stone, 16)), actual);
        ledger.settled(actual, VillagerObligations.Settled.MOVED, identity -> Optional.of(Map.of()));
        assertTrue(ledger.rows().isEmpty());
        assertEquals(2, this.ledger(database).returns().values().size());
        assertTrue(this.ledger(database).returns().values().stream().anyMatch(credit -> credit.state() == VillagerReturnCredits.State.MOVED));
    }
    @Test
    void preUpgradePendingReturnIsJournaledAtomicallyWhenItSettles(final VillagerDatabase database) throws IOException {
        final VillagerObligations ledger = this.ledger(database);
        final var row = this.seed(ledger);
        new VillagerObligationStore(database).change(List.of(new VillagerObligationStore.Step(
            row.withState(VillagerObligationStore.State.PENDING_OUT, Optional.of(this.outgoing)), false)));
        final VillagerObligations restarted = this.ledger(database);
        assertTrue(restarted.returns().values().isEmpty(), "old runtime had no return journal");
        restarted.settled(this.outgoing, VillagerObligations.Settled.MOVED, identity -> Optional.of(Map.of()));
        assertTrue(this.ledger(database).rows().isEmpty());
        final var adopted = this.ledger(database).returns().values().getFirst();
        assertEquals(this.outgoing, adopted.outgoing());
        assertEquals(16, adopted.amount());
        assertEquals(VillagerReturnCredits.State.MOVED, adopted.state());
        assertTrue(adopted.evidence().startsWith("legacy_load_return:"));
        assertEquals(Optional.of(this.world), adopted.worldId());
        assertEquals(Optional.of(this.request), adopted.sourceRequest());
    }

    @Test
    void knownNormalReturnReceiptCannotBeReusedForAnIdenticalHistoricalLoad(final VillagerDatabase database) throws IOException {
        final var ledger=this.ledger(database);
        this.seed(ledger);
        ledger.givingOut(this.identity,this.player,List.of(new ExchangeLine(this.stone,16)),this.outgoing);
        ledger.settled(this.outgoing,VillagerObligations.Settled.MOVED,identity->Optional.of(Map.of()));
        final var secondIncoming=new ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(secondIncoming,VillagerRequestId.random(),this.identity,this.player,
            List.of(new VillagerObligations.Line(this.stone,16,VillagerObligationStore.Purpose.LOAD)));
        ledger.settled(secondIncoming,VillagerObligations.Settled.MOVED,identity->Optional.of(Map.of(this.stone,16)));
        this.records.put(secondIncoming,this.record(secondIncoming,this.player,16,true,15,1500));
        final var row=ledger.rows().getFirst();
        final var failure=assertThrows(IOException.class,()->this.repair(ledger).reconcile(row.id(),secondIncoming,this.outgoing,true));
        assertTrue(failure.getMessage().contains("already used"));
        assertEquals(1,ledger.rows().size());
        assertEquals(1,ledger.returns().values().size());
    }

}
