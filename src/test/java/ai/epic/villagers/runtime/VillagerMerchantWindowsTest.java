package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeEconomy;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.core.api.trade.PlayerMerchantWindow;
import ai.epic.villagers.api.VillagerDispositionService;
import ai.epic.villagers.api.VillagerMerchantReceipt;
import ai.epic.villagers.api.VillagerQuoteBasis;
import ai.epic.villagers.api.VillagerQuoteLine;
import ai.epic.villagers.api.VillagerRequestAction;
import ai.epic.villagers.api.VillagerResidentRequest;
import ai.epic.villagers.api.VillagerTradeQuote;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.storage.VillagerTestDatabase;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises a real SQLite owner claim across a player-held native open, rejudged result, uncertain returns and cold private sale recovery. */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerMerchantWindowsTest {
    private final UUID player = UUID.randomUUID();
    private final UUID result = UUID.randomUUID();
    private final VillagerNativeWindowAuthority.Resident resident = new VillagerNativeWindowAuthority.Resident(ActorId.random(),
        UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "minecraft:overworld");
    private final ExchangeLine bread = line("bread", 5), emerald = line("emerald", 2), dirt = line("dirt", 4);
    private final VillagerResidentRequest request = new VillagerResidentRequest(VillagerDispositionService.HOLDER, resident.actor(),
        resident.character(), player, new VillagerRequestAction.Trade(List.of(bread), List.of(emerald, dirt)), 120);
    private final Instant originalTime = Instant.parse("2026-11-18T12:01:10.123456789Z");
    private boolean willing = true, available = true;
    private ExchangeEconomy economy = ExchangeEconomy.COUNTED;
    private final FakeWindow paper = new FakeWindow();
    private final List<VillagerMerchantReceipt> sales = new ArrayList<>();

    /** Records the exact original native submission and independently controlled result-take and return status. */
    private static final class FakeWindow implements VillagerMerchantWindows.Native {
        PlayerMerchantWindow.Offer offer;
        PlayerMerchantWindow.Authority authority;
        PlayerMerchantWindow.Receipt reply;
        ExchangeEconomy market;
        final CompletableFuture<ApiResult<PlayerMerchantWindow.Receipt>> opened = new CompletableFuture<>();
        int opens;

        @Override public CompletionStage<ApiResult<PlayerMerchantWindow.Receipt>> open(PlayerMerchantWindow.Offer offer,
                ExchangeEconomy economy, PlayerMerchantWindow.Authority policy) {
            this.offer = offer; this.authority = policy; this.market = economy; opens++;
            assertTrue(policy.current(offer));
            return opened;
        }
        @Override public CompletionStage<ApiResult<PlayerMerchantWindow.Receipt>> receipt(UUID session) {
            assertEquals(offer.session(), session);
            return CompletableFuture.completedFuture(ApiResult.success(reply));
        }
    }
    private static ExchangeLine line(String key, int amount) { return new ExchangeLine(new ItemKey("minecraft:" + key), amount); }
    private VillagerQuoteLine valued(ExchangeLine line) {
        return new VillagerQuoteLine(line.item(), line.amount(), 1, VillagerQuoteBasis.CATALOG, Optional.empty());
    }
    private VillagerMerchantWindows owner(VillagerDatabase db) {
        return owner(db, request);
    }

    private VillagerMerchantWindows owner(VillagerDatabase db, VillagerResidentRequest expected) {
        var owner = new VillagerPlayerItemAuthority(db, () -> originalTime);
        return new VillagerMerchantWindows(owner, proposal -> {
            if (!proposal.equals(expected) || !available) { return Optional.empty(); }
            var quote = new VillagerTradeQuote(resident.actor(), resident.character(), player, 50,
                List.of(valued(bread)), List.of(valued(emerald), valued(dirt)), 1, 1, 1, willing,
                willing ? Optional.empty() : Optional.of("price_too_low"), Optional.empty(), Optional.empty(), List.of());
            return Optional.of(new VillagerMerchantWindows.Judged(resident, quote, economy));
        }, paper, () -> originalTime, sales::add);
    }
    private PlayerMerchantWindow.Receipt observation(PlayerMerchantWindow.State state) {
        return new PlayerMerchantWindow.Receipt(paper.offer, state, Optional.empty(), Optional.empty(), List.of(),
            Optional.empty(), Optional.empty(), PlayerMerchantWindow.ReturnState.AWAITING_CLOSE);
    }
    private void open(VillagerMerchantWindows owner) {
        var awaiting = owner.open(request).toCompletableFuture();
        assertFalse(awaiting.isDone());
        assertFalse(owner.mayOpen(resident.character(), player));
        paper.reply = observation(PlayerMerchantWindow.State.OPEN);
        paper.opened.complete(ApiResult.success(paper.reply));
        assertEquals(paper.offer.session(), awaiting.join().value().orElseThrow());
        assertEquals(List.of(dirt, emerald), paper.offer.costs());
        assertEquals(bread, paper.offer.output());
        assertTrue(sales.isEmpty());
    }
    private PlayerMerchantWindow.Receipt settled(UUID operation) {
        return new PlayerMerchantWindow.Receipt(paper.offer, PlayerMerchantWindow.State.SETTLED, Optional.of(operation),
            Optional.of(originalTime), List.of(new PlayerMerchantWindow.Input(0, dirt.item(), "a".repeat(64), 7, 4, 0, 3),
            new PlayerMerchantWindow.Input(1, emerald.item(), "b".repeat(64), 3, 2, 0, 1)), Optional.of("f".repeat(64)),
            Optional.of(UUID.randomUUID()), PlayerMerchantWindow.ReturnState.UNCONFIRMED);
    }

    @Test void originalManualHoldSurvivesPickerHandoffAndIsRequiredAtTheNativeResult(VillagerDatabase db) {
        var registry = new VillagerEngagementRegistry();
        var manual = new VillagerResidentRequest(ai.epic.villagers.subject.VillagerOwnership.PLUGIN_KEY, resident.actor(),
            resident.character(), player, request.action(), 6000);
        var seller = owner(db, manual);
        var hold = registry.beginTrade(resident.actor(), player, 6000, 710).orElseThrow();
        registry.expire(1270);
        var opened = seller.open(manual, () -> registry.tradeHeld(resident.actor(), player, hold, 1270)).toCompletableFuture();
        assertTrue(paper.authority.current(paper.offer));
        paper.reply = observation(PlayerMerchantWindow.State.OPEN);
        paper.opened.complete(ApiResult.success(paper.reply));
        assertEquals(paper.offer.session(), opened.join().value().orElseThrow());
        registry.end(hold, ai.epic.villagers.api.VillagerEngagementState.RELEASED);
        var replacement = registry.beginTrade(resident.actor(), player, 6000, 1280).orElseThrow();
        assertTrue(registry.tradeHeld(resident.actor(), player, replacement, 1290));
        assertFalse(paper.authority.current(paper.offer));
        assertFalse(paper.authority.authorize(paper.offer, result));
        assertTrue(sales.isEmpty());
    }

    @Test void paidResultKeepsBothOriginalPricesAndOnePrivateSaleAfterColdReopen(VillagerDatabase db) {
        var seller = owner(db);
        open(seller);
        assertEquals(ExchangeEconomy.COUNTED, paper.market);
        assertTrue(paper.authority.authorize(paper.offer, result));
        assertTrue(paper.authority.current(paper.offer), "original terms remain checkable after admission");
        assertFalse(paper.authority.authorize(paper.offer, result));
        assertFalse(paper.authority.authorize(paper.offer, UUID.randomUUID()));
        seller.close();
        available = false;
        var recovered = owner(db);
        paper.reply = settled(UUID.randomUUID());
        recovered.tick();
        assertTrue(sales.isEmpty());
        paper.reply = settled(result);
        recovered.tick();
        assertEquals(List.of(new VillagerMerchantReceipt(result, paper.offer.session(), player, resident.actor(), resident.character(),
            resident.body(), resident.world(), originalTime, List.of(dirt, emerald), bread)), sales);
        recovered.tick();
        owner(db).tick();
        assertEquals(1, sales.size());
        assertEquals(1, paper.opens);
        assertEquals(VillagerPlayerItemAuthority.State.RESOLVED,
            new VillagerPlayerItemAuthority(db, () -> originalTime).get(paper.offer.session()).orElseThrow().state());
    }

    @Test void stalePriceOrChangedMarketClassCannotPassAndClosingWithoutATakeMakesNoDeed(VillagerDatabase db) {
        var seller = owner(db);
        economy = ExchangeEconomy.NOT_COUNTED;
        open(seller);
        assertEquals(ExchangeEconomy.NOT_COUNTED, paper.market);
        economy = ExchangeEconomy.COUNTED;
        assertFalse(paper.authority.authorize(paper.offer, result));
        economy = ExchangeEconomy.NOT_COUNTED;
        willing = false;
        assertFalse(paper.authority.authorize(paper.offer, result));
        willing = true;
        available = false;
        assertFalse(paper.authority.authorize(paper.offer, result));
        paper.reply = observation(PlayerMerchantWindow.State.CLOSED);
        seller.tick();
        assertTrue(sales.isEmpty());
        assertTrue(seller.mayOpen(resident.character(), player));
    }

    @Test void storeStockCannotBeSubstitutedForCarriedGoodsAndUnjudgedTermsNeverOpen(VillagerDatabase db) {
        var seller = owner(db);
        var store = new VillagerResidentRequest(request.holder(), resident.actor(), resident.character(), player,
            new VillagerRequestAction.SellFromStore(List.of(bread), List.of(emerald)), 120);
        assertTrue(seller.open(store).toCompletableFuture().join().value().isEmpty());
        willing = false;
        assertEquals("price_too_low", seller.open(request).toCompletableFuture().join().code());
        assertEquals(0, paper.opens);
    }
}
