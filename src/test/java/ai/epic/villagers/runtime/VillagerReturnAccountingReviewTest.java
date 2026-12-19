package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(ai.epic.villagers.storage.VillagerTestDatabase.class)
final class VillagerReturnAccountingReviewTest {
    private final UUID character=UUID.randomUUID();
    private final UUID player=UUID.randomUUID();
    private final VillagerRequestId request=VillagerRequestId.random();
    private final ItemKey stone=new ItemKey("minecraft:cobblestone");
    private final ExchangeRequestId outgoing=new ExchangeRequestId(UUID.randomUUID());
    private final List<String> warnings=new ArrayList<>();

    private VillagerObligations ledger(final VillagerObligationStore store) {
        final Logger logger=Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override public void publish(final LogRecord record) { warnings.add(record.getMessage()); }
            @Override public void flush() { }
            @Override public void close() { }
        });
        return new VillagerObligations(store,()->1_000_000L,logger);
    }
    private VillagerObligations ledger(final VillagerDatabase database) { return this.ledger(new VillagerObligationStore(database)); }
    private void seed(final VillagerObligations ledger,final VillagerObligationStore.Purpose purpose) throws IOException {
        final var incoming=new ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(incoming,this.request,this.character,this.player,List.of(new VillagerObligations.Line(this.stone,16,purpose)));
        ledger.settled(incoming,VillagerObligations.Settled.MOVED,identity->Optional.of(Map.of(this.stone,16)));
    }

    @Test
    void freshCraftDeliveryIsNotLabeledAsAnOrdinaryReturn(final VillagerDatabase database) throws IOException {
        final var ledger=this.ledger(database);
        this.seed(ledger,VillagerObligationStore.Purpose.MATERIAL);
        ledger.sending(this.outgoing,this.request,Set.of(VillagerObligationStore.Purpose.MATERIAL,VillagerObligationStore.Purpose.INTERMEDIATE));
        ledger.settled(this.outgoing,VillagerObligations.Settled.MOVED,identity->Optional.of(Map.of()));
        assertTrue(ledger.rows().isEmpty(),"the actual craft delivery still settles its existing debt");
        assertTrue(ledger.returns().values().isEmpty(),"delivery is not a LOAD return receipt");
    }

    @Test
    void legacyCraftDeliveryIsNotGuessedToBeAReturnEither(final VillagerDatabase database) throws IOException {
        final var ledger=this.ledger(database);
        this.seed(ledger,VillagerObligationStore.Purpose.INTERMEDIATE);
        ledger.sending(this.outgoing,this.request,Set.of(VillagerObligationStore.Purpose.INTERMEDIATE));
        final var restarted=this.ledger(database);
        restarted.settled(this.outgoing,VillagerObligations.Settled.MOVED,identity->Optional.of(Map.of()));
        assertTrue(restarted.returns().values().isEmpty());
    }

    @Test
    void freshUnjournaledOutgoingIsNotLegacyMerelyBecauseItHasLoadPurpose(final VillagerDatabase database) throws IOException {
        final var ledger=this.ledger(database);
        this.seed(ledger,VillagerObligationStore.Purpose.LOAD);
        ledger.sending(this.outgoing,this.request,Set.of(VillagerObligationStore.Purpose.LOAD));
        ledger.settled(this.outgoing,VillagerObligations.Settled.MOVED,identity->Optional.of(Map.of()));
        assertTrue(ledger.returns().values().isEmpty(),"only genuine startup legacy provenance can adopt a missing return credit");
    }

    @Test
    void actualNormalGiveKeepsItsKnownReturnProvenance(final VillagerDatabase database) throws IOException {
        final var ledger=this.ledger(database);
        this.seed(ledger,VillagerObligationStore.Purpose.LOAD);
        ledger.givingOut(this.character,this.player,List.of(new ExchangeLine(this.stone,16)),this.outgoing);
        ledger.settled(this.outgoing,VillagerObligations.Settled.MOVED,identity->Optional.of(Map.of()));
        final var credit=this.ledger(database).returns().values().getFirst();
        assertEquals(VillagerReturnCredits.State.MOVED,credit.state());
        assertTrue(credit.evidence().startsWith("ordinary_give:"));
        assertEquals(16,credit.amount());
    }

    @Test
    void forgottenCharacterPendingReturnStillReachesCoreTerminalTruthWithoutDebtRows(final VillagerDatabase database) throws IOException {
        final var ledger=this.ledger(database);
        this.seed(ledger,VillagerObligationStore.Purpose.LOAD);
        ledger.givingOut(this.character,this.player,List.of(new ExchangeLine(this.stone,16)),this.outgoing);
        ledger.forget(this.character);
        assertTrue(ledger.rows().isEmpty());
        ledger.settled(this.outgoing,VillagerObligations.Settled.MOVED,identity->Optional.of(Map.of()));
        assertEquals(VillagerReturnCredits.State.MOVED,this.ledger(database).returns().values().getFirst().state());
    }

    @Test
    void forgottenPendingReturnIsPolledAfterRestartAndRejectedMovementReleasesOnlyItsClaim(final VillagerDatabase database) throws IOException {
        final var ledger=this.ledger(database);
        this.seed(ledger,VillagerObligationStore.Purpose.LOAD);
        ledger.givingOut(this.character,this.player,List.of(new ExchangeLine(this.stone,16)),this.outgoing);
        ledger.forget(this.character);
        final var restarted=this.ledger(database);
        restarted.settle(exchange->VillagerObligations.Settled.UNKNOWN,identity->Optional.of(Map.of()));
        assertEquals(VillagerReturnCredits.State.PENDING,restarted.returns().values().getFirst().state(),"uncertain movement stays reserved");
        restarted.settle(exchange->VillagerObligations.Settled.NOT_MOVED,identity->Optional.of(Map.of()));
        assertTrue(this.ledger(database).returns().values().isEmpty());
        assertTrue(this.ledger(database).rows().isEmpty(),"death never restores a debt or supplies goods");
    }

    @Test
    void failedReturnJournalReadPreservesKnownDebtAndMakesNoAdoptionWriteAttempts(final VillagerDatabase database) throws IOException {
        final var ledger=this.ledger(database);
        this.seed(ledger,VillagerObligationStore.Purpose.LOAD);
        ledger.givingOut(this.character,this.player,List.of(new ExchangeLine(this.stone,16)),this.outgoing);
        final int[] writes={0};
        final var partial=this.ledger(new VillagerObligationStore(database) {
            @Override List<VillagerReturnCredits.Credit> loadReturns() throws IOException { throw new IOException("return journal unreadable"); }
            @Override void change(final List<Step> steps,final List<VillagerReturnCredits.Change> credits) throws IOException {
                writes[0]++; super.change(steps,credits);
            }
        });
        assertEquals(1,partial.rows().size(),"the successfully read debt remains known/reserved");
        assertThrows(IOException.class,()->partial.givingOut(this.character,this.player,List.of(new ExchangeLine(this.stone,16)),this.outgoing),
            "an existing exchange id cannot bypass unavailable return accounting");
        assertThrows(IOException.class,()->partial.givingOut(this.character,UUID.randomUUID(),List.of(new ExchangeLine(this.stone,1)),
            new ExchangeRequestId(UUID.randomUUID())),"even a gift refuses unavailable accounting");
        partial.settled(this.outgoing,VillagerObligations.Settled.MOVED,identity->Optional.of(Map.of()));
        partial.settled(this.outgoing,VillagerObligations.Settled.MOVED,identity->Optional.of(Map.of()));
        assertEquals(0,writes[0],"unreadable journal cannot be treated as an empty journal and duplicate-adopt");
        assertTrue(this.warnings.stream().noneMatch(line->line.contains("none is known this run")));
        assertTrue(this.warnings.stream().anyMatch(line->line.contains("retained") && line.contains("return")));
        assertEquals(VillagerObligationStore.State.PENDING_OUT,this.ledger(database).rows().getFirst().state());
    }

    @Test
    void failedDebtReadRefusesGiftsAndWarnsThatAccountingIsUnavailable(final VillagerDatabase database) throws IOException {
        final var ledger=this.ledger(new VillagerObligationStore(database) {
            @Override List<Row> load() throws IOException { throw new IOException("debt ledger unreadable"); }
        });
        assertThrows(IOException.class,()->ledger.givingOut(this.character,this.player,List.of(new ExchangeLine(this.stone,1)),this.outgoing));
        assertTrue(this.warnings.stream().noneMatch(line->line.contains("none is known this run")));
        assertTrue(this.warnings.stream().anyMatch(line->line.contains("unavailable")));
    }
    @Test
    void rejectedLegacyEligibilityCannotBeReusedForAFreshPreparation(final VillagerDatabase database) throws IOException {
        final var first=this.ledger(database);
        this.seed(first,VillagerObligationStore.Purpose.LOAD);
        first.sending(this.outgoing,this.request,Set.of(VillagerObligationStore.Purpose.LOAD));
        final var restarted=this.ledger(database);
        restarted.settled(this.outgoing,VillagerObligations.Settled.NOT_MOVED,identity->Optional.of(Map.of(this.stone,16)));
        restarted.sending(this.outgoing,this.request,Set.of(VillagerObligationStore.Purpose.LOAD));
        restarted.settled(this.outgoing,VillagerObligations.Settled.MOVED,identity->Optional.of(Map.of()));
        assertTrue(restarted.returns().values().isEmpty(),"terminal legacy eligibility is consumed only after successful settlement");
    }

    @Test
    void orphanCreditOnlyWriteFailureRollsBackMemoryAndDisk(final VillagerDatabase database) throws IOException {
        final var ledger=this.ledger(database);
        this.seed(ledger,VillagerObligationStore.Purpose.LOAD);
        ledger.givingOut(this.character,this.player,List.of(new ExchangeLine(this.stone,16)),this.outgoing);
        ledger.forget(this.character);
        database.write(connection -> { try (var sql=connection.createStatement()) {
            sql.execute("CREATE TRIGGER reject_credit_update BEFORE UPDATE ON obligation_returns BEGIN SELECT RAISE(ABORT,'fixture'); END");
        }});
        final var failing=this.ledger(database);
        failing.settled(this.outgoing,VillagerObligations.Settled.MOVED,identity->{ throw new AssertionError("dead body must not be read"); });
        assertEquals(VillagerReturnCredits.State.PENDING,failing.returns().values().getFirst().state());
        assertEquals(VillagerReturnCredits.State.PENDING,this.ledger(database).returns().values().getFirst().state());
        database.write(connection -> { try (var sql=connection.createStatement()) { sql.execute("DROP TRIGGER reject_credit_update"); }});
        final var recovered=this.ledger(database);
        final int[] reads={0};
        recovered.settle(exchange->{ reads[0]++; return VillagerObligations.Settled.MOVED; },identity->{ throw new AssertionError("dead body must not be read"); });
        recovered.settle(exchange->{ reads[0]++; return VillagerObligations.Settled.MOVED; },identity->{ throw new AssertionError("dead body must not be read"); });
        assertEquals(1,reads[0],"one terminal retry, no repeated Core settlement after it commits");
        assertEquals(VillagerReturnCredits.State.MOVED,this.ledger(database).returns().values().getFirst().state());
        assertTrue(recovered.rows().isEmpty(),"no dead debt is recreated");
    }

    @Test
    void returnJournalFailureAlsoRefusesAGiftWithNoKnownDebtRows(final VillagerDatabase database) {
        final var ledger=this.ledger(new VillagerObligationStore(database) {
            @Override List<VillagerReturnCredits.Credit> loadReturns() throws IOException { throw new IOException("journal unreadable"); }
        });
        assertTrue(ledger.rows().isEmpty());
        assertThrows(IOException.class,()->ledger.givingOut(this.character,this.player,List.of(new ExchangeLine(this.stone,1)),this.outgoing));
    }

    @Test
    void orphanPendingReviewAfterRestartKeepsReceiptReservedWithoutADeadBodyRead(final VillagerDatabase database) throws IOException {
        final var ledger=this.ledger(database);
        this.seed(ledger,VillagerObligationStore.Purpose.LOAD);
        ledger.givingOut(this.character,this.player,List.of(new ExchangeLine(this.stone,16)),this.outgoing);
        ledger.forget(this.character);
        final var restarted=this.ledger(database);
        restarted.settle(exchange->VillagerObligations.Settled.REVIEW,identity->{ throw new AssertionError("no dead body exists"); });
        assertEquals(VillagerReturnCredits.State.REVIEW,this.ledger(database).returns().values().getFirst().state());
        assertTrue(restarted.returns().known(this.outgoing));
        assertTrue(restarted.rows().isEmpty());
    }

}
