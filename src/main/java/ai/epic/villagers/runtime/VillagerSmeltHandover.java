package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ExactActorDelivery;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;
import org.bukkit.Location;

/**
 * Brings only a directed smelter to its original willing recipient. Both original incarnations,
 * current job exclusions, physical range and the remaining wish are checked before a new
 * near-only Core delivery. Original-key receipt reads remain possible without a present party.
 * Its callbacks and route handles belong to the server-thread runtime and expire on close.
 *
 * <p>A delivery not yet submitted whose giver is present while its receiver has been missing from the capture or has
 * wished for none of the product for {@link #UNWANTED_TICKS} ends {@link State#RETAINED}: the giver keeps what it took
 * out, and {@link VillagerCookingRecovery} retires the order with a record, so its furnace and smelter are free again
 * (live 2026-12-03 on the test server: three such orders, one from 2026-11-30, held both of Stonefield's furnaces and Firholt's
 * smelter, and no iron was smelted in either village).</p>
 */
final class VillagerSmeltHandover implements AutoCloseable {
    private static final double HANDOVER_REACH = 4.5D;
    /** How long a receiver must go on not wanting the product before the giver keeps it: five minutes of server ticks. */
    static final long UNWANTED_TICKS = 6000L;

    enum State { WAIT, COMPLETE, REVIEW, RETAINED }
    record Result(State state, Optional<ExactActorDelivery.Receipt> receipt) {
        Result(State state) { this(state,Optional.empty()); }
    }
    private static final class Pending {
        final ExactActorDelivery.Request original;
        boolean reading;
        boolean submitting;
        boolean moving;
        boolean absent;
        boolean conflict;
        long unwantedSince = Long.MIN_VALUE;
        ExactActorDelivery.Receipt result;
        long again;
        Pending(ExactActorDelivery.Request original) { this.original=original; }
    }
    private record Trip(ActorId actor, NavigationRequestId request, Location target) { }
    private final InventoryService inventory;
    private final NavigationService navigation;
    private final Function<ActorId,ApiResult<List<VillagerWish>>> wishes;
    private final BiPredicate<VillagerResidentView,VillagerResidentView> canGive;
    private final Consumer<ActorId> release;
    private final Map<UUID,Pending> pending=new HashMap<>();
    private final Map<UUID,Trip> trips=new HashMap<>();
    private final Map<UUID,Long> rest=new HashMap<>();
    private VillagerResidentCapture capture=VillagerResidentCapture.incomplete(0);
    private Set<String> alarmed=Set.of();
    private Set<ActorId> busy=Set.of();
    private boolean open=true;

    VillagerSmeltHandover(InventoryService inventory,NavigationService navigation,Function<ActorId,ApiResult<List<VillagerWish>>> wishes,
                          BiPredicate<VillagerResidentView,VillagerResidentView> canGive,Consumer<ActorId> release) {
        this.inventory=inventory; this.navigation=navigation; this.wishes=wishes; this.canGive=canGive; this.release=release;
    }
    void context(VillagerResidentCapture capture, Set<String> alarmed, Set<ActorId> busy) {
        this.capture = capture;
        this.alarmed = alarmed;
        this.busy = busy;
    }
    Set<ActorId> active() {
        var result = new HashSet<ActorId>();
        trips.values().forEach(trip -> result.add(trip.actor()));
        pending.values().stream().filter(entry -> entry.moving).forEach(entry -> {
            result.add(entry.original.giver()); result.add(entry.original.receiver());
        });
        return Set.copyOf(result);
    }

    Result advance(VillagerCookingBatch batch,VillagerCookingJournal.Delivery due,long tick) {
        var entry=pending.computeIfAbsent(batch.id(),id -> new Pending(due.request()));
        if (!entry.original.equals(due.request())) { return new Result(State.REVIEW); }
        boolean pendingResult = entry.result == null || entry.result.state() == ExactActorDelivery.State.PENDING;
        if (!entry.conflict && pendingResult && !entry.reading && !entry.absent && tick >= entry.again) {
            read(entry,tick,false);
        }
        if (entry.conflict) { return new Result(State.REVIEW); }
        if (entry.result != null && entry.result.state() != ExactActorDelivery.State.PENDING) {
            return new Result(entry.result.state() == ExactActorDelivery.State.COMPLETED ? State.COMPLETE : State.REVIEW,
                Optional.of(entry.result));
        }
        if (!entry.absent || entry.reading || entry.submitting) { return new Result(State.WAIT); }
        var party = batch.recipient().orElseThrow();
        var giver = capture.byActor(batch.actor()).orElse(null);
        var receiver = capture.byActor(party.actor()).orElse(null);
        boolean changedGiver = giver != null && VillagerCookingBatch.Recipient.of(giver).isPresent() && !batch.matches(giver);
        boolean changedReceiver = receiver != null && VillagerCookingBatch.Recipient.of(receiver).isPresent() && !party.matches(receiver);
        if (changedGiver || changedReceiver) {
            endTrip(batch.id());
            return new Result(State.REVIEW);
        }
        if (giver != null && batch.matches(giver) && (receiver == null || !stillNeeded(batch,party.actor(),due.amount()))) {
            if (entry.unwantedSince == Long.MIN_VALUE) { entry.unwantedSince = tick; }
            if (tick - entry.unwantedSince >= UNWANTED_TICKS) {
                endTrip(batch.id());
                return new Result(State.RETAINED);
            }
        } else {
            entry.unwantedSince = Long.MIN_VALUE;
        }
        if (giver == null || receiver == null || !batch.matches(giver) || !party.matches(receiver)
                || !receiver.villageKey().equals(batch.village()) || !receiver.world().getUID().equals(batch.world())
                || receiver.snapshot().position().filter(p -> p.worldId().equals(batch.world()) && p.worldKey().equals(batch.worldKey())).isEmpty()
                || giver.phase() != VillagerDailyPhase.ACTIVE || receiver.phase() != VillagerDailyPhase.ACTIVE
                || alarmed.contains(batch.village()) || busy.contains(batch.actor()) || busy.contains(party.actor())
                || !canGive.test(giver,receiver) || !stillNeeded(batch,party.actor(),due.amount())) {
            endTrip(batch.id());
            return new Result(State.WAIT);
        }
        var target = receiver.position();
        if (giver.position().distanceSquared(target) > HANDOVER_REACH * HANDOVER_REACH) {
            walk(batch,target,tick);
        } else {
            endTrip(batch.id());
            release.accept(batch.actor());
            release.accept(party.actor());
            entry.absent = false;
            entry.moving = true;
            read(entry,tick,true);
        }
        return new Result(State.WAIT);
    }

    private boolean stillNeeded(VillagerCookingBatch batch, ActorId receiver, int amount) {
        return wishes.apply(receiver).value().orElse(List.of()).stream().anyMatch(wish -> wish.kind() == VillagerWishKind.NEED
            && wish.purpose() == batch.purpose() && wish.accepted().contains(batch.cooked()) && wish.missing() >= amount);
    }

    private void read(Pending entry,long tick,boolean submit) {
        if (submit) { entry.submitting = true; }
        else { entry.reading = true; }
        entry.again = tick + 20;
        try {
            var future=submit ? inventory.submitExactActorDelivery(entry.original)
                : inventory.exactActorDelivery(entry.original.owner(),entry.original.key());
            future.whenComplete((result,failure) -> {
                if (!open) { return; }
                if (submit) { entry.submitting = false; }
                else { entry.reading = false; }
                if (failure != null || result == null || entry.result != null && entry.result.state() != ExactActorDelivery.State.PENDING) {
                    return;
                }
                if (!submit && result.outcome()==ApiOutcome.NOT_FOUND && result.code().equals("exact_actor_delivery_not_found")) {
                    if (entry.result != null) { entry.conflict = true; }
                    else if (!entry.submitting) { entry.absent = true; entry.moving = false; }
                    return;
                }
                if (result.value().isEmpty()) { entry.conflict=result.outcome()==ApiOutcome.CONFLICT; return; }
                var receipt=result.value().orElseThrow();
                if (receipt.original().equals(entry.original)) { entry.result=receipt; entry.moving=receipt.state()==ExactActorDelivery.State.PENDING; }
                else { entry.conflict=true; }
            });
        } catch (RuntimeException unavailable) {
            if (submit) { entry.submitting = false; }
            else { entry.reading = false; }
        }
    }

    private void walk(VillagerCookingBatch batch,Location target,long tick) {
        var trip=trips.get(batch.id());
        if (trip!=null) {
            if (trip.target().distanceSquared(target)>4) { endTrip(batch.id()); }
            else {
                var state=navigation.status(trip.request()).value().map(status -> status.state());
                if (state.isPresent() && switch (state.get()) { case ARRIVED,CANCELLED,FAILED -> false; default -> true; }) { return; }
                endTrip(batch.id());
                rest.put(batch.id(),tick+100);
            }
        }
        if (tick<rest.getOrDefault(batch.id(),0L)) { return; }
        release.accept(batch.actor());
        var result=navigation.submit(VillagerNavigationRequests.visit(batch.actor(),target,NavigationPriority.ROUTINE));
        result.value().ifPresentOrElse(id -> trips.put(batch.id(),new Trip(batch.actor(),id,target.clone())),
            () -> rest.put(batch.id(),tick+200));
    }

    private void endTrip(UUID batch) {
        var trip=trips.remove(batch);
        if (trip!=null) { navigation.cancel(VillagerOwnership.PLUGIN_KEY,trip.actor(),trip.request()); }
    }
    void settled(UUID batch) { endTrip(batch); pending.remove(batch); rest.remove(batch); }
    void preempt(ActorId actor) {
        for (var id:List.copyOf(trips.keySet())) { if (trips.get(id).actor().equals(actor)) { endTrip(id); } }
    }
    @Override public void close() {
        open=false;
        for (var id:List.copyOf(trips.keySet())) { endTrip(id); }
        pending.clear(); rest.clear();
    }
}
