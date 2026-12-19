package ai.epic.villagers.runtime;

import static org.junit.jupiter.api.Assertions.*;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.*;
import ai.epic.villagers.storage.*;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/** Exercises judged recipe terms and native event admission against the durable Villagers owner ledger. */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerMerchantTermsTest {
    final UUID character=UUID.randomUUID(),player=UUID.randomUUID(),body=UUID.randomUUID(),world=UUID.randomUUID();
    final ActorId actor=ActorId.random();
    final Instant now=Instant.parse("2026-11-17T21:00:00Z"),expiry=now.plusSeconds(30);
    ExchangeLine line(String item,int amount){return new ExchangeLine(new ItemKey("minecraft:"+item),amount);}
    VillagerResidentRequest request(List<ExchangeLine> out,List<ExchangeLine> in) {
        return new VillagerResidentRequest(VillagerDispositionService.HOLDER,actor,character,player,new VillagerRequestAction.Trade(out,in),600);
    }
    VillagerTradeQuote quote(VillagerResidentRequest request,boolean accepted) {
        return new VillagerTradeQuote(actor,character,player,10,
            VillagerRequestPolicy.residentGives(request.action()).stream().map(this::valued).toList(),
            VillagerRequestPolicy.playerGives(request.action()).stream().map(this::valued).toList(),1,1,1,accepted,
            accepted?Optional.empty():Optional.of("price_too_low"),Optional.empty(),Optional.empty(),List.of());
    }
    VillagerQuoteLine valued(ExchangeLine line){return new VillagerQuoteLine(line.item(),line.amount(),1,VillagerQuoteBasis.CATALOG,Optional.empty());}
    VillagerPlayerItemAuthority.Intent intent(VillagerResidentRequest request)throws Exception {
        return VillagerMerchantTerms.intent(UUID.randomUUID(),request,quote(request,true),body,world,"minecraft:overworld",expiry).orElseThrow();
    }
    @Test
    void storeSourcePlanAndNativeTakeSurviveReopenWithoutReadmittingASecondSale(VillagerDatabase database) throws Exception {
        var good = line("spruce_log",39);
        var sale = new VillagerResidentRequest(VillagerDispositionService.HOLDER,actor,character,player,
            new VillagerRequestAction.SellFromStore(List.of(good),List.of(line("emerald",1))),600);
        var original = intent(sale);
        var chest = new ai.epic.core.api.WorldPosition(world,"minecraft:overworld",2.5,64.5,4.5,0,0);
        var sources = List.of(new VillagerStoreStock.Fetch(chest,good.item(),39));
        var plan = VillagerStoreSaleOrders.Plan.of(original,ai.epic.core.api.trade.ExchangeEconomy.COUNTED,sources);
        var journal = new VillagerStoreSaleOrders(database);
        assertTrue(journal.prepare(plan));
        assertTrue(journal.prepare(plan));
        var other = VillagerStoreSaleOrders.Plan.of(intent(sale),ai.epic.core.api.trade.ExchangeEconomy.COUNTED,sources);
        assertFalse(journal.prepare(other),"the original seller's custody is already reserved");
        var reopened = new VillagerStoreSaleOrders(database);
        var first = reopened.active().getFirst();
        assertEquals(plan,first.original());
        var opening = reopened.advance(first,VillagerStoreSaleOrders.Phase.OPENING,Optional.empty());
        assertThrows(IOException.class,() -> reopened.advance(first,VillagerStoreSaleOrders.Phase.OPENING,Optional.empty()));
        assertFalse(reopened.prepare(plan));
        var take = UUID.randomUUID();
        var settled = reopened.advance(opening,VillagerStoreSaleOrders.Phase.SOLD,Optional.of(take));
        assertEquals(settled,new VillagerStoreSaleOrders(database).active().getFirst());
        assertThrows(IOException.class,() -> reopened.advance(settled,VillagerStoreSaleOrders.Phase.DONE,Optional.of(UUID.randomUUID())));
        reopened.advance(settled,VillagerStoreSaleOrders.Phase.DONE,Optional.of(take));
        assertTrue(new VillagerStoreSaleOrders(database).active().isEmpty());
        assertFalse(reopened.prepare(plan),"retired physical id cannot start over");
        assertTrue(reopened.prepare(other),"seller is now free under another original");
    }

    @Test void oneExactRecipeKeepsTwoInputTotalsAndOriginalOutputWithoutBundling()throws Exception {
        var request=request(List.of(line("bread",13)),List.of(line("emerald",1),line("dirt",7)));
        var recipe=VillagerMerchantTerms.judge(request,quote(request,true)).recipe().orElseThrow();
        assertEquals(List.of(line("dirt",7),line("emerald",1)),recipe.inputs());assertEquals(line("bread",13),recipe.output());
        assertEquals(request,VillagerMerchantTerms.decode(VillagerMerchantTerms.encode(request)));
        var store=new VillagerResidentRequest(request.holder(),actor,character,player,new VillagerRequestAction.SellFromStore(
            List.of(line("bread",13)),List.of(line("emerald",1))),600);
        assertEquals(store,VillagerMerchantTerms.decode(VillagerMerchantTerms.encode(store)));
    }

    @Test void manualPersonalMerchantKeepsItsOwnHolderAndRequiresAnOriginalResultTake(VillagerDatabase db) throws Exception {
        var ledger = new VillagerPlayerItemAuthority(db, () -> now);
        var window = new VillagerNativeWindowAuthority(ledger, () -> now);
        var resident = new VillagerNativeWindowAuthority.Resident(actor, character, body, world, "minecraft:overworld");
        var trade = new VillagerRequestAction.Trade(List.of(line("rabbit", 1)), List.of(line("bread", 2)));
        var holder = ai.epic.villagers.subject.VillagerOwnership.PLUGIN_KEY;
        var manual = new VillagerResidentRequest(holder, actor, character, player, trade, 600);
        var outsider = new VillagerResidentRequest(new ai.epic.core.api.PluginKey("other"), actor, character, player, trade, 600);
        var store = new VillagerResidentRequest(holder, actor, character, player,
            new VillagerRequestAction.SellFromStore(trade.residentGives(), trade.playerGives()), 600);
        assertFalse(VillagerNativeWindowAuthority.merchantHolder(outsider));
        assertFalse(VillagerNativeWindowAuthority.merchantHolder(store));
        UUID session = UUID.randomUUID(), event = UUID.randomUUID();
        assertTrue(window.prepareMerchant(session, resident, manual, quote(manual, false), expiry).isEmpty());
        var recipe = window.prepareMerchant(session, resident, manual, quote(manual, true), expiry).orElseThrow();
        assertEquals(trade.playerGives(), recipe.inputs());
        assertEquals(trade.residentGives().getFirst(), recipe.output());
        assertEquals(holder, ledger.get(session).orElseThrow().intent().holder());
        assertEquals(VillagerPlayerItemAuthority.State.OPEN, ledger.get(session).orElseThrow().state());
        assertFalse(window.giftClose(session, event, player, resident));
        assertFalse(window.merchantResult(session, event, UUID.randomUUID(), resident, manual, quote(manual, true)));
        assertTrue(window.merchantResult(session, event, player, resident, manual, quote(manual, true)));
        assertFalse(window.merchantResult(session, event, player, resident, manual, quote(manual, true)));
    }

    @Test void onlyAnOriginalMerchantResultCanClaimItsExactQuoteOnce(VillagerDatabase db) throws Exception {
        final var window = new VillagerNativeWindowAuthority(new VillagerPlayerItemAuthority(db, () -> now), () -> now);
        final var resident = new VillagerNativeWindowAuthority.Resident(actor, character, body, world, "minecraft:overworld");
        final var request = request(List.of(line("bread", 1)), List.of(line("emerald", 1)));
        final UUID session = UUID.randomUUID(), event = UUID.randomUUID();
        assertTrue(window.prepareMerchant(session, resident, request, quote(request,true), expiry).isPresent());
        assertFalse(window.giftClose(session, event, player, resident));
        assertFalse(window.merchantResult(session, event, UUID.randomUUID(), resident, request, quote(request,true)));
        assertFalse(window.merchantResult(session, event, player, resident, request, quote(request,false)));
        assertTrue(window.merchantResult(session, event, player, resident, request, quote(request,true)));
        assertFalse(window.merchantResult(session, event, player, resident, request, quote(request,true)));
        final var reopened = new VillagerNativeWindowAuthority(new VillagerPlayerItemAuthority(db, () -> now), () -> now);
        assertFalse(reopened.merchantResult(session, event, player, resident, request, quote(request,true)));
        assertFalse(reopened.abandon(session, player, resident, VillagerPlayerItemAuthority.Act.MERCHANT_RESULT));
    }

    @Test void giftCloseAndReplayedDeedKeepBothOriginalIdsAndSubjects(VillagerDatabase db) {
        final var window = new VillagerNativeWindowAuthority(new VillagerPlayerItemAuthority(db, () -> now), () -> now);
        final var resident = new VillagerNativeWindowAuthority.Resident(actor, character, body, world, "minecraft:overworld");
        final var otherBody = new VillagerNativeWindowAuthority.Resident(actor, character, UUID.randomUUID(), world, "minecraft:overworld");
        final UUID session = UUID.randomUUID(), physical = UUID.randomUUID();
        final var receipt = new VillagerGiftReceipt(physical, session, physical, player, actor, character, body, world,
            now, List.of(line("bread", 4)));
        assertTrue(window.prepareGift(session, resident, player, expiry));
        assertFalse(window.matchesGiftClose(receipt));
        assertFalse(window.giftClose(session, physical, player, otherBody));
        assertFalse(window.giftClose(session, physical, UUID.randomUUID(), resident));
        assertTrue(window.giftClose(session, physical, player, resident));
        assertFalse(window.giftClose(session, physical, player, resident));
        final var reopened = new VillagerNativeWindowAuthority(new VillagerPlayerItemAuthority(db, () -> now), () -> now);
        assertTrue(reopened.matchesGiftClose(receipt));
        assertFalse(reopened.matchesGiftClose(new VillagerGiftReceipt(UUID.randomUUID(), session, physical, player,
            actor, character, body, world, now, receipt.delivered())));
        assertFalse(reopened.abandon(session, player, resident, VillagerPlayerItemAuthority.Act.GIFT_CLOSE));
    }
    @Test void unsupportedShapeOrUnacceptablePriceIsRefusedInsteadOfRepriced() {
        var tooManyInputs=request(List.of(line("bread",1)),List.of(line("emerald",1),line("dirt",1),line("stone",1)));
        assertEquals("merchant_recipe_unrepresentable",VillagerMerchantTerms.judge(tooManyInputs,quote(tooManyInputs,true)).code());
        var twoOutputs=request(List.of(line("bread",1),line("oak_log",1)),List.of(line("emerald",1)));
        assertTrue(VillagerMerchantTerms.judge(twoOutputs,quote(twoOutputs,true)).recipe().isEmpty());
        var simple=request(List.of(line("bread",1)),List.of(line("emerald",1)));
        assertEquals("price_too_low",VillagerMerchantTerms.judge(simple,quote(simple,false)).code());
    }
    @Test void quoteCannotChangeGoodsPlayerCharacterOrHideAmountOverflow() {
        var original=request(List.of(line("bread",1)),List.of(line("emerald",1)));
        var different=request(List.of(line("bread",2)),List.of(line("emerald",1)));
        assertEquals("merchant_quote_terms_changed",VillagerMerchantTerms.judge(original,quote(different,true)).code());
        var other=new VillagerResidentRequest(original.holder(),actor,UUID.randomUUID(),player,original.action(),600);
        assertEquals("merchant_quote_identity_changed",VillagerMerchantTerms.judge(other,quote(original,true)).code());
        var forged=new VillagerTradeQuote(actor,character,player,10,List.of(valued(line("bread",1))),
            List.of(valued(line("emerald",Integer.MAX_VALUE)),valued(line("emerald",1))),1,1,1,true,Optional.empty(),Optional.empty(),Optional.empty(),List.of());
        assertEquals("merchant_amount_overflow",VillagerMerchantTerms.judge(original,forged).code());
    }
    @Test void resultRejudgesOriginalFullBodyWorldPriceAndExpiryInsteadOfAdoptingReplacement()throws Exception {
        var request=request(List.of(line("bread",13)),List.of(line("emerald",1)));var original=intent(request);
        assertEquals("merchant_terms_judged",VillagerMerchantTerms.rejudge(original,request,quote(request,true),body,world,"minecraft:overworld",now));
        assertEquals("price_too_low",VillagerMerchantTerms.rejudge(original,request,quote(request,false),body,world,"minecraft:overworld",now));
        assertEquals("merchant_session_changed",VillagerMerchantTerms.rejudge(original,request,quote(request,true),UUID.randomUUID(),world,"minecraft:overworld",now));
        assertEquals("merchant_session_changed",VillagerMerchantTerms.rejudge(original,request,quote(request,true),body,UUID.randomUUID(),"minecraft:overworld",now));
        assertEquals("merchant_expired",VillagerMerchantTerms.rejudge(original,request,quote(request,true),body,world,"minecraft:overworld",expiry));
        assertThrows(IOException.class,()->VillagerMerchantTerms.decode(VillagerPlayerWorkTerms.encode(new VillagerPlayerWorkTerms.Work(
            new VillagerResidentRequest(request.holder(),actor,character,player,new VillagerRequestAction.Take(List.of(line("emerald",1))),100),List.of()))));
    }
    @Test void exactSessionResultActConsumesOnceAndReloadKeepsUnknownWithoutFreshPermission(VillagerDatabase database)throws Exception {
        var request=request(List.of(line("bread",13)),List.of(line("emerald",1)));var original=intent(request);
        var owner=new VillagerPlayerItemAuthority(database,()->now);assertTrue(owner.prepare(original));
        var actual=new VillagerPlayerItemAuthority.Evidence(VillagerPlayerItemAuthority.Act.MERCHANT_RESULT,player,UUID.randomUUID());
        assertTrue(owner.decide(original,actual,true).orElseThrow().movementAuthorized());
        assertFalse(owner.decide(original,actual,true).orElseThrow().movementAuthorized());assertFalse(owner.abandonUnconsumed(original.offer()));
        var restarted=new VillagerPlayerItemAuthority(database,()->now);
        assertEquals(VillagerPlayerItemAuthority.State.REVIEW_REQUIRED,restarted.get(original.offer()).orElseThrow().state());
        assertEquals(original,restarted.get(original.offer()).orElseThrow().intent());assertFalse(restarted.decide(original,actual,true).orElseThrow().movementAuthorized());
    }
    @Test void closedOrFailedToRetireWindowCannotBeMistakenForAConsumedResult(VillagerDatabase database)throws Exception {
        var original=intent(request(List.of(line("bread",13)),List.of(line("emerald",1))));
        var owner=new VillagerPlayerItemAuthority(database,()->now);assertTrue(owner.prepare(original));
        database.writeDurable(c->{try(var q=c.createStatement()){q.execute("CREATE TRIGGER deny_close BEFORE UPDATE ON player_item_authorizations BEGIN SELECT RAISE(ABORT,'close fault'); END");}});
        assertFalse(owner.abandonUnconsumed(original.offer()));assertEquals(VillagerPlayerItemAuthority.State.OPEN,owner.get(original.offer()).orElseThrow().state());
        database.writeDurable(c->{try(var q=c.createStatement()){q.execute("DROP TRIGGER deny_close");}});
        assertTrue(owner.abandonUnconsumed(original.offer()));assertTrue(owner.abandonUnconsumed(original.offer()));
        assertTrue(owner.decide(original,new VillagerPlayerItemAuthority.Evidence(original.act(),player,UUID.randomUUID()),true).isEmpty());
        assertEquals(VillagerPlayerItemAuthority.State.EXPIRED,new VillagerPlayerItemAuthority(database,()->now).get(original.offer()).orElseThrow().state());
    }
}
