package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorProviderKey;
import ai.epic.core.api.control.*;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import ai.epic.villagers.subject.VillagerOwnership;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.logging.Logger;

/**
 * One native attempt at a time; actual native ownership, never an accepted request, proves taming.
 *
 * <p>A village tames a mount only once it has a built, closed pen for that kind ("Villagers should
 * need logs to build a holding area for the animals first as well that way we avoid the wandered off issue"); pens
 * are read through {@link #pens}. Kinds with no pen, such as donkeys, mules and llamas, are not tamed.</p>
 */
final class VillagerMountTaming {
    private static final long RETRY_TICKS=200;
    private final ControlService control;
    private final InventoryService inventory;
    private final VillagerMountSurvey.Reader targets;
    private final Predicate<String> foodNeed;
    private final Consumer<ActorId> release;
    private final Logger logger;
    private final VillagerMountAttempts store;
    private final java.util.function.Function<ActorId,Optional<Boolean>> interacting;
    private final Map<ActorId,VillagerMountAttempts.Attempt> attempts=new HashMap<>();
    private final Map<ActorId,Long> resting=new HashMap<>();
    private boolean readable;
    private long nextCheck;
    private java.util.function.Function<VillagerResidentView,List<VillagerAnimalPenStore.Plan>> pens=view->List.of();

    /** The village's built, closed pens a tamed mount can be kept in; without one of its kind nothing is tamed. */
    void pens(java.util.function.Function<VillagerResidentView,List<VillagerAnimalPenStore.Plan>> pens) { this.pens=Objects.requireNonNull(pens); }

    VillagerMountTaming(ControlService control,InventoryService inventory,VillagerMountSurvey.Reader targets,
        Predicate<String> foodNeed,Consumer<ActorId> release,Logger logger,VillagerDatabase database,
        java.util.function.Function<ActorId,Optional<Boolean>> interacting) {
        this.control=control;this.inventory=inventory;this.targets=targets;this.foodNeed=foodNeed;this.release=release;this.logger=logger;
        this.store=new VillagerMountAttempts(database);this.interacting=interacting;
        try { this.store.load().forEach(attempt->this.attempts.put(attempt.actor(),attempt));this.readable=true; }
        catch(IOException failure) { logger.warning("Mount attempt evidence unavailable; no boarding: "+failure.getMessage()); }
    }
    Set<ActorId> activeActorIds() { return Set.copyOf(this.attempts.keySet()); }
    private static Optional<UUID> body(final VillagerResidentView view) {
        final var key=view.snapshot().providerKey();
        if(!key.namespace().equals(ActorProviderKey.PAPER_MANNEQUIN_NAMESPACE)) { return Optional.empty(); }
        try { return Optional.of(UUID.fromString(key.value())); }catch(IllegalArgumentException malformed) { return Optional.empty(); }
    }
    private boolean free(VillagerResidentView view,Set<ActorId> busy,Set<String> alarmed) {
        if(!VillagerRolePolicyCatalog.isCropFarmerRole(view.professionId()) || view.phase()!=VillagerDailyPhase.ACTIVE || view.onDuty()
            || view.position()==null || !view.snapshot().bindingAvailable() || busy.contains(view.actorId()) || alarmed.contains(view.villageKey())
            || Math.abs(view.position().getY()-view.villageCenter().getY())>ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB
            || this.foodNeed.test(view.villageKey()) || body(view).isEmpty()) { return false; }
        return this.inventory.snapshot(view.actorId()).value().map(stock->VillagerNeedsPolicy.FOODS.stream()
            .mapToInt(item->stock.aggregateCounts().getOrDefault(item,0)).sum()>=VillagerNeedsPolicy.FOOD_NEEDED).orElse(false);
    }

    void tick(long tick,VillagerResidentCapture capture,boolean enabled,Set<ActorId> busy,Set<String> alarmed,boolean allowNew) {
        for(var entry:List.copyOf(this.attempts.entrySet())) {
            final var view=capture.byActor(entry.getKey()).orElse(null);var attempt=entry.getValue();
            if(!enabled || !capture.complete() || view==null || !view.resident().identityId().equals(attempt.identity())
                || !body(view).equals(Optional.of(attempt.body())) || !this.free(view,busy,alarmed)) { attempt=attempt.stop();this.save(attempt); }
            this.follow(entry.getKey(),attempt,view,tick);
        }
        if(!enabled || !this.readable || !allowNew || !capture.complete() || tick<this.nextCheck) { return; }
        this.nextCheck=tick+100;
        int considered=0;
        for(var view:capture.residents()) {
            if(this.attempts.containsKey(view.actorId()) || tick<this.resting.getOrDefault(view.actorId(),Long.MIN_VALUE)
                || !this.free(view,busy,alarmed)) { continue; }
            if(++considered>VillagerHerdWorkCoordinator.MAX_CANDIDATES_PER_PASS) { break; }
            final Set<UUID> reserved=this.attempts.values().stream().map(VillagerMountAttempts.Attempt::target).collect(java.util.stream.Collectors.toSet());
            final Set<UUID> villagers=capture.residents().stream().filter(other->other.villageKey().equals(view.villageKey())).flatMap(other->body(other).stream()).collect(java.util.stream.Collectors.toSet());
            final var observed=this.targets.candidates(view).stream().map(target->this.control.horseSnapshot(target).value()).flatMap(Optional::stream).toList();
            for(var current:observed) {
                final UUID target=current.target();
                if(reserved.contains(target)) { continue; }
                if(observed.stream().filter(horse->horse.typeKey().equals(current.typeKey()) && horse.tamed() && horse.owner().filter(villagers::contains).isPresent()).count()>=2) { continue; }
                final var horse=this.control.horseSnapshot(target).value();
                if(horse.isEmpty() || !VillagerMountSurvey.unownedAdult(view,horse.orElseThrow())) { continue; }
                final String kind=horse.orElseThrow().typeKey();
                if(this.pens.apply(view).stream().noneMatch(pen->pen.animal().equals(kind) && pen.village().equals(view.villageKey()))) { continue; }
                final var leash=this.control.leashSnapshot(target).value();
                if(leash.isEmpty() || leash.orElseThrow().state()!=EntityLeashSnapshot.State.UNLEASHED) { continue; }
                if(!this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY,view.actorId(),Optional.empty()).succeeded()) { break; }
                if(!this.targets.candidates(view).contains(target)) { continue; }
                final var intent=new VillagerMountAttempts.Attempt(view.actorId(),view.resident().identityId(),view.world().getUID(),target,body(view).orElseThrow(),Optional.empty(),false,false);
                if(!this.save(intent)) { return; }
                this.release.accept(view.actorId());
                this.resting.put(view.actorId(),tick+RETRY_TICKS);
                try {
                    final var request=this.control.submitEntityInteraction(new EntityInteractionRequest(VillagerOwnership.PLUGIN_KEY,view.actorId(),EntityAction.TAME_MOUNT,Optional.of(target)));
                    if(request.value().isPresent()) { this.save(intent.request(request.value().orElseThrow(),false)); }
                    else { this.clear(view.actorId(),tick); }
                }catch(RuntimeException lostReply) { this.logger.warning("Native mount submit reply lost; original saved target is observed, never remounted: "+target); }
                return; // bounded: one physical admission per pass, no guessed success or remount.
            }
            this.resting.put(view.actorId(),tick+VillagerHerdWorkCoordinator.IDLE_RETRY_TICKS);
        }
    }

    private void follow(ActorId actor,VillagerMountAttempts.Attempt attempt,VillagerResidentView view,long tick) {
        final var status=attempt.request().flatMap(request->attempt.stopping() && !attempt.dismounting() ? this.control.cancelEntityInteraction(VillagerOwnership.PLUGIN_KEY,request).value()
            : this.control.status(request).value());
        if(status.isPresent() && (status.orElseThrow().state()==ControlState.EXECUTING || status.orElseThrow().state()==ControlState.QUEUED)) { return; }
        if(status.isEmpty() && !this.interacting.apply(actor).equals(Optional.of(false))) { return; }
        final var horse=this.control.horseSnapshot(attempt.target()).value();
        final boolean sameBody=view!=null && view.resident().identityId().equals(attempt.identity()) && body(view).equals(Optional.of(attempt.body()))
            && view.world().getUID().equals(attempt.world());
        if(horse.isPresent() && horse.orElseThrow().riders().contains(attempt.body())) {
            if(!sameBody) { return; } // Never direct a replacement body to clean an old body's ownership.
            if(attempt.dismounting() && status.isPresent()) { return; } // A known refused dismount is not clean success.
            if(!this.save(attempt.beforeDismount())) { return; }
            final var dismount=this.control.submitEntityInteraction(new EntityInteractionRequest(VillagerOwnership.PLUGIN_KEY,actor,EntityAction.DISMOUNT,Optional.empty()));
            if(dismount.value().isPresent()) { this.save(attempt.request(dismount.value().orElseThrow(),true)); }
            return;
        }
        if(horse.isEmpty() && status.isEmpty()) { return; } // Unknown request/physical state cannot free a possibly mounted body.
        final boolean owned=sameBody && horse.filter(actual->actual.position().worldId().equals(attempt.world()) && actual.tamed() && actual.owner().equals(Optional.of(attempt.body()))).isPresent();
        this.logger.info("Mount attempt identity="+attempt.identity()+" target="+attempt.target()+" actual_same_body_owner="+owned
            +" status="+status.map(actual->actual.state()+":"+actual.detailCode()).orElse("unavailable")+"; no custody transfer or route inferred.");
        this.clear(actor,tick);
    }
    boolean preempt(ActorId actor,long tick) {
        final var attempt=this.attempts.get(actor);
        if(attempt!=null) {
            this.save(attempt.stop());
            if(!attempt.dismounting()) { attempt.request().ifPresent(request->this.control.cancelEntityInteraction(VillagerOwnership.PLUGIN_KEY,request)); }
        }
        return attempt!=null;
    }
    void stop() { this.attempts.forEach((actor,attempt)->this.preempt(actor,0)); }
    private boolean save(VillagerMountAttempts.Attempt attempt) {
        if(attempt.equals(this.attempts.get(attempt.actor()))) { return true; }
        try { this.store.save(attempt);this.attempts.put(attempt.actor(),attempt);return true; }
        catch(IOException failure) { this.logger.warning("Mount attempt state not saved; no new boarding/dismount: "+failure.getMessage());return false; }
    }
    private void clear(ActorId actor,long tick) {
        try { this.store.clear(actor);this.attempts.remove(actor);this.resting.put(actor,tick+RETRY_TICKS); }
        catch(IOException failure) { this.logger.warning("Mount attempt completion not saved; original remains reserved: "+failure.getMessage()); }
    }
}
