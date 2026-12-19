package ai.epic.villagers.runtime;

import ai.epic.core.api.EpicAiCoreApi;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.inventory.ExactContainerTransfer;
import ai.epic.villagers.runtime.VillagerStoreSaleOrders.Plan;
import ai.epic.villagers.subject.VillagerOwnership;
import ai.epic.villagers.population.VillagerResidentDirectory;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.bukkit.Location;

/**
 * Relates an ongoing store fetch to the village's actual seller, waiting buyer and current
 * needs. The server-thread request desk supplies the capture and ordinary work exclusions.
 * A returning seller walks to the original buyer through Core. The original body alone may
 * receive a chest transfer and only an actual funded, still-acceptable price can open a menu.
 */
final class VillagerStoreMerchantPolicy implements VillagerStoreSaleDispatcher.Policy {
    private final EpicAiCoreApi core;
    private final BooleanSupplier awake;
    private final Supplier<VillagerResidentCapture> capture;
    private final Function<UUID,Optional<Location>> buyers;
    private final VillagerGiftWindows.Parties near;
    private final VillagerStoreStock stock;
    private final VillagerStorehouse storehouse;
    private final VillagerRequestQuotes quotes;
    private final Predicate<VillagerResidentView> workAllowed;
    private final Map<UUID,NavigationRequestId> returning = new HashMap<>();

    VillagerStoreMerchantPolicy(EpicAiCoreApi core, BooleanSupplier awake, Supplier<VillagerResidentCapture> capture,
            Function<UUID,Optional<Location>> buyers, VillagerGiftWindows.Parties near, VillagerStoreStock stock,
            VillagerStorehouse storehouse, VillagerRequestQuotes quotes, Predicate<VillagerResidentView> workAllowed) {
        this.core=core; this.awake=awake; this.capture=capture; this.buyers=buyers; this.near=near; this.stock=stock;
        this.storehouse=storehouse; this.quotes=quotes; this.workAllowed=workAllowed;
    }

    @Override public boolean originalSeller(Plan plan) {
        if (!awake.getAsBoolean()) { return false; }
        var p=plan.intent(); var observed=capture.get();
        var view=observed.byActor(p.actor()).orElse(null);
        if (!observed.complete() || view==null || !view.resident().identityId().equals(p.character())
                || !view.world().getUID().equals(p.world()) || !workAllowed.test(view)) { return false; }
        var body=core.actors().snapshot(p.actor()).value().orElse(null);
        return body!=null && body.bindingAvailable() && VillagerOwnership.owns(body.ownerKey())
            && VillagerResidentDirectory.providerEntityId(body).equals(Optional.of(p.body()))
            && body.position().filter(at -> at.worldId().equals(p.world()) && at.worldKey().equals(p.worldKey())).isPresent();
    }

    @Override public boolean fetchAllowed(Plan plan,int next) {
        var now=capture.get();
        return now.byActor(plan.intent().actor()).filter(view -> stock.withdrawalRefusal(view,now,
            plan.cargo().plan().subList(next,plan.cargo().plan().size())).isEmpty()).isPresent();
    }

    @Override public boolean buyerPresent(Plan plan,VillagerStoreCustomerWait meeting) {
        var view=capture.get().byActor(plan.intent().actor()).orElse(null);
        return view!=null && view.resident().identityId().equals(plan.intent().character())
            && meeting.present(view.position(),buyers.apply(plan.intent().player()),VillagerRequestRunner.PLAYER_LEASH_BLOCKS);
    }

    @Override public boolean atBuyer(Plan plan) {
        var p=plan.intent();
        return near.current(p.actor(),p.character(),p.player()).filter(resident -> resident.matches(p)).isPresent();
    }

    @Override public void approach(Plan plan) {
        if (!originalSeller(plan)) { return; }
        var p=plan.intent(); var player=buyers.apply(p.player()).orElse(null);
        var view=capture.get().byActor(p.actor()).orElse(null);
        if (player==null || view==null || view.position()==null || !view.world().equals(player.getWorld())
                || view.position().distanceSquared(player)<=4.5*4.5) { return; }
        // One owner-selected return leg per original. Failure or departure leaves its
        // original funds reserved until the request expires and returns them to the village.
        if (returning.containsKey(p.offer())) { return; }
        core.navigation().submit(VillagerNavigationRequests.visit(p.actor(),player,NavigationPriority.INTERACTIVE))
            .value().ifPresent(id -> returning.put(p.offer(),id));
    }

    @Override public void release(Plan plan) {
        var leg=returning.remove(plan.intent().offer());
        if (leg!=null) { core.navigation().cancel(VillagerOwnership.PLUGIN_KEY,plan.intent().actor(),leg); }
    }

    @Override public Optional<VillagerMerchantWindows.Judged> rejudge(Plan plan,List<ExactContainerTransfer.Receipt> originals) {
        if (!originalSeller(plan)) { return Optional.empty(); }
        var p=plan.intent();
        var parties=near.current(p.actor(),p.character(),p.player()).filter(current -> current.matches(p));
        if (parties.isEmpty()) { return Optional.empty(); }
        return quotes.fundedStoreQuote(plan,storehouse,originals).value().filter(quote -> quote.acceptable())
            .map(quote -> new VillagerMerchantWindows.Judged(parties.get(),quote,plan.economy()));
    }
}
