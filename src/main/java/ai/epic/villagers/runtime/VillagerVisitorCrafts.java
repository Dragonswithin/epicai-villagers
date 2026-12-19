package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.*;
import ai.epic.villagers.api.*;
import ai.epic.villagers.role.VillagerCraftingRecipes;
import ai.epic.villagers.role.VillagerRecipeBook;
import java.util.*;
import java.util.function.Function;

/** Bounded production demand for a current visitor; never a sale, gift or custody/stock assertion.
 * Existing ordinary trade policy is the only price owner and will re-quote any later actual exchange. */
final class VillagerVisitorCrafts {
    @FunctionalInterface interface Forecast {
        Optional<VillagerNeighbourOffers.Production> read(VillagerResidentView producer,VillagerResidentView visitor,
            VillagerWish wish,ItemKey target,int maximum);
    }
    record Demand(VillagerVisitId visit,ActorId visitor,UUID character,UUID makerCharacter,UUID makerBody,UUID world,String worldKey,ItemKey item,int amount,int targetTotal,
                  VillagerWishPurpose purpose) { }
    private final InventoryService inventory;
    private final Function<ActorId,ApiResult<List<VillagerWish>>> wishes;
    private final Function<String,List<VillagerVisit>> visits;
    private final Function<ActorId,Optional<List<VillagerWish>>> shopping;
    private final Forecast forecast;
    private final Function<VillagerResidentView,Set<ItemKey>> spareItems;

    VillagerVisitorCrafts(InventoryService inventory,Function<ActorId,ApiResult<List<VillagerWish>>> wishes,
        Function<String,List<VillagerVisit>> visits,Function<ActorId,Optional<List<VillagerWish>>> shopping,Forecast forecast,Function<VillagerResidentView,Set<ItemKey>> spareItems) {
        this.inventory=inventory;this.wishes=wishes;this.visits=visits;this.shopping=shopping;this.forecast=forecast;this.spareItems=spareItems;
    }

    Optional<Demand> choose(VillagerResidentView crafter,VillagerResidentCapture capture,boolean table,
                            java.util.function.Predicate<ItemKey> makes,java.util.function.Predicate<Demand> reserved) {
        try{return chooseKnown(crafter,capture,table,makes,reserved);}catch(RuntimeException unavailable){return Optional.empty();}
    }
    private Optional<Demand> chooseKnown(VillagerResidentView crafter,VillagerResidentCapture capture,boolean table,
                            java.util.function.Predicate<ItemKey> makes,java.util.function.Predicate<Demand> reserved) {
        if (!capture.complete()||crafter.position()==null||!crafter.snapshot().bindingAvailable()
            ||ai.epic.villagers.population.VillagerResidentDirectory.providerEntityId(crafter.snapshot()).isEmpty()
            ||!hostNeedsClear(crafter,capture)) { return Optional.empty(); }
        var carried = carried(crafter.actorId());
        if (carried.isEmpty()) { return Optional.empty(); }
        for (var visit : this.visits.apply(crafter.villageKey()).stream()
            .sorted(Comparator.comparing(v->v.visitId().value())).toList()) {
            var visitor = visitor(crafter,capture,visit);
            if (visitor.isEmpty()) { continue; }
            var shopping = this.shopping.apply(visit.trader().actorId());
            if (shopping.isEmpty()) { continue; }
            for (var wish : shopping.orElseThrow().stream().filter(w->w.missing()>0)
                .sorted(Comparator.comparing(w->w.kind()==VillagerWishKind.NEED?0:1)).toList()) {
                for (var item : wish.accepted()) {
                    if (!makes.test(item)||VillagerRecipeBook.recipe(item).isEmpty()) { continue; }
                    // Already carried sale stock gets its ordinary barter opportunity; no duplicate manufacture.
                    if (capture.residents().stream().filter(v->v.villageKey().equals(crafter.villageKey()))
                        .anyMatch(v->carried(v.actorId()).isEmpty()||this.spareItems.apply(v).contains(item))) { continue; }
                    int most=Math.min(VillagerCrafting.MAXIMUM_AMOUNT,wish.missing());
                    while(most>0&&!hasBill(item,Math.addExact(carried.orElseThrow().getOrDefault(item,0),most),carried.orElseThrow(),table)){most--;}
                    if(most==0){continue;}
                    var possible=this.forecast.read(crafter,visitor.orElseThrow(),wish,item,most);
                    if (possible.isEmpty()) { continue; }
                    int amount=possible.orElseThrow().amount();
                    var demand=new Demand(visit.visitId(),visit.trader().actorId(),visit.trader().identityId(),
                        crafter.resident().identityId(),ai.epic.villagers.population.VillagerResidentDirectory.providerEntityId(crafter.snapshot()).orElseThrow(),
                        crafter.world().getUID(),crafter.world().getKey().toString(),item,amount,Math.addExact(carried.orElseThrow().getOrDefault(item,0),amount),wish.purpose());
                    if (reserved.test(demand)||!hasBill(item,demand.targetTotal(),carried.orElseThrow(),table)) { continue; }
                    return Optional.of(demand);
                }
            }
        }
        return Optional.empty();
    }

    boolean current(Demand demand,VillagerResidentView crafter,VillagerResidentCapture capture,boolean table) {
        try{return currentKnown(demand,crafter,capture,table);}catch(RuntimeException unavailable){return false;}
    }
    private boolean currentKnown(Demand demand,VillagerResidentView crafter,VillagerResidentCapture capture,boolean table) {
        if (!capture.complete()||crafter==null||crafter.position()==null||!crafter.snapshot().bindingAvailable()
            ||!crafter.resident().identityId().equals(demand.makerCharacter())
            ||!ai.epic.villagers.population.VillagerResidentDirectory.providerEntityId(crafter.snapshot()).filter(demand.makerBody()::equals).isPresent()
            ||!crafter.world().getUID().equals(demand.world())||!crafter.world().getKey().toString().equals(demand.worldKey())
            ||!hostNeedsClear(crafter,capture)) { return false; }
        var visit=this.visits.apply(crafter.villageKey()).stream().filter(v->v.visitId().equals(demand.visit())).findFirst();
        if (visit.isEmpty()||!visit.orElseThrow().trader().identityId().equals(demand.character())
            ||!visit.orElseThrow().trader().actorId().equals(demand.visitor())) { return false; }
        var buyer=visitor(crafter,capture,visit.orElseThrow());
        var carried=carried(crafter.actorId());
        var shopping=this.shopping.apply(demand.visitor());
        if (buyer.isEmpty()||carried.isEmpty()||shopping.isEmpty()) { return false; }
        var wish=shopping.orElseThrow().stream().filter(w->w.accepted().contains(demand.item())&&w.missing()>=demand.amount()).findFirst();
        if (wish.isEmpty()) { return false; }
        var possible=this.forecast.read(crafter,buyer.orElseThrow(),wish.orElseThrow(),demand.item(),demand.amount());
        return possible.filter(p->p.amount()>=demand.amount()).isPresent()
            &&hasBill(demand.item(),demand.targetTotal(),carried.orElseThrow(),table);
    }

    private Optional<VillagerResidentView> visitor(VillagerResidentView crafter,VillagerResidentCapture capture,VillagerVisit visit) {
        return visit.state()!=VillagerVisitState.VISITING||!visit.hostVillage().equals(crafter.villageKey())
            ?Optional.empty():capture.byActor(visit.trader().actorId()).filter(v->v.resident().identityId().equals(visit.trader().identityId())
                &&v.position()!=null&&v.snapshot().bindingAvailable()&&v.world().getUID().equals(crafter.world().getUID())
                &&v.position().distanceSquared(crafter.position())<=VillagerNeighbourTrades.BUYER_REACH_BLOCKS*VillagerNeighbourTrades.BUYER_REACH_BLOCKS)
                .filter(v->carried(v.actorId()).isPresent());
    }

    private boolean hostNeedsClear(VillagerResidentView crafter,VillagerResidentCapture capture) {
        for (var resident : capture.residents()) {
            if (!resident.villageKey().equals(crafter.villageKey())) { continue; }
            var read=this.wishes.apply(resident.actorId());
            if (read.value().isEmpty()||read.value().orElseThrow().stream().anyMatch(w->w.kind()==VillagerWishKind.NEED&&w.missing()>0)) { return false; }
        }
        return true;
    }

    private Optional<Map<ItemKey,Integer>> carried(ActorId actor) {
        var read=this.inventory.snapshot(actor);
        return read.value().filter(s->s.actorId().equals(actor)&&s.detailsComplete()).map(InventorySnapshot::aggregateCounts);
    }

    private boolean hasBill(ItemKey target,int amount,Map<ItemKey,Integer> carried,boolean table) {
        return !(VillagerCraftingRecipes.plan(target,amount,carried,table) instanceof VillagerCraftingRecipes.Gather);
    }
}
