package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.SubmissionKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ExactContainerTransfer;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.PlayerMerchantWindow;
import ai.epic.core.api.trade.TradeService;
import ai.epic.villagers.runtime.VillagerStoreSaleOrders.*;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Executes original village-stock orders on the server thread. Villagers plans and reserves;
 * Core alone moves the physical chest goods, installs the recipe, charges its actual result
 * and handles the player's excess. A stopped original goes back to its sources. Cold orders
 * can only observe a previously requested result or recover village goods. They never reopen
 * the buyer's window. A failed or ambiguous receipt keeps the affected reserve for review.
 * A reviewed order for which Core holds no result take returns its goods once its offer has expired.
 */
final class VillagerStoreSaleDispatcher implements AutoCloseable {
    interface Policy {
        boolean originalSeller(Plan plan);
        boolean fetchAllowed(Plan plan, int next);
        boolean buyerPresent(Plan plan, VillagerStoreCustomerWait meeting);
        boolean atBuyer(Plan plan);
        void approach(Plan plan);
        void release(Plan plan);
        Optional<VillagerMerchantWindows.Judged> rejudge(Plan plan, List<ExactContainerTransfer.Receipt> originals);
    }

    private static final class Work {
        Order order;
        final CompletableFuture<ApiResult<UUID>> invitation;
        final VillagerStoreCustomerWait meeting = new VillagerStoreCustomerWait();
        boolean nativePending;
        long nextReceiptRead;
        long nextWarning;
        boolean reviewExplained;
        PlayerMerchantWindow.Receipt sale;
        Work(Order order, CompletableFuture<ApiResult<UUID>> invitation) {
            this.order=order; this.invitation=invitation;
        }
        Plan plan() { return order.original(); }
    }

    private final Map<UUID,Work> orders = new LinkedHashMap<>();
    private final VillagerStoreSaleOrders journal;
    private final VillagerStoreSaleTransfers moves;
    private final VillagerPlayerItemAuthority authority;
    private final VillagerMerchantWindows merchant;
    private final TradeService trades;
    private final Supplier<Instant> clock;
    private final Policy policy;
    private final Logger logger;
    private Consumer<UUID> changed = ignored -> {};
    private boolean active=true;
    private long nextPass;

    VillagerStoreSaleDispatcher(VillagerStoreSaleOrders journal,InventoryService inventory,TradeService trades,
            VillagerPlayerItemAuthority authority,VillagerMerchantWindows merchant,Policy policy,
            Supplier<Instant> clock,Logger logger) throws IOException {
        this.journal=journal; this.moves=new VillagerStoreSaleTransfers(inventory); this.trades=trades;
        this.authority=authority; this.merchant=merchant; this.policy=policy; this.clock=clock; this.logger=logger;
        for (var order:journal.active()) { orders.put(order.original().intent().offer(),new Work(order,null)); }
        if (!orders.isEmpty()) {
            logger.info("Village store orders restored: "+orders.values().stream().map(work -> work.plan().intent().offer()+"="+work.order.phase())
                .collect(java.util.stream.Collectors.joining(", ")));
        }
    }

    void changes(Consumer<UUID> listener) { changed=Objects.requireNonNull(listener); }

    Set<UUID> identities() { return orders.values().stream().map(work -> work.plan().intent().character()).collect(java.util.stream.Collectors.toUnmodifiableSet()); }

    boolean available(UUID character, UUID player) {
        return active && orders.values().stream().noneMatch(work -> work.plan().intent().character().equals(character) || (work.plan().intent().player().equals(player) && (work.order.phase()==Phase.FETCHING || work.order.phase()==Phase.OPENING)));
    }

    Set<ActorId> working() {
        var actors=new HashSet<ActorId>();
        for (var work:orders.values()) {
            if (work.order.phase()!=Phase.REVIEW && policy.originalSeller(work.plan())) { actors.add(work.plan().intent().actor()); }
        }
        return Set.copyOf(actors);
    }

    /** The bounded affected lots stay unavailable while their native disposition is unknown. */
    Map<ItemKey,Integer> reserved(UUID character) {
        var amounts=new HashMap<ItemKey,Integer>();
        for (var work:orders.values()) {
            if (!work.plan().intent().character().equals(character)) { continue; }
            var offer=work.plan().cargo().offer();
            if (work.order.take().isEmpty()) { amounts.merge(offer.output().item(),offer.output().amount(),Math::addExact); }
            if (work.order.phase()==Phase.OPENING || work.order.phase()==Phase.SOLD || work.order.phase()==Phase.REVIEW) {
                offer.costs().forEach(cost -> amounts.merge(cost.item(),cost.amount(),Math::addExact));
            }
        }
        return Map.copyOf(amounts);
    }

    CompletionStage<ApiResult<UUID>> start(Plan plan) throws IOException {
        if (!available(plan.intent().character(), plan.intent().player()) || !authority.mayStartStore(plan.intent().character(), plan.intent().player())
                || !clock.get().isBefore(plan.intent().expiresAt())
                || !authority.prepare(plan.intent())) { return CompletableFuture.completedFuture(unavailable()); }
        if (!journal.prepare(plan)) { authority.abandonUnconsumed(plan.intent().offer()); return CompletableFuture.completedFuture(unavailable()); }
        var pending=new CompletableFuture<ApiResult<UUID>>();
        var work=new Work(new Order(plan,Phase.FETCHING,Optional.empty()),pending);
        orders.put(plan.intent().offer(),work);
        policy.buyerPresent(plan,work.meeting);
        changed.accept(plan.intent().character());
        return pending.minimalCompletionStage();
    }

    void tick(long tick) {
        if (!active || tick < nextPass) { return; }
        nextPass = tick + 10;
        for (var work:List.copyOf(orders.values())) {
            if (work.nativePending) { continue; }
            if (work.order.phase()==Phase.REVIEW) { reexamine(work,tick); continue; }
            try { advance(work,tick); }
            catch (IOException | RuntimeException uncertain) {
                if (tick >= work.nextWarning) {
                    work.nextWarning = tick + 1200;
                    logger.warning("Store order "+work.plan().intent().offer()+" waits for original evidence: "+uncertain.getMessage());
                }
            }
        }
    }

    private void advance(Work work,long tick) throws IOException {
        var plan=work.plan();
        var phase=work.order.phase();
        if (phase==Phase.FETCHING && (work.invitation==null || !clock.get().isBefore(plan.intent().expiresAt())
                || !policy.buyerPresent(plan,work.meeting))) {
            transition(work,Phase.RETURNING,Optional.empty());
            return;
        }
        if (phase==Phase.OPENING) { inspectSale(work,tick); return; }
        if (phase==Phase.SOLD && work.sale==null) { inspectSale(work,tick); return; }
        var confirmed=new ArrayList<ExactContainerTransfer.Receipt>();
        var cargo=plan.cargo();
        for (int i=0;i<cargo.plan().size();i++) {
            final int index=i;
            var result=moves.read(cargo.withdraw(i),plan.intent().body(),tick,() -> phase==Phase.FETCHING
                && policy.originalSeller(plan) && policy.fetchAllowed(plan,index));
            switch (result.state()) {
                case LOOKING, PENDING -> { return; }
                case REVIEW -> { transition(work,Phase.REVIEW,work.order.take()); return; }
                case REFUSED, ABSENT -> {
                    if (phase==Phase.FETCHING) { transition(work,Phase.RETURNING,Optional.empty()); return; }
                    if (phase==Phase.SOLD) { transition(work,Phase.REVIEW,work.order.take()); return; }
                    continue;
                }
                case COMPLETE -> { }
            }
            var receipt=result.confirmed().orElseThrow();
            if (phase==Phase.RETURNING) {
                for (var due:cargo.unsold(i,receipt)) { if (!deposit(work,due,tick)) { return; } }
            } else {
                confirmed.add(receipt);
                int moved=receipt.sources().stream().mapToInt(ExactContainerTransfer.Source::moved).sum();
                if (moved!=receipt.original().amount() && phase==Phase.FETCHING) {
                    transition(work,Phase.RETURNING,Optional.empty()); return;
                }
            }
        }
        if (phase==Phase.RETURNING) { transition(work,Phase.DONE,work.order.take()); return; }
        if (phase==Phase.SOLD) {
            for (var due:cargo.proceeds(work.order.take().orElseThrow(),confirmed,work.sale)) {
                if (!deposit(work,due,tick)) { return; }
            }
            transition(work,Phase.DONE,work.order.take());
            return;
        }
        var component=cargo.resultComponent(confirmed);
        if (component.isEmpty() || !policy.originalSeller(plan)) { transition(work,Phase.RETURNING,Optional.empty()); return; }
        if (!policy.atBuyer(plan)) { policy.approach(plan); return; }
        if (policy.rejudge(plan,confirmed).isEmpty()) { transition(work,Phase.RETURNING,Optional.empty()); return; }
        transition(work,Phase.OPENING,Optional.empty());
        work.nativePending=true;
        try {
            merchant.openStore(plan,component.orElseThrow(),() -> policy.rejudge(plan,confirmed)).whenComplete((opened,error) -> {
                if (!active) { return; }
                work.nativePending=false;
                // A lost callback is not proof that the original native menu never existed.
                work.invitation.complete(error==null && opened!=null ? opened : unavailable());
            });
        } catch (IOException | RuntimeException uncertain) {
            work.nativePending=false;
            work.invitation.complete(unavailable());
            throw uncertain;
        }
    }

    private boolean deposit(Work work,ExactContainerTransfer.Request original,long tick) throws IOException {
        var due=original;
        // Every partial receipt proves an exact remainder and strictly reduces it.
        for (int i=0;i<original.amount();i++) {
            var read=moves.read(due,work.plan().intent().body(),tick,() -> policy.originalSeller(work.plan()));
            switch (read.state()) {
                case ABSENT, LOOKING, PENDING -> { return false; }
                case REFUSED, REVIEW -> { transition(work,Phase.REVIEW,work.order.take()); return false; }
                case COMPLETE -> { }
            }
            var receipt=read.confirmed().orElseThrow();
            int moved=receipt.sources().stream().mapToInt(ExactContainerTransfer.Source::moved).sum();
            int left=due.amount()-moved;
            if (left==0) { return true; }
            due=new ExactContainerTransfer.Request(due.owner(),
                new SubmissionKey("store/"+work.plan().intent().offer()+"/remainder/"+receipt.operation().value()),
                due.actor(),due.container(),due.direction(),due.item(),left,due.componentSha256(),due.slot());
        }
        throw new IOException("Store deposit did not reduce its original remainder.");
    }

    private void inspectSale(Work work,long tick) {
        if (tick<work.nextReceiptRead) { return; }
        var plan=work.plan();
        var session=plan.intent().offer();
        work.nextReceiptRead=tick+20;
        work.nativePending=true;
        try {
            trades.merchantReceipt(VillagerOwnership.PLUGIN_KEY,session).whenComplete((result,error) -> {
                if (!active) { return; }
                work.nativePending=false;
                if (error!=null || result==null) { return; }
                try {
                    if (result.value().isEmpty()) {
                        if (result.outcome()==ApiOutcome.NOT_FOUND && "merchant_not_found".equals(result.code()) && work.order.phase()==Phase.OPENING
                                && !clock.get().isBefore(plan.intent().expiresAt()) && authority.abandonUnconsumed(session)) {
                            transition(work,Phase.RETURNING,Optional.empty());
                        }
                        return;
                    }
                    var sale=result.value().orElseThrow();
                    if (sale.state()==PlayerMerchantWindow.State.REVIEW || !plan.cargo().offer().equals(sale.offer())) { transition(work,Phase.REVIEW,work.order.take()); return; }
                    if (sale.state()==PlayerMerchantWindow.State.CLOSED && work.order.phase()==Phase.OPENING
                            && untouched(session)) { transition(work,Phase.RETURNING,Optional.empty()); return; }
                    if (sale.state()!=PlayerMerchantWindow.State.SETTLED) { return; }
                    var evidence=authority.get(session).flatMap(VillagerPlayerItemAuthority.Entry::evidence);
                    var take=sale.operation();
                    if (take.isEmpty() || evidence.filter(act -> act.act()==VillagerPlayerItemAuthority.Act.MERCHANT_RESULT
                            && act.player().equals(plan.intent().player()) && act.event().equals(take.orElseThrow())).isEmpty()
                            || work.order.take().filter(id -> !take.equals(Optional.of(id))).isPresent()) {
                        transition(work,Phase.REVIEW,work.order.take()); return;
                    }
                    if (work.order.phase()==Phase.OPENING) { transition(work,Phase.SOLD,take); }
                    work.sale=sale;
                } catch (IOException failure) { logger.warning("Cannot retain original store result "+session+": "+failure.getMessage()); }
            });
        } catch (RuntimeException unavailable) { work.nativePending=false; }
    }

    /**
     * Lets an order leave review when Core holds no result take for it. A review reached because
     * the native window could not be read, or was never installed, has moved nothing to the buyer:
     * once the offer has expired, its authority was never used and Core's receipt names no take,
     * the goods the seller fetched go back by the ordinary returning path, which reads every
     * physical receipt again and returns to review if one is uncertain. An order with a take stays.
     * Like every order here it is examined only while the host ticks requests, which needs a player
     * online. The first reason an order stays is logged once for each run.
     */
    private void reexamine(Work work,long tick) {
        var plan=work.plan();
        var session=plan.intent().offer();
        if (work.order.take().isPresent() || tick<work.nextReceiptRead || clock.get().isBefore(plan.intent().expiresAt())) { return; }
        work.nextReceiptRead=tick+200;
        work.nativePending=true;
        try {
            trades.merchantReceipt(VillagerOwnership.PLUGIN_KEY,session).whenComplete((result,error) -> {
                if (!active) { return; }
                work.nativePending=false;
                if (error!=null || result==null) {
                    if (!work.reviewExplained) {
                        work.reviewExplained=true;
                        logger.warning("Reviewed store order "+session+" got no native receipt: "+error);
                    }
                    return;
                }
                if (work.order.phase()!=Phase.REVIEW) { return; }
                boolean absent=result.value().isEmpty() && result.outcome()==ApiOutcome.NOT_FOUND && "merchant_not_found".equals(result.code());
                boolean noTake=result.value().filter(sale -> sale.operation().isEmpty() && sale.state()!=PlayerMerchantWindow.State.PROCESSING
                    && sale.state()!=PlayerMerchantWindow.State.SETTLED && plan.cargo().offer().equals(sale.offer())).isPresent();
                if (!absent && !noTake || !untouched(session) || !authority.abandonUnconsumed(session)) {
                    if (!work.reviewExplained) {
                        work.reviewExplained=true;
                        logger.info("Village store order "+session+" stays in review: receipt="+result.outcome()+"/"+result.code()
                            +" state="+result.value().map(sale -> sale.state().name()).orElse("none")
                            +" take="+result.value().map(sale -> sale.operation().isPresent()).orElse(false)
                            +" sameOffer="+result.value().map(sale -> plan.cargo().offer().equals(sale.offer())).orElse(false)
                            +" untouched="+untouched(session));
                    }
                    return;
                }
                try {
                    transition(work,Phase.RETURNING,Optional.empty());
                    logger.info("Village store order "+session+" leaves review with no result take; its goods go back.");
                } catch (IOException | RuntimeException failure) { logger.warning("Cannot release reviewed store order "+session+": "+failure); }
            });
        } catch (RuntimeException unavailable) {
            work.nativePending=false;
            if (!work.reviewExplained) {
                work.reviewExplained=true;
                logger.warning("Reviewed store order "+session+" cannot read its native receipt: "+unavailable);
            }
        }
    }

    private boolean untouched(UUID session) {
        return authority.get(session).filter(entry -> entry.evidence().isEmpty() &&
            (entry.state()==VillagerPlayerItemAuthority.State.OPEN || entry.state()==VillagerPlayerItemAuthority.State.EXPIRED)).isPresent();
    }

    private void transition(Work work,Phase next,Optional<UUID> take) throws IOException {
        work.order=journal.advance(work.order,next,take);
        var intent=work.plan().intent();
        if (next==Phase.RETURNING || next==Phase.REVIEW || next==Phase.DONE) {
            policy.release(work.plan());
            if (work.invitation!=null) { work.invitation.complete(unavailable()); }
        }
        if (next==Phase.DONE) {
            if (take.isEmpty()) { authority.abandonUnconsumed(intent.offer()); }
            orders.remove(intent.offer()); moves.release(intent.offer());
        }
        if (next==Phase.REVIEW) { logger.warning("Village store order "+intent.offer()+" requires its original physical receipt."); }
        changed.accept(intent.character());
    }

    private static ApiResult<UUID> unavailable() {
        return ApiResult.failure(ApiOutcome.UNAVAILABLE,"store_merchant_unavailable","The original village store window is unavailable.");
    }

    @Override public void close() {
        active=false; moves.close();
        for (var work:orders.values()) {
            policy.release(work.plan());
            if (work.invitation!=null) { work.invitation.complete(unavailable()); }
        }
    }
}
