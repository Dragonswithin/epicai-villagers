package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.SubmissionKey;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.*;
import ai.epic.core.api.trade.*;
import ai.epic.villagers.api.*;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import static org.junit.jupiter.api.Assertions.*;

/** Runs funded store orders through their SQLite phases, a contract-level physical journal and original result consent. */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerStoreSaleDispatcherTest {
    private static final String GOODS = "a".repeat(64), PRICE = "b".repeat(64);
    private final Instant at = Instant.parse("2026-11-18T17:00:05Z");
    private Instant now = at;
    private final UUID player = UUID.randomUUID(), session = UUID.randomUUID();
    private final VillagerNativeWindowAuthority.Resident resident = new VillagerNativeWindowAuthority.Resident(
        ActorId.random(),UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),"minecraft:overworld");
    private final ExchangeLine output = new ExchangeLine(new ItemKey("minecraft:iron_ingot"),4);
    private final ExchangeLine payment = new ExchangeLine(new ItemKey("minecraft:emerald"),2);
    private final WorldPosition chest = new WorldPosition(resident.world(),resident.worldKey(),8.5,65.5,1.5,0,0);
    private final VillagerTradeQuote quote = new VillagerTradeQuote(resident.actor(),resident.character(),player,40,
        List.of(line(output)),List.of(line(payment)),1,1,1,true,Optional.empty(),Optional.empty(),Optional.empty(),List.of());
    private final Map<SubmissionKey,ExactContainerTransfer.Receipt> transfers = new LinkedHashMap<>();
    private final List<VillagerMerchantReceipt> deeds = new ArrayList<>();
    private int withdrawLimit=64, depositLimit=64, windowOpens;
    private boolean buyerNear=true, sellerAvailable=true, willing=true;
    private String component;
    private PlayerMerchantWindow.Authority actual;
    private PlayerMerchantWindow.Receipt sale;
    private VillagerMerchantWindows merchant;

    private static VillagerQuoteLine line(ExchangeLine items) {
        return new VillagerQuoteLine(items.item(),items.amount(),1,VillagerQuoteBasis.CATALOG,Optional.empty());
    }

    private VillagerStoreSaleOrders.Plan plan() throws Exception {
        var req=new VillagerResidentRequest(VillagerDispositionService.HOLDER,resident.actor(),resident.character(),player,
            new VillagerRequestAction.SellFromStore(List.of(output),List.of(payment)),600);
        var intent=VillagerMerchantTerms.intent(session,req,quote,resident.body(),resident.world(),resident.worldKey(),at.plusSeconds(60)).orElseThrow();
        return VillagerStoreSaleOrders.Plan.of(intent,ExchangeEconomy.COUNTED,List.of(new VillagerStoreStock.Fetch(chest,output.item(),output.amount())));
    }

    private VillagerStoreSaleDispatcher desk(VillagerDatabase database) throws Exception {
        var owner=new VillagerPlayerItemAuthority(database,()->now);
        var nativeWindows=new VillagerMerchantWindows.Native() {
            public CompletionStage<ApiResult<PlayerMerchantWindow.Receipt>> open(PlayerMerchantWindow.Offer o,ExchangeEconomy e,PlayerMerchantWindow.Authority a) {
                throw new AssertionError("A store order must bind the actual component.");
            }
            public CompletionStage<ApiResult<PlayerMerchantWindow.Receipt>> openStore(PlayerMerchantWindow.Offer offer,ExchangeEconomy e,String hash,PlayerMerchantWindow.Authority a) {
                assertTrue(a.current(offer));
                component=hash; actual=a; windowOpens++;
                sale=new PlayerMerchantWindow.Receipt(offer,PlayerMerchantWindow.State.OPEN,Optional.empty(),Optional.empty(),
                    List.of(),Optional.empty(),Optional.empty(),PlayerMerchantWindow.ReturnState.AWAITING_CLOSE);
                return CompletableFuture.completedFuture(ApiResult.success(sale));
            }
            public CompletionStage<ApiResult<PlayerMerchantWindow.Receipt>> receipt(UUID id) { return readSale(id); }
        };
        merchant=new VillagerMerchantWindows(owner, ignored -> Optional.empty(),nativeWindows,()->now,deeds::add);
        var inventory=(InventoryService)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{InventoryService.class},(o,m,args) -> {
            if (m.getName().equals("exactContainerTransfer")) {
                var known=transfers.get((SubmissionKey)args[1]);
                return CompletableFuture.completedFuture(known==null ? ApiResult.failure(ApiOutcome.NOT_FOUND,"exact_container_not_found","absent")
                    : ApiResult.success(known));
            }
            if (!m.getName().equals("submitExactContainerTransfer")) { throw new AssertionError(m); }
            var req=(ExactContainerTransfer.Request)args[0];
            assertFalse(transfers.containsKey(req.key()),"Cannot repeat the original physical submission.");
            boolean fetch=req.direction()==ContainerTransferDirection.WITHDRAW;
            int moved=Math.min(req.amount(),fetch?withdrawLimit:depositLimit);
            var part=new ExactContainerTransfer.Source(fetch?ExactContainerTransfer.Area.CONTAINER:ExactContainerTransfer.Area.ACTOR_STORAGE,
                0,fetch?GOODS:req.componentSha256().orElseThrow(),moved);
            var receipt=new ExactContainerTransfer.Receipt(req,new ContainerTransferRequestId(UUID.randomUUID()),resident.body(),
                ExactContainerTransfer.State.COMPLETED,List.of(part),OptionalLong.of(10),Optional.of(at),"complete");
            transfers.put(req.key(),receipt);
            return CompletableFuture.completedFuture(ApiResult.success(receipt));
        });
        var trades=(TradeService)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{TradeService.class},(o,m,args) -> {
            if (!m.getName().equals("merchantReceipt")) { throw new AssertionError(m); }
            return readSale((UUID)args[1]);
        });
        var policy=new VillagerStoreSaleDispatcher.Policy() {
            public boolean originalSeller(VillagerStoreSaleOrders.Plan plan) { return sellerAvailable; }
            public boolean fetchAllowed(VillagerStoreSaleOrders.Plan plan,int next) { return willing; }
            public boolean buyerPresent(VillagerStoreSaleOrders.Plan plan,VillagerStoreCustomerWait wait) { return true; }
            public boolean atBuyer(VillagerStoreSaleOrders.Plan plan) { return buyerNear; }
            public void approach(VillagerStoreSaleOrders.Plan plan) {}
            public void release(VillagerStoreSaleOrders.Plan plan) {}
            public Optional<VillagerMerchantWindows.Judged> rejudge(VillagerStoreSaleOrders.Plan plan,List<ExactContainerTransfer.Receipt> original) {
                return willing && plan.cargo().resultComponent(original).isPresent()
                    ? Optional.of(new VillagerMerchantWindows.Judged(resident,quote,plan.economy())) : Optional.empty();
            }
        };
        return new VillagerStoreSaleDispatcher(new VillagerStoreSaleOrders(database),inventory,trades,owner,merchant,policy,()->now,
            Logger.getAnonymousLogger());
    }

    private CompletionStage<ApiResult<PlayerMerchantWindow.Receipt>> readSale(UUID id) {
        assertEquals(session,id);
        return CompletableFuture.completedFuture(sale==null ? ApiResult.failure(ApiOutcome.NOT_FOUND,"merchant_not_found","absent") : ApiResult.success(sale));
    }

    @Test void lastFundedLotRequiresActualResultThenReturnsOnlyPaidProceedsEvenAfterRestart(VillagerDatabase db) throws Exception {
        var plan=plan();
        var first=desk(db);
        var opened=first.start(plan).toCompletableFuture();
        assertFalse(opened.isDone());
        assertFalse(first.available(resident.character(),player));
        first.tick(37);
        assertEquals(session,opened.join().value().orElseThrow());
        assertEquals(GOODS,component);
        assertEquals(1,transfers.size());
        assertEquals(0,deeds.size());
        var take=UUID.randomUUID();
        willing=false;
        assertFalse(actual.authorize(sale.offer(),take));
        willing=true;
        assertTrue(actual.authorize(sale.offer(),take));
        assertFalse(actual.authorize(sale.offer(),take));
        sale=new PlayerMerchantWindow.Receipt(sale.offer(),PlayerMerchantWindow.State.SETTLED,Optional.of(take),Optional.of(at),
            List.of(new PlayerMerchantWindow.Input(0,payment.item(),PRICE,6,2,1,3)),Optional.of(GOODS),Optional.of(UUID.randomUUID()),
            PlayerMerchantWindow.ReturnState.UNCONFIRMED);
        first.close(); merchant.close();
        var recovered=desk(db);
        depositLimit=1;
        recovered.tick(51); merchant.tick();
        recovered.tick(61); recovered.tick(71);
        assertEquals(3,transfers.size());
        var deposits=transfers.values().stream().filter(t->t.original().direction()==ContainerTransferDirection.DEPOSIT).toList();
        assertEquals(2,deposits.size());
        assertEquals(2,deposits.stream().flatMap(r->r.sources().stream()).mapToInt(ExactContainerTransfer.Source::moved).sum());
        assertTrue(deposits.stream().allMatch(r->r.original().container().equals(chest) && r.original().componentSha256().equals(Optional.of(PRICE))));
        assertEquals(1,deeds.size());
        assertEquals(VillagerMerchantReceipt.StockSource.VILLAGE_STORE,deeds.getFirst().source());
        assertEquals(take,deeds.getFirst().operationId());
        assertEquals(1,windowOpens);
        assertTrue(new VillagerStoreSaleOrders(db).active().isEmpty());
        assertTrue(recovered.reserved(resident.character()).isEmpty());
    }

    @Test void aReviewedOrderWithNoResultTakeReturnsItsGoodsAfterExpiryAndOneWithATakeStays(VillagerDatabase db) throws Exception {
        // the test server, 2026-11-22: Core read a window it never installed as REVIEW and the seller was blocked for good.
        var desk=desk(db);
        var opened=desk.start(plan()).toCompletableFuture();
        desk.tick(37);
        assertEquals(session,opened.join().value().orElseThrow());
        var offer=sale.offer();
        sale=new PlayerMerchantWindow.Receipt(offer,PlayerMerchantWindow.State.REVIEW,Optional.empty(),Optional.empty(),
            List.of(),Optional.empty(),Optional.empty(),PlayerMerchantWindow.ReturnState.AWAITING_CLOSE);
        desk.tick(57);
        assertEquals(VillagerStoreSaleOrders.Phase.REVIEW,new VillagerStoreSaleOrders(db).active().getFirst().phase());
        desk.tick(300);
        assertEquals(VillagerStoreSaleOrders.Phase.REVIEW,new VillagerStoreSaleOrders(db).active().getFirst().phase(),"an unexpired offer stays in review");
        now=at.plusSeconds(61);
        sale=new PlayerMerchantWindow.Receipt(offer,PlayerMerchantWindow.State.REVIEW,Optional.of(UUID.randomUUID()),Optional.empty(),
            List.of(),Optional.empty(),Optional.empty(),PlayerMerchantWindow.ReturnState.AWAITING_CLOSE);
        desk.tick(600);
        assertEquals(VillagerStoreSaleOrders.Phase.REVIEW,new VillagerStoreSaleOrders(db).active().getFirst().phase(),"a result take keeps the order in review");
        sale=new PlayerMerchantWindow.Receipt(offer,PlayerMerchantWindow.State.REVIEW,Optional.empty(),Optional.empty(),
            List.of(),Optional.empty(),Optional.empty(),PlayerMerchantWindow.ReturnState.AWAITING_CLOSE);
        // The release also has to work for an order found in review at startup, as the live one was.
        desk.close(); merchant.close();
        desk=desk(db);
        desk.tick(15); desk.tick(25); desk.tick(35);
        assertTrue(new VillagerStoreSaleOrders(db).active().isEmpty());
        var returned=transfers.values().stream().filter(r->r.original().direction()==ContainerTransferDirection.DEPOSIT).findFirst().orElseThrow();
        assertEquals(chest,returned.original().container());
        assertEquals(output.amount(),returned.original().amount());
        assertEquals(1,windowOpens); assertTrue(deeds.isEmpty());
        assertTrue(desk.available(resident.character(),player));
    }

    @Test void interruptedFetchReturnsOnlyObservedGoodsToOriginalChestAndNeverReopensBuyer(VillagerDatabase db) throws Exception {
        var first=desk(db); buyerNear=false;
        var waiting=first.start(plan()).toCompletableFuture();
        first.tick(23);
        assertEquals(1,transfers.size()); assertFalse(waiting.isDone()); assertEquals(0,windowOpens);
        first.close(); merchant.close();
        var resumed=desk(db);
        sellerAvailable=false;
        resumed.tick(41); resumed.tick(51);
        assertTrue(resumed.working().isEmpty());
        assertEquals(1,transfers.size());
        sellerAvailable=true;
        resumed.tick(61);
        var returned=transfers.values().stream().filter(r->r.original().direction()==ContainerTransferDirection.DEPOSIT).findFirst().orElseThrow();
        assertEquals(chest,returned.original().container());
        assertEquals(Optional.of(GOODS),returned.original().componentSha256());
        assertEquals(output.amount(),returned.original().amount());
        assertTrue(new VillagerStoreSaleOrders(db).active().isEmpty());
        assertEquals(0,windowOpens); assertTrue(deeds.isEmpty());
    }

    @Test void partialWithdrawalClosesBeforeRecipeAndReturnsOnlyItsOriginalQuantity(VillagerDatabase db) throws Exception {
        var first=desk(db); withdrawLimit=2;
        var waiting=first.start(plan()).toCompletableFuture();
        first.tick(11); first.tick(21);
        assertTrue(waiting.join().value().isEmpty());
        assertEquals(List.of(2,2),transfers.values().stream().map(r -> r.sources().getFirst().moved()).toList());
        assertEquals(0,windowOpens); assertTrue(new VillagerStoreSaleOrders(db).active().isEmpty());
    }
}
