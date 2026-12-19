package ai.epic.villagers.runtime;

import ai.epic.core.api.*;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.*;
import ai.epic.villagers.*;
import ai.epic.villagers.api.*;
import ai.epic.villagers.economy.VillagerTradeValuesFixture;
import ai.epic.villagers.storage.*;
import java.time.Instant;
import java.util.*;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import static org.junit.jupiter.api.Assertions.*;

/** Real existing durable village-craft dispatch, with visitor forecasts and no advance exchange. */
@ExtendWith(VillagerTestDatabase.class)
final class VillagerVisitorCraftingTest {
    final VillagerVisitorCraftsTest fixture=new VillagerVisitorCraftsTest();
    final VillagerCoreApiFixture core=fixture.core;
    final List<ActorId> released=new ArrayList<>();
    final Logger logger=Logger.getLogger("visitor-crafting-test");
    VillagerCrafting crafting;
    boolean actualTable;
    VillagerResidentCapture capture(){return VillagerResidentViews.capture(1,fixture.maker,fixture.trader);}
    void setup(VillagerDatabase db) {
        core.actors.register(fixture.maker.snapshot());core.actors.register(fixture.trader.snapshot());
        var catalog=new VillagerVillageFeatureCatalog((k,w,x,y,z)->new org.bukkit.Location(w,x+.5,y,z+.5));
        var tables=new VillagerWorkstationBlocks(new VillagerWorkstationBlocks.Cells(){
            public Optional<String> key(org.bukkit.World w,int x,int y,int z){return Optional.of(actualTable&&x==20&&y==64&&z==0?"minecraft:crafting_table":y<64?"minecraft:dirt":"minecraft:air");}
            public boolean solid(org.bukkit.World w,int x,int y,int z){return y<64;}
        });
        if(actualTable){catalog.observe("village-a",fixture.world.world(),List.of(new VillagerFeatureSighting(VillagerVillageFeatureKind.WORKSTATION,fixture.world.worldId(),20,64,0)),0);}
        crafting=new VillagerCrafting(core.inventory,VillagerCraftFixture.dispatch(core,db),core.worldActions,
            core.capabilities,core.workOutcomes(),catalog,tables,fixture::wishes,released::add,Instant::now,logger);
        crafting.visitorProduction(fixture.production);
    }
    void tick(long tick){crafting.tick(tick,capture(),Set.of(),Set.of());}
    @Test void nativeCraftConsumesOnlyHostMaterialsWithDurableVisitContextAndNoAdvancePayment(VillagerDatabase db)throws Exception {
        setup(db);tick(1);
        assertEquals(1,core.inventory.crafts.size());
        var request=core.inventory.crafts.getFirst();
        assertEquals("minecraft:oak_planks",request.recipe().value());assertEquals(1,request.crafts());
        assertTrue(core.inventory.transfers.isEmpty());assertEquals(64,core.inventory.count(fixture.trader.actorId(),"minecraft:cobblestone"));
        assertEquals(0,core.inventory.count(fixture.maker.actorId(),fixture.planks.value()));
        db.read(c->{try(var s=c.createStatement();var rows=s.executeQuery("SELECT context FROM craft_tasks")){
            assertTrue(rows.next());assertTrue(rows.getString(1).contains("visitorDemand="));}return null;});
        core.inventory.completeCraft(Map.of("minecraft:oak_log",-1,"minecraft:oak_planks",4));tick(41);tick(81);
        assertEquals(1,core.inventory.crafts.size());assertEquals(4,core.inventory.count(fixture.maker.actorId(),"minecraft:oak_planks"));
        assertTrue(core.inventory.transfers.isEmpty());assertEquals(64,core.inventory.count(fixture.trader.actorId(),"minecraft:cobblestone"));
        var normal=fixture.offers.offer(fixture.offers.side(fixture.maker),fixture.offers.side(fixture.trader),fixture.shopping.getFirst()).orElseThrow();
        assertTrue(normal.terms().deal());assertTrue(normal.goods().amount()<=4,"only real current spare output can be bartered");
    }
    VillagerResidentView secondCrafter() {
        var second=VillagerResidentViews.view(fixture.world,31,fixture.maker.professionId(),VillagerScheduleKind.STANDARD,
            VillagerDailyPhase.ACTIVE,false);
        core.actors.register(second.snapshot());core.inventory.carry(second.actorId(),"minecraft:oak_log",1);
        return second;
    }
    @Test void twoHostCraftersStartOnlyOneNativeCraftForTheSameVisitAndItem(VillagerDatabase db) {
        setup(db);var second=secondCrafter();
        crafting.tick(1,VillagerResidentViews.capture(1,fixture.maker,second,fixture.trader),Set.of(),Set.of());
        assertEquals(1,core.inventory.crafts.size(),"the second crafter sees the first one's order for this visit and item");
    }
    @Test void theSecondHostCrafterAloneWouldMakeForTheSameVisit(VillagerDatabase db) {
        setup(db);var second=secondCrafter();
        crafting.tick(1,VillagerResidentViews.capture(1,second,fixture.trader),Set.of(),Set.of());
        assertEquals(List.of(second.actorId()),core.inventory.crafts.stream().map(request->request.actorId()).toList());
    }
    @Test void departedVisitorStopsBeforeNextRecipeButKeepsActualIntermediateGoods(VillagerDatabase db) {
        actualTable=true;
        fixture.shopping=List.of(new VillagerWish(VillagerWishKind.NEED,VillagerWishPurpose.TOOL,
            List.of(new ItemKey("minecraft:wooden_pickaxe")),1,0,"home needs a pickaxe"));
        core.inventory.carry(fixture.maker.actorId(),"minecraft:oak_log",3);
        setup(db);tick(1);assertEquals(1,core.inventory.crafts.size());
        assertEquals("minecraft:oak_planks",core.inventory.crafts.getFirst().recipe().value());
        fixture.visits.clear();tick(41);
        assertEquals(1,core.inventory.crafts.size(),"admitted native work remains its existing owner's task");
        core.inventory.completeCraft(Map.of("minecraft:oak_log",-1,"minecraft:oak_planks",4));tick(81);tick(121);
        assertEquals(1,core.inventory.crafts.size(),"no sticks or pickaxe after the visitor leaves");
        assertEquals(4,core.inventory.count(fixture.maker.actorId(),"minecraft:oak_planks"));
        assertEquals(0,core.inventory.count(fixture.maker.actorId(),"minecraft:wooden_pickaxe"));
        assertTrue(core.inventory.transfers.isEmpty());
    }
    @Test void alarmBusyOrLocalNeedCannotStartCommercialNativeWork(VillagerDatabase db) {
        setup(db);crafting.tick(1,capture(),Set.of(fixture.maker.villageKey()),Set.of());assertTrue(core.inventory.crafts.isEmpty());
        crafting.tick(41,capture(),Set.of(),Set.of(fixture.maker.actorId()));assertTrue(core.inventory.crafts.isEmpty());
        fixture.wished.put(fixture.maker.actorId(),List.of(new VillagerWish(VillagerWishKind.NEED,VillagerWishPurpose.TOOL,
            List.of(new ItemKey("minecraft:wooden_pickaxe")),1,0,"host pickaxe comes first")));
        tick(81);
        assertFalse(core.inventory.crafts.stream().anyMatch(r->r.recipe().value().equals("minecraft:oak_planks")),
            "host pickaxe bill is incomplete, so visitor demand cannot take its log");
    }
    @Test void failedSqlIntentWritesCannotStartCommercialNativeCraft(VillagerDatabase db)throws Exception {
        setup(db);db.write(c->{try(var s=c.createStatement()){s.execute("CREATE TRIGGER reject_visitor BEFORE INSERT ON craft_tasks BEGIN SELECT RAISE(FAIL,'expected visitor task failure'); END");}});
        tick(1);assertTrue(core.inventory.crafts.isEmpty());assertEquals(1,core.inventory.count(fixture.maker.actorId(),"minecraft:oak_log"));
        assertTrue(core.inventory.transfers.isEmpty());
    }
    @Test void actualObligationFilteredMaterialsCannotFundVisitorProduction(VillagerDatabase db)throws Exception {
        var ledger=new VillagerObligations(new VillagerObligationStore(db),()->1000L,logger);
        var exchange=new ai.epic.core.api.trade.ExchangeRequestId(UUID.randomUUID());
        ledger.receiving(exchange,VillagerRequestId.random(),fixture.maker.resident().identityId(),UUID.randomUUID(),
            List.of(new VillagerObligations.Line(new ItemKey("minecraft:oak_log"),1,VillagerObligationStore.Purpose.MATERIAL)));
        ledger.settle(id->VillagerObligations.Settled.MOVED,identity->Optional.of(core.inventory.counts.getOrDefault(fixture.maker.actorId(),Map.of())));
        var filtered=new VillagerObligationReads(ledger).inventory(core.inventory,id->Optional.of(
            id.equals(fixture.maker.actorId())?fixture.maker.resident().identityId():fixture.trader.resident().identityId()));
        var prices=new VillagerNeighbourOffers(filtered,fixture::wishes,id->Set.of(),VillagerDispositions::neutral,fixture.appraiser);
        var demand=new VillagerVisitorCrafts(filtered,fixture::wishes,v->List.copyOf(fixture.visits),
            id->Optional.of(fixture.shopping),prices::production,prices::spareItems);
        assertTrue(demand.choose(fixture.maker,capture(),true,item->true,d->false).isEmpty());
        assertEquals(1,core.inventory.count(fixture.maker.actorId(),"minecraft:oak_log"));
        assertTrue(core.inventory.crafts.isEmpty());assertTrue(core.inventory.transfers.isEmpty());
    }

    @Test
    void materialReadsExcludeCurrentCharacterDebtAndKeepTheLedgersPhysicalCount(VillagerDatabase db) throws Exception {
        final var ledger = new VillagerObligations(new VillagerObligationStore(db), () -> 1000L, logger);
        final var actor = fixture.maker.actorId();
        final var original = fixture.maker.resident().identityId();
        final var log = new ItemKey("minecraft:oak_log");
        core.inventory.carry(actor, log.value(), 3);
        ledger.receiving(new ai.epic.core.api.trade.ExchangeRequestId(UUID.randomUUID()), VillagerRequestId.random(),
            original, UUID.randomUUID(), List.of(new VillagerObligations.Line(log, 2, VillagerObligationStore.Purpose.MATERIAL)));
        ledger.settle(id -> VillagerObligations.Settled.MOVED, character -> Optional.of(core.inventory.counts.get(actor)));

        final var identities = new HashMap<ActorId, UUID>();
        identities.put(actor, original);
        final var reads = new VillagerObligationReads(ledger);
        final var inventory = reads.coreApi(core.api(), id -> Optional.ofNullable(identities.get(id))).inventory();
        assertEquals(1, inventory.aggregateCounts(actor).value().orElseThrow().get(log));
        assertEquals(3, reads.body(actor).orElseThrow().get(log));
        identities.put(actor, fixture.trader.resident().identityId());
        assertEquals(3, inventory.aggregateCounts(actor).value().orElseThrow().get(log));
        identities.put(actor, original);
        core.inventory.carry(actor, log.value(), 1);
        assertFalse(inventory.aggregateCounts(actor).value().orElseThrow().containsKey(log));

        core.inventory.unreadable.add(actor);
        assertEquals(core.inventory.aggregateCounts(actor), inventory.aggregateCounts(actor));
        assertTrue(reads.body(actor).isEmpty());
        assertTrue(core.inventory.snapshotReads.isEmpty(), "every quantity read avoided building a slot snapshot");

        core.inventory.unreadable.clear();
        core.inventory.carry(actor, log.value(), 4);
        core.inventory.held.put(actor, log);
        core.inventory.checkpointSequence(53);
        final var full = inventory.snapshot(actor).value().orElseThrow();
        assertEquals(2, full.aggregateCounts().get(log));
        assertEquals(4, full.equipment().get(EquipmentSlot.MAIN_HAND).amount());
        assertEquals(53, full.checkpointSequence());
    }

    @Test void actualObligationFilteredVisitorPurseCannotBeProspectivePayment(VillagerDatabase db)throws Exception {
        var ledger=new VillagerObligations(new VillagerObligationStore(db),()->1000L,logger);
        var item=new ItemKey("minecraft:cobblestone");
        ledger.receiving(new ai.epic.core.api.trade.ExchangeRequestId(UUID.randomUUID()),VillagerRequestId.random(),
            fixture.trader.resident().identityId(),UUID.randomUUID(),List.of(new VillagerObligations.Line(item,64,VillagerObligationStore.Purpose.LOAD)));
        ledger.settle(id->VillagerObligations.Settled.MOVED,identity->Optional.of(core.inventory.counts.getOrDefault(fixture.trader.actorId(),Map.of())));
        var filtered=new VillagerObligationReads(ledger).inventory(core.inventory,id->Optional.of(
            id.equals(fixture.maker.actorId())?fixture.maker.resident().identityId():fixture.trader.resident().identityId()));
        var prices=new VillagerNeighbourOffers(filtered,fixture::wishes,id->Set.of(),VillagerDispositions::neutral,fixture.appraiser);
        var demand=new VillagerVisitorCrafts(filtered,fixture::wishes,v->List.copyOf(fixture.visits),id->Optional.of(fixture.shopping),prices::production,prices::spareItems);
        assertTrue(demand.choose(fixture.maker,capture(),true,itemKey->true,d->false).isEmpty());
        assertEquals(64,core.inventory.count(fixture.trader.actorId(),item.value()));
        assertTrue(core.inventory.crafts.isEmpty());assertTrue(core.inventory.transfers.isEmpty());
    }

}
