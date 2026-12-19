package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.api.VillagerRequestKind;
import ai.epic.villagers.runtime.VillagerObligationStore.Purpose;
import ai.epic.villagers.runtime.VillagerObligationStore.State;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.sql.PreparedStatement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Tests {@link VillagerObligations} and {@link VillagerObligationStore}: rows kept by identity across a restart and the
 * tables they replaced taken up; each pending row settled once by Core's three answers and the pockets, never beyond what
 * the player handed over or the resident carries; a failed write leaving memory unchanged; a hand-back offered once an
 * approach, at most what is carried beyond other debts, and never started twice across a restart; a hire left earning by a
 * crash ended as the village's end; store goods put back; a food debt the body no longer carries owed a game day and then
 * lapsed; and a character gone closing its rows.
 */
@ExtendWith(ai.epic.villagers.storage.VillagerTestDatabase.class)
final class VillagerObligationsTest {
    private static final ItemKey LOG = new ItemKey("minecraft:oak_log");
    private static final ItemKey EMERALD = new ItemKey("minecraft:emerald");
    private static final ItemKey BREAD = new ItemKey("minecraft:bread");
    private final UUID resident = UUID.randomUUID();
    private final UUID player = UUID.randomUUID();
    private final VillagerRequestId request = VillagerRequestId.random();
    private long millis = 1_000_000L;
    private final Map<ItemKey, Integer> pockets = new HashMap<>();
    private boolean readable = true;

    private VillagerObligations ledger(final VillagerDatabase database) {
        return new VillagerObligations(new VillagerObligationStore(database), () -> this.millis, Logger.getLogger("test"));
    }

    private Optional<Map<ItemKey, Integer>> body(final UUID identity) {
        return this.readable ? Optional.of(Map.copyOf(this.pockets)) : Optional.empty();
    }

    @Test
    void rowsOutlastARestartAndTheReplacedTablesAreTakenUpOnce(final VillagerDatabase database) throws IOException {
        // villagers-review's ninth change: held_goods and exchange_holds move into the ledger, then are dropped.
        final ExchangeRequestId stopped = new ExchangeRequestId(UUID.randomUUID());
        database.write(connection -> {
            try (PreparedStatement create = connection.prepareStatement(
                "CREATE TABLE held_goods (identity_id TEXT, player_id TEXT, item TEXT, amount INTEGER)")) {
                create.executeUpdate();
            }
            try (PreparedStatement insert = connection.prepareStatement("INSERT INTO held_goods VALUES (?, ?, 'minecraft:oak_log', 10)")) {
                insert.setString(1, this.resident.toString());
                insert.setString(2, this.player.toString());
                insert.executeUpdate();
            }
            try (PreparedStatement create = connection.prepareStatement(
                "CREATE TABLE exchange_holds (exchange_id TEXT, line INTEGER, identity_id TEXT, player_id TEXT, way TEXT, item TEXT, amount INTEGER)")) {
                create.executeUpdate();
            }
            try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO exchange_holds VALUES (?, 0, ?, ?, 'FROM_PLAYER', 'minecraft:emerald', 4)")) {
                insert.setString(1, stopped.value().toString());
                insert.setString(2, this.resident.toString());
                insert.setString(3, this.player.toString());
                insert.executeUpdate();
            }
        });
        final VillagerObligations first = this.ledger(database);
        assertEquals(Map.of(LOG, 10), first.owedTo(this.resident, Optional.of(this.player)));
        assertEquals(1, first.rows().stream().filter(row -> row.state() == State.PENDING_IN).count());
        final VillagerObligations again = this.ledger(database);
        assertEquals(2, again.rows().size(), "taken up once, kept once");
        again.settle(exchange -> VillagerObligations.Settled.MOVED, this::body);
        assertEquals(Map.of(LOG, 10, EMERALD, 4), this.ledger(database).owedTo(this.resident, Optional.of(this.player)));
    }

    @Test
    void storeAccountsAreBoundToThePhysicalOperationAndExactChestEvenAfterReopen(VillagerDatabase db) throws IOException {
        var world = UUID.randomUUID();
        var first = new WorldPosition(world, "minecraft:overworld", 4, 64, 7, 0, 0);
        var second = new WorldPosition(world, "minecraft:overworld", 8, 64, 7, 0, 0);
        var store = ledger(db);
        var actor = ai.epic.core.api.actor.ActorId.random();
        var out = ai.epic.core.api.inventory.ContainerTransferDirection.WITHDRAW;
        var back = ai.epic.core.api.inventory.ContainerTransferDirection.DEPOSIT;
        var firstTransfer = UUID.randomUUID();
        var secondTransfer = UUID.randomUUID();
        var returned = UUID.randomUUID();
        store.storeMoved(firstTransfer, actor, resident, Optional.of(request), first, BREAD, out, 2);
        store.storeMoved(secondTransfer, actor, resident, Optional.of(request), second, BREAD, out, 3);
        assertEquals(Map.of(BREAD, 5), store.owedTo(resident, Optional.empty()));
        var cold = ledger(db);
        cold.storeMoved(firstTransfer, actor, resident, Optional.of(request), first, BREAD, out, 2);
        assertThrows(IOException.class, () -> cold.storeMoved(firstTransfer, actor, resident, Optional.of(request), second, BREAD, out, 2));
        cold.storeMoved(returned, actor, resident, Optional.empty(), second, BREAD, back, 2);
        cold.storeMoved(returned, actor, resident, Optional.empty(), second, BREAD, back, 2);
        assertEquals(2, cold.rows().stream().filter(row -> row.id().equals(firstTransfer)).findFirst().orElseThrow().amount());
        assertEquals(1, cold.rows().stream().filter(row -> row.id().equals(secondTransfer)).findFirst().orElseThrow().amount());
        assertEquals(Map.of(BREAD, 3), ledger(db).owedTo(resident, Optional.empty()));
    }

    @Test
    void eachPendingRowIsSettledOnceByCoresAnswer(final VillagerDatabase database) throws IOException {
        final VillagerObligations ledger = this.ledger(database);
        final ExchangeRequestId moved = new ExchangeRequestId(UUID.randomUUID());
        final ExchangeRequestId refused = new ExchangeRequestId(UUID.randomUUID());
        final ExchangeRequestId waiting = new ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(moved, this.request, this.resident, this.player, List.of(new VillagerObligations.Line(LOG, 3, Purpose.MATERIAL)));
        ledger.receiving(refused, this.request, this.resident, this.player, List.of(new VillagerObligations.Line(BREAD, 2, Purpose.SEED)));
        ledger.receiving(waiting, this.request, this.resident, this.player, List.of(new VillagerObligations.Line(EMERALD, 1, Purpose.PRICE)));
        ledger.settle(exchange -> exchange.equals(moved) ? VillagerObligations.Settled.MOVED
            : exchange.equals(refused) ? VillagerObligations.Settled.NOT_MOVED : VillagerObligations.Settled.UNKNOWN, this::body);
        assertEquals(Map.of(LOG, 3), ledger.owedTo(this.resident, Optional.of(this.player)), "moved: owed; not moved: gone");
        assertEquals(1, ledger.rows().stream().filter(row -> row.state() == State.PENDING_IN).count(), "still committing: it waits");
        ledger.settle(exchange -> VillagerObligations.Settled.MOVED, this::body);
        ledger.settle(exchange -> VillagerObligations.Settled.MOVED, this::body);
        assertEquals(Map.of(LOG, 3, EMERALD, 1), ledger.owedTo(this.resident, Optional.of(this.player)), "settled once, not twice");
    }

    @Test
    void forReviewTheLedgerLeansToThePlayerOnlyUpToWhatItHandedOverAndWhatIsCarried(final VillagerDatabase database) throws IOException {
        // Minds, as director, 2026-11-15: never beyond into the resident's or the village's own stock.
        final VillagerObligations ledger = this.ledger(database);
        final ExchangeRequestId in = new ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(in, this.request, this.resident, this.player, List.of(new VillagerObligations.Line(EMERALD, 4, Purpose.PAY)));
        this.readable = false;
        ledger.settle(exchange -> VillagerObligations.Settled.REVIEW, this::body);
        assertEquals(1, ledger.rows().size(), "not decided on a guess while the pockets cannot be read");
        this.readable = true;
        this.pockets.put(EMERALD, 9);
        ledger.settle(exchange -> VillagerObligations.Settled.REVIEW, this::body);
        assertEquals(Map.of(EMERALD, 4), ledger.owedTo(this.resident, Optional.of(this.player)), "the four handed over, not the nine carried");
    }

    @Test
    void aFailedWriteLeavesMemoryUnchanged(final VillagerDatabase database) {
        final VillagerObligations ledger = new VillagerObligations(new VillagerObligationStore(database) {
            @Override
            void change(final List<Step> steps) throws IOException {
                throw new IOException("disk full");
            }
        }, () -> this.millis, Logger.getLogger("test"));
        assertThrows(IOException.class, () -> ledger.receiving(new ExchangeRequestId(UUID.randomUUID()), this.request, this.resident, this.player,
            List.of(new VillagerObligations.Line(LOG, 3, Purpose.MATERIAL))));
        assertTrue(ledger.rows().isEmpty());
    }

    @Test
    void aHandBackIsOfferedOnceAnApproachWithinWhatIsCarriedAndNeverStartedTwiceAcrossARestart(final VillagerDatabase database)
        throws IOException {
        final VillagerObligations ledger = this.ledger(database);
        final ExchangeRequestId in = new ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(in, this.request, this.resident, this.player, List.of(new VillagerObligations.Line(LOG, 10, Purpose.LOAD)));
        ledger.settled(in, VillagerObligations.Settled.MOVED, this::body);
        final boolean[] near = {true};
        final List<VillagerObligations.Due> due = ledger.due(Map.of(this.resident, Map.of(LOG, 6)), (identity, player) -> near[0]);
        assertEquals(List.of(new ExchangeLine(LOG, 6)), due.getFirst().goods(), "at most what it carries; the rest still owed");
        assertTrue(ledger.due(Map.of(this.resident, Map.of(LOG, 6)), (identity, player) -> near[0]).isEmpty(), "once an approach");

        final VillagerRequestId handBack = VillagerRequestId.random();
        ledger.handing(handBack, due.getFirst());
        final ExchangeRequestId out = new ExchangeRequestId(UUID.randomUUID());
        ledger.givingOut(this.resident, this.player, due.getFirst().goods(), out);
        // A restart: the hand-back's request is gone, its rows are not; nothing is offered twice while they are pending.
        final VillagerObligations restarted = this.ledger(database);
        near[0] = false;
        restarted.due(Map.of(this.resident, Map.of(LOG, 10)), (identity, player) -> near[0]);
        near[0] = true;
        assertEquals(List.of(new ExchangeLine(LOG, 4)), restarted.due(Map.of(this.resident, Map.of(LOG, 10)), (identity, player) -> near[0])
            .getFirst().goods(), "only the four not going out; the six pending are no one's to offer again");
        restarted.settle(exchange -> VillagerObligations.Settled.MOVED, this::body);
        assertEquals(Map.of(LOG, 4), restarted.owedTo(this.resident, Optional.of(this.player)), "the six reached the player");
    }

    @Test
    void aHireLeftEarningByACrashIsEndedAsTheVillagesEndAndADeadCharacterClosesItsRows(final VillagerDatabase database) throws IOException {
        final VillagerObligations ledger = this.ledger(database);
        final ExchangeRequestId pay = new ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(pay, this.request, this.resident, this.player, List.of(new VillagerObligations.Line(EMERALD, 4, Purpose.PAY)));
        ledger.settled(pay, VillagerObligations.Settled.MOVED, this::body);
        ledger.live(id -> true);
        ledger.hireStarted(this.request, 240_000L);
        this.millis += 60_000L;
        ledger.hireSeen(this.request);
        // The crash: no end written; at the next start the request is not live.
        this.millis += 50_000L;
        final VillagerObligations restarted = this.ledger(database);
        restarted.settle(exchange -> VillagerObligations.Settled.UNKNOWN, this::body);
        assertEquals(Map.of(EMERALD, 3), restarted.owedTo(this.resident, Optional.of(this.player)),
            "served until the last write, a quarter of its time: three quarters of the pay");
        restarted.forget(this.resident);
        assertTrue(this.ledger(database).rows().isEmpty());
    }

    @Test
    void theStoresGoodsArePutBackAsFarAsCarriedAndAHireEndedByThePlayerForfeitsItsPay(final VillagerDatabase database) throws IOException {
        final VillagerObligations ledger = this.ledger(database);
        final WorldPosition chest = new WorldPosition(UUID.randomUUID(), "minecraft:overworld", 12.0D, 64.0D, 0.0D, 0.0F, 0.0F);
        ledger.fetched(this.request, this.resident, chest, BREAD, 2);
        final List<VillagerObligations.Deposit> deposits = ledger.deposits(Map.of(this.resident, Map.of(BREAD, 5)));
        assertEquals(1, deposits.size());
        assertEquals(chest, deposits.getFirst().chest());
        ledger.deposited(this.resident, BREAD, 2);
        assertTrue(ledger.owedTo(this.resident, Optional.empty()).isEmpty());

        final ExchangeRequestId pay = new ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(pay, this.request, this.resident, this.player, List.of(new VillagerObligations.Line(EMERALD, 4, Purpose.PAY),
            new VillagerObligations.Line(LOG, 10, Purpose.LOAD)));
        ledger.settled(pay, VillagerObligations.Settled.MOVED, this::body);
        ledger.hireStarted(this.request, 100_000L);
        this.millis += 10_000L;
        ledger.ended(this.request, VillagerRequestKind.HIRE, false, true);
        assertEquals(Map.of(LOG, 10), ledger.owedTo(this.resident, Optional.of(this.player)), "the player ended it: its load, no pay");
        assertFalse(ledger.rows().stream().anyMatch(row -> row.purpose() == Purpose.PAY));
    }

    @Test
    void aHandBackOfHeldGoodsCaughtAtAStopIsTakenUpAsThoseGoodsGoingOutAndADeliveryIsNotTakenUp(final VillagerDatabase database)
        throws IOException {
        // villagers-review on fbe5197 (1): the hand-back's goods were held already; a second debt would pay the player twice.
        final ExchangeRequestId handBack = new ExchangeRequestId(UUID.randomUUID());
        final ExchangeRequestId delivery = new ExchangeRequestId(UUID.randomUUID());
        database.write(connection -> {
            try (PreparedStatement create = connection.prepareStatement(
                "CREATE TABLE held_goods (identity_id TEXT, player_id TEXT, item TEXT, amount INTEGER)")) {
                create.executeUpdate();
            }
            try (PreparedStatement insert = connection.prepareStatement("INSERT INTO held_goods VALUES (?, ?, 'minecraft:oak_log', 10)")) {
                insert.setString(1, this.resident.toString());
                insert.setString(2, this.player.toString());
                insert.executeUpdate();
            }
            try (PreparedStatement create = connection.prepareStatement(
                "CREATE TABLE exchange_holds (exchange_id TEXT, line INTEGER, identity_id TEXT, player_id TEXT, way TEXT, item TEXT, amount INTEGER)")) {
                create.executeUpdate();
            }
            for (Object[] line : new Object[][] {{handBack, "HELD_HAND_BACK", "minecraft:oak_log", 6}, {delivery, "TO_PLAYER", "minecraft:stick", 8}}) {
                try (PreparedStatement insert = connection.prepareStatement("INSERT INTO exchange_holds VALUES (?, 0, ?, ?, ?, ?, ?)")) {
                    insert.setString(1, ((ExchangeRequestId) line[0]).value().toString());
                    insert.setString(2, this.resident.toString());
                    insert.setString(3, this.player.toString());
                    insert.setString(4, (String) line[1]);
                    insert.setString(5, (String) line[2]);
                    insert.setInt(6, (Integer) line[3]);
                    insert.executeUpdate();
                }
            }
        });
        final VillagerObligations ledger = this.ledger(database);
        assertEquals(Map.of(LOG, 4), ledger.owedTo(this.resident, Optional.of(this.player)), "six of the ten go out in the hand-back");
        ledger.settle(exchange -> VillagerObligations.Settled.NOT_MOVED, this::body);
        assertEquals(Map.of(LOG, 10), ledger.owedTo(this.resident, Optional.of(this.player)), "not moved: ten owed, not sixteen");
        assertTrue(ledger.rows().stream().noneMatch(row -> row.item().value().equals("minecraft:stick")), "no product owed free");
    }

    @Test
    void ordinaryGiveSettlementPreservesOtherPlayersLiveAndPendingRowsAndReplays(final VillagerDatabase database)
        throws IOException {
        final VillagerObligations ledger = this.ledger(database);
        final UUID other = UUID.randomUUID();
        final VillagerRequestId live = VillagerRequestId.random();
        ledger.live(live::equals);
        for (int index = 0; index < 3; index++) {
            final ExchangeRequestId incoming = new ExchangeRequestId(UUID.randomUUID());
            ledger.receiving(incoming, index == 2 ? live : this.request, this.resident, index == 1 ? other : this.player,
                List.of(new VillagerObligations.Line(LOG, index == 0 ? 10 : index == 1 ? 7 : 3, Purpose.LOAD)));
            ledger.settled(incoming, VillagerObligations.Settled.MOVED, this::body);
        }
        final ExchangeRequestId pendingIn = new ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(pendingIn, this.request, this.resident, this.player,
            List.of(new VillagerObligations.Line(LOG, 5, Purpose.LOAD)));
        final List<ExchangeLine> goods = List.of(new ExchangeLine(LOG, 4));
        final ExchangeRequestId rejected = new ExchangeRequestId(UUID.randomUUID());
        ledger.givingOut(this.resident, this.player, goods, rejected);
        ledger.givingOut(this.resident, this.player, goods, rejected);
        assertEquals(Map.of(LOG, 9), ledger.owedTo(this.resident, Optional.of(this.player)),
            "only four ended-debt items pending once; the three live items remain owed and untouched");
        assertEquals(Map.of(LOG, 7), ledger.owedTo(this.resident, Optional.of(other)));
        ledger.settled(rejected, VillagerObligations.Settled.NOT_MOVED, this::body);
        assertEquals(Map.of(LOG, 13), ledger.owedTo(this.resident, Optional.of(this.player)), "rejected: all still owed");
        final ExchangeRequestId moved = new ExchangeRequestId(UUID.randomUUID());
        ledger.givingOut(this.resident, this.player, goods, moved);
        final VillagerObligations restarted = this.ledger(database);
        restarted.settled(moved, VillagerObligations.Settled.MOVED, this::body);
        restarted.settled(moved, VillagerObligations.Settled.MOVED, this::body);
        assertEquals(Map.of(LOG, 9), restarted.owedTo(this.resident, Optional.of(this.player)), "restart/completion replay: four once");
        assertEquals(Map.of(LOG, 7), restarted.owedTo(this.resident, Optional.of(other)), "another player's debt stands");
        assertEquals(5, restarted.rows().stream().filter(row -> row.exchange().equals(Optional.of(pendingIn)))
            .mapToInt(VillagerObligationStore.Row::amount).sum(), "uncommitted incoming goods remain pending");
    }

    @Test
    void aFailedHandBackIsNotOfferedAgainWhileThePlayerStaysNearThoughTheResidentWasBusy(final VillagerDatabase database) throws IOException {
        // villagers-review on fbe5197 (2): "once an approach" was once a free spell.
        final VillagerObligations ledger = this.ledger(database);
        final ExchangeRequestId in = new ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(in, this.request, this.resident, this.player, List.of(new VillagerObligations.Line(LOG, 3, Purpose.LOAD)));
        ledger.settled(in, VillagerObligations.Settled.MOVED, this::body);
        final boolean[] near = {true};
        assertEquals(1, ledger.due(Map.of(this.resident, Map.of(LOG, 3)), (identity, player) -> near[0]).size());
        // The hand-back fails; the resident is busy a pass while the player stays near.
        assertTrue(ledger.due(Map.of(), (identity, player) -> near[0]).isEmpty());
        assertTrue(ledger.due(Map.of(this.resident, Map.of(LOG, 3)), (identity, player) -> near[0]).isEmpty(), "not again this approach");
        near[0] = false;
        ledger.due(Map.of(), (identity, player) -> near[0]);
        near[0] = true;
        assertEquals(1, ledger.due(Map.of(this.resident, Map.of(LOG, 3)), (identity, player) -> near[0]).size(), "a new approach");
    }

    @Test
    void forReviewTheGoodsOfTheCharactersOtherDebtsBackNoSecondDebt(final VillagerDatabase database) throws IOException {
        // villagers-review on fbe5197 (3).
        final VillagerObligations ledger = this.ledger(database);
        final ExchangeRequestId first = new ExchangeRequestId(UUID.randomUUID());
        final ExchangeRequestId second = new ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(first, this.request, this.resident, this.player, List.of(new VillagerObligations.Line(EMERALD, 4, Purpose.PAY)));
        ledger.settled(first, VillagerObligations.Settled.MOVED, this::body);
        ledger.receiving(second, this.request, this.resident, this.player, List.of(new VillagerObligations.Line(EMERALD, 4, Purpose.PRICE)));
        this.pockets.put(EMERALD, 6);
        ledger.settle(exchange -> exchange.equals(second) ? VillagerObligations.Settled.REVIEW : VillagerObligations.Settled.UNKNOWN, this::body);
        assertEquals(Map.of(EMERALD, 6), ledger.owedTo(this.resident, Optional.of(this.player)),
            "four already owed, and only the two carried beyond them for the exchange under review");
    }

    @Test
    void aFoodDebtTheBodyNoLongerCarriesIsOwedAGameDayThenLapses(final VillagerDatabase database) throws IOException {
        // Minds, as director, 2026-11-15: Core's reflex may eat owed food; the debt stays a game day, paid from the same food.
        final VillagerObligations ledger = this.ledger(database);
        final ExchangeRequestId in = new ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(in, this.request, this.resident, this.player, List.of(new VillagerObligations.Line(BREAD, 3, Purpose.LOAD)));
        ledger.settled(in, VillagerObligations.Settled.MOVED, this::body);
        final java.util.Set<ItemKey> foods = java.util.Set.of(BREAD);
        ledger.lapseEaten(Map.of(this.resident, Map.of(BREAD, 1)), foods);
        this.millis += VillagerObligations.EATEN_LAPSE_MILLIS - 1L;
        ledger.lapseEaten(Map.of(this.resident, Map.of(BREAD, 1)), foods);
        assertEquals(Map.of(BREAD, 3), ledger.owedTo(this.resident, Optional.of(this.player)), "within a game day it stays owed");

        ledger.lapseEaten(Map.of(this.resident, Map.of(BREAD, 3)), foods);
        this.millis += VillagerObligations.EATEN_LAPSE_MILLIS;
        ledger.lapseEaten(Map.of(this.resident, Map.of(BREAD, 3)), foods);
        assertEquals(Map.of(BREAD, 3), ledger.owedTo(this.resident, Optional.of(this.player)), "holding it all again, nothing lapses");

        ledger.lapseEaten(Map.of(this.resident, Map.of(BREAD, 1)), foods);
        this.millis += VillagerObligations.EATEN_LAPSE_MILLIS;
        ledger.lapseEaten(Map.of(this.resident, Map.of(BREAD, 1)), foods);
        assertEquals(Map.of(BREAD, 1), ledger.owedTo(this.resident, Optional.of(this.player)),
            "a game day short of two, those two lapse and the one it carries stays owed");
        assertEquals(Map.of(BREAD, 1), this.ledger(database).owedTo(this.resident, Optional.of(this.player)), "and so it is stored");
    }

    @Test
    void breadStillComingInDoesNotMakeAnOwedLoafLookEaten(final VillagerDatabase database) throws IOException {
        // villagers-review on 512f48d (1): a row pending in is not in the pockets yet, so it stands against nothing.
        final VillagerObligations ledger = this.ledger(database);
        final ExchangeRequestId in = new ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(in, this.request, this.resident, this.player, List.of(new VillagerObligations.Line(BREAD, 2, Purpose.LOAD)));
        ledger.settled(in, VillagerObligations.Settled.MOVED, this::body);
        ledger.receiving(new ExchangeRequestId(UUID.randomUUID()), VillagerRequestId.random(), this.resident, UUID.randomUUID(),
            List.of(new VillagerObligations.Line(BREAD, 5, Purpose.LOAD)));
        final java.util.Set<ItemKey> foods = java.util.Set.of(BREAD);
        ledger.lapseEaten(Map.of(this.resident, Map.of(BREAD, 2)), foods);
        this.millis += VillagerObligations.EATEN_LAPSE_MILLIS;
        ledger.lapseEaten(Map.of(this.resident, Map.of(BREAD, 2)), foods);
        assertEquals(Map.of(BREAD, 2), ledger.owedTo(this.resident, Optional.of(this.player)), "it carries the two it owes");
    }

    @Test
    void theFoodReserveIsThePlayersFoodInThePocketsAndEveryChangeIsTold(final VillagerDatabase database) throws IOException {
        // Minds, as director, 2026-11-15: Core's reflex never eats what a resident owes a player.
        final VillagerObligations ledger = this.ledger(database);
        final java.util.Set<UUID> told = new java.util.HashSet<>();
        ledger.changes(told::addAll);
        final ExchangeRequestId owedIn = new ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(owedIn, this.request, this.resident, this.player, List.of(new VillagerObligations.Line(BREAD, 5, Purpose.LOAD),
            new VillagerObligations.Line(LOG, 3, Purpose.LOAD)));
        ledger.settled(owedIn, VillagerObligations.Settled.MOVED, this::body);
        assertEquals(java.util.Set.of(this.resident), told);
        ledger.sending(new ExchangeRequestId(UUID.randomUUID()), this.request, java.util.Set.of(Purpose.LOAD));
        ledger.receiving(new ExchangeRequestId(UUID.randomUUID()), VillagerRequestId.random(), this.resident, this.player,
            List.of(new VillagerObligations.Line(BREAD, 7, Purpose.LOAD)));
        ledger.fetched(VillagerRequestId.random(), this.resident, new WorldPosition(UUID.randomUUID(), "minecraft:overworld", 1.0D, 64.0D, 1.0D, 0.0F, 0.0F), BREAD, 4);
        assertEquals(Map.of(BREAD, 12), ledger.foodOwed(this.resident, java.util.Set.of(BREAD)),
            "the five going out and the seven still coming in, the players' both; not the store's four or the logs");
    }
}
