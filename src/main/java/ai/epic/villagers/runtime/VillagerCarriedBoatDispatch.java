package ai.epic.villagers.runtime;

import ai.epic.core.api.*;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.*;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.population.VillagerResidentDirectory;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.*;
import java.util.*;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** One real GO_TO producer; no replay/resume claim for Core's memory-only navigation-key table. */
final class VillagerCarriedBoatDispatch {
    private final VillagerCarriedBoatTasks tasks;
    private final VillagerBoatTravel boats;
    private final NavigationService navigation;
    private final Supplier<Instant> clock;
    private final Predicate<UUID> live;
    private final Set<UUID> currentSession=new HashSet<>();
    private final Set<UUID> retryable=new HashSet<>();
    VillagerCarriedBoatDispatch(VillagerCarriedBoatTasks tasks,VillagerBoatTravel boats,NavigationService navigation,
        Supplier<Instant> clock,Predicate<UUID> live) {
        this.tasks=tasks;this.boats=boats;this.navigation=navigation;this.clock=clock;this.live=live;
    }
    ApiResult<NavigationRequestId> submit(VillagerRequestId owner,VillagerResidentView view,NavigationRequest request,long ticksLeft) {
        var old=this.tasks.get(owner.value());
        if(old.isEmpty()) {
            // Unrelated ordinary walking/loaded boats remain available when material use is unsafe.
            if(this.tasks.blocked(view.resident().identityId(),owner.value())||!this.boats.materials(view)) {
                return this.navigation.submit(request);
            }
            var body=VillagerResidentDirectory.providerEntityId(view.snapshot());
            if(body.isEmpty()||!request.target().worldId().equals(view.world().getUID())){return failure("carried_body_world_unavailable");}
            if(ticksLeft<=0){return failure("carried_task_expired");}
            final Instant expiry;
            try{expiry=this.clock.get().plusMillis(Math.multiplyExact(ticksLeft,50));}catch(RuntimeException invalid){return failure("carried_task_expiry_invalid");}
            var prepared=this.tasks.prepare(owner.value(),view.resident().identityId(),
                body.orElseThrow(),request,expiry);
            if(prepared.isEmpty()){return failure("carried_intent_write_unavailable");}
            old=Optional.of(prepared.orElseThrow().task());
            if(prepared.orElseThrow().fresh()){this.currentSession.add(owner.value());this.retryable.add(owner.value());}
        }
        var task=old.orElseThrow();
        if(!task.identity().equals(view.resident().identityId())||!task.body().equals(VillagerResidentDirectory.providerEntityId(view.snapshot()).orElse(null))
            ||!task.request().equals(request.withSubmissionKey(task.request().submissionKey().orElseThrow()))) {
            review(task);return failure("carried_intent_conflict");
        }
        if(task.state()==VillagerCarriedBoatTasks.State.CLOSED) {
            return task.root().map(ApiResult::success).orElseGet(()->failure("carried_task_closed"));
        }
        if(task.state()==VillagerCarriedBoatTasks.State.REVIEW_REQUIRED){return failure("carried_navigation_recovery_review");}
        if(!this.currentSession.contains(task.owner())){review(task);return failure("carried_navigation_recovery_review");}
        if(task.root().isPresent()){return ApiResult.accepted(task.root().orElseThrow());}
        if(!this.retryable.remove(task.owner())){review(task);return failure("carried_navigation_reply_unknown");}
        if(!task.permission().expiresAt().isAfter(this.clock.get())){review(task);return failure("carried_task_expired");}
        if(!this.boats.allowCarried(task.owner(),view,task.permission())) {
            if(this.tasks.state(task.owner(),VillagerCarriedBoatTasks.State.REFUSED,Optional.empty())){this.retryable.add(task.owner());}
            return ApiResult.failure(ApiOutcome.CONFLICT,"carried_permission_unavailable","No navigation/material submission occurred; original intent retained.");
        }
        final ApiResult<NavigationRequestId> result;
        try{result=this.navigation.submit(task.request());}
        catch(RuntimeException unknown){review(task);return failure("carried_navigation_reply_unknown");}
        if(result.value().isPresent()) {
            var root=result.value().orElseThrow();
            if(!this.tasks.state(task.owner(),VillagerCarriedBoatTasks.State.SUBMITTED,Optional.of(root))) {
                this.boats.endCarried(task.owner(),view.actorId());
                try{this.navigation.cancel(VillagerOwnership.PLUGIN_KEY,view.actorId(),root);}catch(RuntimeException unknown){/* exact root only; never resubmit */}
                review(task);return failure("carried_root_write_unavailable");
            }
            return result;
        }
        // This is a known first invocation or a retry of a proven pre-admission refusal, never a recovered key.
        this.boats.endCarried(task.owner(),view.actorId());
        if(this.tasks.state(task.owner(),VillagerCarriedBoatTasks.State.REFUSED,Optional.empty())){this.retryable.add(task.owner());}
        return result;
    }

    /** Cancellation/finish never infers goods returned; exact native terminal evidence alone may close intent. */
    void end(VillagerRequestId owner) {
        this.tasks.get(owner.value()).ifPresent(task->{
            this.boats.endCarried(task.owner(),task.request().actorId());
            if(task.state()==VillagerCarriedBoatTasks.State.REFUSED&&task.root().isEmpty()) {
                this.tasks.state(task.owner(),VillagerCarriedBoatTasks.State.CLOSED,Optional.empty());
            }else {settle(task);}
            this.currentSession.remove(task.owner());this.retryable.remove(task.owner());
        });
    }
    void recover() {
        if(!this.tasks.readable()){return;}
        for(var task:this.tasks.all()) {
            if(task.state()==VillagerCarriedBoatTasks.State.CLOSED||task.state()==VillagerCarriedBoatTasks.State.REFUSED){continue;}
            if(!this.live.test(task.owner())) {
                this.boats.endCarried(task.owner(),task.request().actorId());
                if(task.root().isPresent()&&task.state()!=VillagerCarriedBoatTasks.State.REVIEW_REQUIRED) {
                    try{this.navigation.cancel(VillagerOwnership.PLUGIN_KEY,task.request().actorId(),task.root().orElseThrow());}
                    catch(RuntimeException unavailable){/* retain review; no replacement root */}
                }
                settle(task);
            }
        }
    }
    private void settle(VillagerCarriedBoatTasks.Task task) {
        if(task.state()==VillagerCarriedBoatTasks.State.CLOSED){return;}
        if(task.root().isEmpty()){review(task);return;}
        try {
            var status=this.navigation.status(task.root().orElseThrow());
            if(status.value().isEmpty()){review(task);return;}
            var root=status.value().orElseThrow();
            if(!root.actorId().equals(task.request().actorId())||!root.requestId().equals(task.root().orElseThrow())
                ||!root.target().equals(task.request().target())||root.failure().filter(f->f==NavigationFailureReason.REVIEW_REQUIRED).isPresent()
                ||!Set.of(NavigationState.ARRIVED,NavigationState.CANCELLED,NavigationState.FAILED).contains(root.state())){review(task);return;}
            var trip=this.navigation.vehicleTrip(task.request().actorId());
            if(trip.value().isEmpty()&&trip.outcome()!=ApiOutcome.NOT_FOUND){review(task);return;}
            if(trip.value().filter(t->t.requestId().equals(task.root().orElseThrow())).isPresent()) {
                var active=trip.value().orElseThrow();
                if(!active.riderBodyId().equals(task.body())||!Set.of(VehicleTripPhase.COMPLETED,VehicleTripPhase.CANCELLED,VehicleTripPhase.FAILED).contains(active.phase())){review(task);return;}
            }
            this.tasks.state(task.owner(),VillagerCarriedBoatTasks.State.CLOSED,task.root());
        }catch(RuntimeException uncertain){review(task);}
    }
    private void review(VillagerCarriedBoatTasks.Task task) {
        this.boats.endCarried(task.owner(),task.request().actorId());
        this.retryable.remove(task.owner());
        if(task.state()!=VillagerCarriedBoatTasks.State.REVIEW_REQUIRED){this.tasks.state(task.owner(),VillagerCarriedBoatTasks.State.REVIEW_REQUIRED,task.root());}
    }
    String report(VillagerResidentView view) {
        if(!this.tasks.readable()){return "Carried GO_TO intents=UNKNOWN; material permission disabled.";}
        var pending=this.tasks.all().stream().filter(t->t.identity().equals(view.resident().identityId())&&t.state()!=VillagerCarriedBoatTasks.State.CLOSED).toList();
        return "Carried GO_TO intents="+pending.size()+pending.stream().limit(1).map(t->" owner="+t.owner()+" state="+t.state()+" root="+t.root()+" expiry="+t.permission().expiresAt()).findFirst().orElse("")
            +"; no return item/resume inferred.";
    }
    private static <T> ApiResult<T> failure(String code){return ApiResult.failure(ApiOutcome.UNAVAILABLE,code,"Original carried navigation intent retained; no retry/refund inferred.");}
}
