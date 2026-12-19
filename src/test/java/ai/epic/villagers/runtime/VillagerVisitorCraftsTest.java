package ai.epic.villagers.runtime;

import ai.epic.core.api.*;
import ai.epic.core.api.inventory.*;
import ai.epic.villagers.*;
import ai.epic.villagers.api.*;
import ai.epic.villagers.economy.VillagerTradeValuesFixture;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Prospective demand uses real affordability/materials, without creating trade stock or a binding quote. */
final class VillagerVisitorCraftsTest {
    final VillagerCoreApiFixture core=new VillagerCoreApiFixture();
    final VillagerWorldFixture world=new VillagerWorldFixture();
    final VillagerResidentView maker=VillagerResidentViews.view(world,10,"carpenter",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
    final VillagerResidentView trader=away(VillagerResidentViews.view(world,12,"merchant",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false));
    final ItemKey planks=new ItemKey("minecraft:oak_planks");
    final Map<ai.epic.core.api.actor.ActorId,List<VillagerWish>> wished=new HashMap<>();
    final List<VillagerVisit> visits=new ArrayList<>();
    List<VillagerWish> shopping=List.of(new VillagerWish(VillagerWishKind.NEED,VillagerWishPurpose.BUILDING,List.of(planks),4,0,"home lacks planks"));
    boolean valuesAvailable=true,wishesAvailable=true;
    final VillagerTradeAppraiser appraiser=new VillagerTradeAppraiser(()->valuesAvailable?Optional.of(
        VillagerTradeValuesFixture.valuation(Map.of(planks,1D,new ItemKey("minecraft:cobblestone"),1D,new ItemKey("minecraft:oak_log"),4D,
                new ItemKey("minecraft:wooden_pickaxe"),4D,new ItemKey("minecraft:stick"),0.5D),
            Map.of(planks,Set.of("builder")))):Optional.empty());
    final VillagerNeighbourOffers offers=new VillagerNeighbourOffers(core.inventory,this::wishes,id->Set.of(),VillagerDispositions::neutral,appraiser);
    final VillagerVisitorCrafts production=new VillagerVisitorCrafts(core.inventory,this::wishes,v->List.copyOf(visits),
        id->id.equals(trader.actorId())?Optional.of(shopping):Optional.empty(),offers::production,offers::spareItems);

    VillagerVisitorCraftsTest() {
        visits.add(visit(VillagerVisitState.VISITING,trader));
        core.inventory.carry(maker.actorId(),"minecraft:oak_log",1);
        core.inventory.carry(trader.actorId(),"minecraft:cobblestone",64);
    }
    static VillagerResidentView away(VillagerResidentView view) {
        return new VillagerResidentView(view.resident(),view.snapshot(),view.world(),view.position(),view.phase(),view.onDuty(),"trader-home",view.villageCenter());
    }
    ApiResult<List<VillagerWish>> wishes(ai.epic.core.api.actor.ActorId actor) {
        return wishesAvailable?ApiResult.success(wished.getOrDefault(actor,List.of())):ApiResult.failure(ApiOutcome.UNAVAILABLE,"wishes_unavailable","fixture");
    }
    VillagerVisit visit(VillagerVisitState state,VillagerResidentView resident) {
        return new VillagerVisit(new VillagerVisitId(UUID.randomUUID()),new VillagerEncounterParty(resident.actorId(),resident.resident().identityId()),
            "trader-home",maker.villageKey(),state,List.of(),List.of(planks),0,Optional.of(1L),Optional.empty(),Optional.empty());
    }
    Optional<VillagerVisitorCrafts.Demand> choose() {
        return production.choose(maker,VillagerResidentViews.capture(1,maker,trader),true,item->true,d->false);
    }
    @Test void currentVisitorWithRealBillAndOrdinaryAffordableBarterCreatesOnlyDemand() {
        var demand=choose().orElseThrow();
        assertEquals(4,demand.amount());assertEquals(planks,demand.item());assertEquals(trader.resident().identityId(),demand.character());
        assertEquals(0,core.inventory.count(maker.actorId(),planks.value()));assertEquals(1,core.inventory.count(maker.actorId(),"minecraft:oak_log"));
        assertTrue(core.inventory.crafts.isEmpty());assertTrue(core.inventory.transfers.isEmpty());
    }
    @Test void missingHostNeedOrUnknownWishReadPrecedesCommercialWork() {
        wished.put(maker.actorId(),List.of(new VillagerWish(VillagerWishKind.NEED,VillagerWishPurpose.TOOL,
            List.of(new ItemKey("minecraft:wooden_pickaxe")),1,0,"host needs a pickaxe")));
        assertTrue(choose().isEmpty());wished.clear();wishesAvailable=false;assertTrue(choose().isEmpty());
    }
    @Test void noMaterialsExistingGoodsOrUnreadInventoryCannotBecomeProducedStock() {
        core.inventory.carry(maker.actorId(),"minecraft:oak_log",0);assertTrue(choose().isEmpty());
        core.inventory.carry(maker.actorId(),"minecraft:oak_log",1);core.inventory.carry(maker.actorId(),planks.value(),4);assertTrue(choose().isEmpty());
        core.inventory.carry(maker.actorId(),planks.value(),0);core.inventory.unreadable.add(maker.actorId());assertTrue(choose().isEmpty());
    }
    @Test void amountFitsWholeRealRecipeBillRatherThanFirstIntermediateStep() {
        shopping=List.of(new VillagerWish(VillagerWishKind.NEED,VillagerWishPurpose.BUILDING,List.of(planks),64,0,"home lacks planks"));
        assertEquals(4,choose().orElseThrow().amount(),"one actual log makes only four planks");
    }
    @Test void noPaymentOrUnavailableCoreEconomyCreatesNoProductionRequest() {
        core.inventory.carry(trader.actorId(),"minecraft:cobblestone",0);assertTrue(choose().isEmpty());
        core.inventory.carry(trader.actorId(),"minecraft:cobblestone",64);valuesAvailable=false;assertTrue(choose().isEmpty());
    }
    @Test void departedOrReplacementTraderCannotInheritCurrentVisitDemand() {
        var demand=choose().orElseThrow();visits.clear();assertFalse(production.current(demand,maker,VillagerResidentViews.capture(2,maker,trader),true));
        var replacement=away(VillagerResidentViews.view(world,12,"merchant",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false));
        visits.add(visit(VillagerVisitState.VISITING,trader));
        assertTrue(production.choose(maker,VillagerResidentViews.capture(2,maker,replacement),true,item->true,d->false).isEmpty());
    }
    @Test void currentDemandRechecksPriceMaterialsAndMakerIncarnationBeforeAnotherStep() {
        var demand=choose().orElseThrow();valuesAvailable=false;assertFalse(production.current(demand,maker,VillagerResidentViews.capture(2,maker,trader),true));
        valuesAvailable=true;core.inventory.carry(maker.actorId(),"minecraft:oak_log",0);assertFalse(production.current(demand,maker,VillagerResidentViews.capture(2,maker,trader),true));
        core.inventory.carry(maker.actorId(),"minecraft:oak_log",1);
        var replacement=VillagerResidentViews.view(world,10,"carpenter",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
        assertFalse(production.current(demand,replacement,VillagerResidentViews.capture(2,replacement,trader),true));
    }
    @Test void unconfirmedCaptureWrongRoleAndReservedDemandMakeNoOrder() {
        assertTrue(production.choose(maker,VillagerResidentCapture.incomplete(1),true,item->true,d->false).isEmpty());
        assertTrue(production.choose(maker,VillagerResidentViews.capture(1,maker,trader),true,item->false,d->false).isEmpty());
        assertTrue(production.choose(maker,VillagerResidentViews.capture(1,maker,trader),true,item->true,d->true).isEmpty());
    }
    @Test void anotherResidentsNeededToolIsNotPretendedSaleStock() {
        var target=new ItemKey("minecraft:wooden_pickaxe");
        shopping=List.of(new VillagerWish(VillagerWishKind.NEED,VillagerWishPurpose.TOOL,List.of(target),1,0,"home needs a pickaxe"));
        core.inventory.carry(maker.actorId(),"minecraft:oak_log",3);
        var miner=VillagerResidentViews.view(world,14,"miner",VillagerScheduleKind.STANDARD,VillagerDailyPhase.ACTIVE,false);
        core.inventory.carry(miner.actorId(),target.value(),1);
        assertTrue(offers.side(miner).spare().stream().noneMatch(line->line.item().equals(target)));
        assertTrue(production.choose(maker,VillagerResidentViews.capture(1,maker,trader,miner),true,item->true,d->false).isPresent());
    }

    @Test void makersExistingReserveCannotSatisfyAdditionalProductionBill() {
        core.inventory.carry(maker.actorId(),"minecraft:oak_log",0);
        core.inventory.carry(maker.actorId(),planks.value(),2);
        assertTrue(offers.side(maker).spare().stream().noneMatch(line->line.item().equals(planks)));
        assertTrue(choose().isEmpty(),"existing kept planks are not newly producible goods");
    }

}
