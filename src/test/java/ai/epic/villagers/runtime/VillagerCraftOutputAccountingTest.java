package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.api.VillagerRequestKind;
import ai.epic.villagers.runtime.VillagerObligationStore.Purpose;
import ai.epic.villagers.runtime.VillagerObligationStore.Row;
import ai.epic.villagers.runtime.VillagerObligationStore.State;
import ai.epic.villagers.runtime.VillagerObligationStore.Step;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Actual outputs use the existing player-first floor share; all debt changes commit together. */
@ExtendWith(ai.epic.villagers.storage.VillagerTestDatabase.class)
final class VillagerCraftOutputAccountingTest {
    private static final ItemKey LOG = new ItemKey("minecraft:oak_log");
    private static final ItemKey PLANKS = new ItemKey("minecraft:oak_planks");
    private static final ItemKey BUCKET = new ItemKey("minecraft:bucket");
    private static final ItemKey ORDERED = new ItemKey("minecraft:stick");
    private final UUID character = UUID.randomUUID();
    private final UUID player = UUID.randomUUID();
    private final UUID craft=UUID.randomUUID(),world=UUID.randomUUID();
    private final VillagerRequestId request = VillagerRequestId.random();

    private Row row(final UUID identity, final Optional<UUID> payer, final VillagerRequestId requestId, final int amount) {
        return new Row(UUID.randomUUID(), identity, payer, LOG, amount, State.OWED, Optional.empty(), Optional.of(requestId),
            payer.isPresent() ? Purpose.MATERIAL : Purpose.STORE, "", 0L, 0L, 0L, false);
    }

    private VillagerObligations ledger(final VillagerDatabase database, final List<Row> rows) throws IOException {
        final var store = new VillagerObligationStore(database);
        store.change(rows.stream().map(row -> new Step(row, false)).toList());
        return new VillagerObligations(store, () -> 1_000_000L, Logger.getLogger("test"));
    }

    @Test
    void everyActualOutputGetsTheSamePlayerFirstFloorShareAndOtherDebtsRemain(final VillagerDatabase database) throws IOException {
        final Row fromPlayer = this.row(this.character, Optional.of(this.player), this.request, 2);
        final Row fromStore = this.row(this.character, Optional.empty(), this.request, 2);
        final Row otherRequest = this.row(this.character, Optional.of(this.player), VillagerRequestId.random(), 7);
        final Row otherPlayer = this.row(this.character, Optional.of(UUID.randomUUID()), VillagerRequestId.random(), 9);
        final Row otherCharacter = this.row(UUID.randomUUID(), Optional.of(this.player), VillagerRequestId.random(), 11);
        final var ledger = this.ledger(database, List.of(fromPlayer, fromStore, otherRequest, otherPlayer, otherCharacter));
        ledger.crafted(this.request, this.character,this.craft,this.world, Map.of(LOG, 3), Map.of(PLANKS, 4, BUCKET, 3, ORDERED, 8), ORDERED,"actual fixture craft receipt");
        assertEquals(Map.of(LOG, 7, PLANKS, 2, BUCKET, 2), ledger.owedTo(this.character, Optional.of(this.player)));
        assertEquals(Map.of(LOG, 1), ledger.owedTo(this.character, Optional.empty()), "player's two consumed before store's one");
        assertTrue(ledger.rows().containsAll(List.of(otherRequest, otherPlayer, otherCharacter)));
        assertTrue(ledger.rows().stream().noneMatch(row -> row.item().equals(ORDERED)), "ordered product never becomes a refund");
    }

    @Test
    void failedSecondOutputInsertRollsBackAllConsumptionAndOutputsThenRetriesOnce(final VillagerDatabase database) throws IOException {
        final var ledger = this.ledger(database, List.of(this.row(this.character, Optional.of(this.player), this.request, 1)));
        final Set<Row> before = Set.copyOf(ledger.rows());
        database.write(connection -> { try (var sql = connection.createStatement()) {
            sql.execute("CREATE TRIGGER reject_second_output BEFORE INSERT ON obligations WHEN NEW.purpose='INTERMEDIATE' "
                + "AND (SELECT COUNT(*) FROM obligations WHERE purpose='INTERMEDIATE')=1 BEGIN SELECT RAISE(ABORT,'fixture'); END");
        }});
        for (int attempt = 0; attempt < 2; attempt++) {
            assertThrows(IOException.class, () -> ledger.crafted(this.request, this.character,this.craft,this.world, Map.of(LOG, 1), Map.of(PLANKS, 4, BUCKET, 3), ORDERED,"actual fixture craft receipt"));
            assertEquals(before, Set.copyOf(ledger.rows()), "memory changes only after commit");
            assertEquals(before, Set.copyOf(new VillagerObligationStore(database).load()), "SQL rollback restores consumed row and removes first output");
        }
        database.write(connection -> { try (var sql = connection.createStatement()) { sql.execute("DROP TRIGGER reject_second_output"); }});
        ledger.crafted(this.request, this.character,this.craft,this.world, Map.of(LOG, 1), Map.of(PLANKS, 4, BUCKET, 3), ORDERED,"actual fixture craft receipt");
        assertEquals(Map.of(PLANKS, 4, BUCKET, 3), ledger.owedTo(this.character, Optional.of(this.player)));
        final var restarted = new VillagerObligations(new VillagerObligationStore(database), () -> 1_000_000L, Logger.getLogger("test"));
        restarted.crafted(this.request, this.character,this.craft,this.world, Map.of(LOG, 1), Map.of(PLANKS, 4, BUCKET, 3), ORDERED,"actual fixture craft receipt");
        assertEquals(Map.of(PLANKS, 4, BUCKET, 3), restarted.owedTo(this.character, Optional.of(this.player)), "consumed material cannot credit twice");
    }

    @Test
    void storeOnlyCraftCreatesNoPlayerCredit(final VillagerDatabase database) throws IOException {
        final var ledger = this.ledger(database, List.of(this.row(this.character, Optional.empty(), this.request, 1)));
        ledger.crafted(this.request, this.character,this.craft,this.world, Map.of(LOG, 1), Map.of(PLANKS, 4, BUCKET, 3), ORDERED,"actual fixture craft receipt");
        assertTrue(ledger.rows().isEmpty());
    }

    @Test
    void cancelledOutputsStayOwedWhileCompletedDealStillClosesThem(final VillagerDatabase database) throws IOException {
        final var ledger = this.ledger(database, List.of(this.row(this.character, Optional.of(this.player), this.request, 1)));
        ledger.crafted(this.request, this.character,this.craft,this.world, Map.of(LOG, 1), Map.of(PLANKS, 4, BUCKET, 3), ORDERED,"actual fixture craft receipt");
        ledger.ended(this.request, VillagerRequestKind.CRAFT_TO_ORDER, false, true);
        assertEquals(Map.of(PLANKS, 4, BUCKET, 3), ledger.owedTo(this.character, Optional.of(this.player)));
        ledger.ended(this.request, VillagerRequestKind.CRAFT_TO_ORDER, true, false);
        assertTrue(ledger.rows().isEmpty(), "no new promise of container return after a completed agreed deal");
    }
    @Test
    void replayCannotConsumeNewlyArrivedSameItemAfterRestart(final VillagerDatabase database) throws IOException {
        final var ledger=this.ledger(database,List.of(this.row(this.character,Optional.of(this.player),this.request,1)));
        ledger.crafted(this.request,this.character,this.craft,this.world,Map.of(LOG,1),Map.of(PLANKS,4,BUCKET,3),ORDERED,"receipt");
        final var later=this.row(this.character,Optional.of(this.player),this.request,1);
        new VillagerObligationStore(database).change(List.of(new Step(later,false)));
        final var restarted=new VillagerObligations(new VillagerObligationStore(database),()->1_000_000L,Logger.getLogger("test"));
        final var before=Set.copyOf(restarted.rows());
        restarted.crafted(this.request,this.character,this.craft,this.world,Map.of(LOG,1),Map.of(PLANKS,4,BUCKET,3),ORDERED,"same receipt");
        assertEquals(before,Set.copyOf(restarted.rows()));assertTrue(restarted.rows().contains(later));
        assertEquals(1,new VillagerObligationStore(database).loadCraftUses().size());
        assertThrows(IOException.class,()->restarted.crafted(VillagerRequestId.random(),this.character,this.craft,this.world,
            Map.of(LOG,1),Map.of(PLANKS,4),ORDERED,"different association"));
        assertEquals(before,Set.copyOf(restarted.rows()));
    }

    @Test
    void receiptMarkerFailureRollsBackDebtsAndMemoryThenRetriesExactlyOnce(final VillagerDatabase database) throws IOException {
        final var ledger=this.ledger(database,List.of(this.row(this.character,Optional.of(this.player),this.request,1)));
        final var before=Set.copyOf(ledger.rows());
        database.write(c->{try(var sql=c.createStatement()) { sql.execute("CREATE TRIGGER refuse_craft_use BEFORE INSERT ON craft_uses BEGIN SELECT RAISE(ABORT,'receipt marker failure'); END"); }});
        assertThrows(IOException.class,()->ledger.crafted(this.request,this.character,this.craft,this.world,
            Map.of(LOG,1),Map.of(PLANKS,4,BUCKET,3),ORDERED,"receipt"));
        assertEquals(before,Set.copyOf(ledger.rows()));assertEquals(before,Set.copyOf(new VillagerObligationStore(database).load()));
        assertTrue(new VillagerObligationStore(database).loadCraftUses().isEmpty());
        database.write(c->{try(var sql=c.createStatement()) { sql.execute("DROP TRIGGER refuse_craft_use"); }});
        ledger.crafted(this.request,this.character,this.craft,this.world,Map.of(LOG,1),Map.of(PLANKS,4,BUCKET,3),ORDERED,"receipt");
        ledger.crafted(this.request,this.character,this.craft,this.world,Map.of(LOG,1),Map.of(PLANKS,4,BUCKET,3),ORDERED,"receipt");
        assertEquals(Map.of(PLANKS,4,BUCKET,3),ledger.owedTo(this.character,Optional.of(this.player)));
        assertEquals(1,new VillagerObligationStore(database).loadCraftUses().size());
    }

    @Test
    void missingExactReceiptNeverInfersUseOrPrimaryOutputFromInventory(final VillagerDatabase database) throws IOException {
        final var ledger=this.ledger(database,List.of(this.row(this.character,Optional.of(this.player),this.request,1)));
        final var before=Set.copyOf(ledger.rows());final var core=new ai.epic.villagers.VillagerCoreApiFixture();
        final var actor=new ai.epic.core.api.actor.ActorId(UUID.randomUUID());core.inventory.carry(actor,PLANKS.value(),4);
        assertFalse(VillagerCraftUse.write(Optional.empty(),ledger,Logger.getLogger("test"),this.request,this.character,this.world,actor,this.craft,ORDERED));
        assertEquals(before,Set.copyOf(ledger.rows()));assertTrue(new VillagerObligationStore(database).loadCraftUses().isEmpty());
    }

    @Test
    void unreadableUsageJournalRetainsKnownDebtAndRefusesAnotherCredit(final VillagerDatabase database) throws IOException {
        final var original=this.row(this.character,Optional.of(this.player),this.request,1);
        this.ledger(database,List.of(original));
        final var failed=new VillagerObligationStore(database) {
            @Override List<CraftUse> loadCraftUses() throws IOException { throw new IOException("injected craft usage read failure"); }
        };
        final var ledger=new VillagerObligations(failed,()->1_000_000L,Logger.getLogger("test"));
        assertEquals(List.of(original),ledger.rows());
        assertThrows(IOException.class,()->ledger.crafted(this.request,this.character,this.craft,this.world,
            Map.of(LOG,1),Map.of(PLANKS,4),ORDERED,"receipt"));
        assertEquals(List.of(original),ledger.rows());
    }

}
