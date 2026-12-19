package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.world.*;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.population.VillagerResidentDirectory;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Instant;
import java.util.*;
import java.util.function.Predicate;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Admits real per-seed native work after exact felling confirmation and fresh area/growth policy.
 * The ordinary forester reads plant cells under this same initial decision. Selecting a held
 * seed may run callbacks, so the immediate pre-dispatch policy and native-body checks stay fresh.
 * A durable denial permanently closes that original planting bill. Its pending native steps are
 * still drained and their actual receipts recorded, including after a restart. A phased clear
 * observation is usable only for an original with no steps and a current owner or seed refusal.
 * Any possible admission goes through the full current decision, including the cell read.
 */
final class VillagerTreeReplanting {
    /** Must verify the actual typed felling receipt against this whole original intent/id; never opaque bytes or task state. */
    @FunctionalInterface interface Confirmation {boolean confirmed(VillagerTreeFellingIntent original,UUID exactCoreId);}
    record Cells(UUID world,String worldKey,Map<BlockCoordinate,BlockKeyFact> facts) {
        Cells {facts=Map.copyOf(facts);}
        Optional<String> live(VillagerTreeFellingIntent intent,BlockCoordinate at) {
            var fact=facts.get(at);return world.equals(intent.topology().world())&&worldKey.equals(intent.topology().worldKey())
                &&fact!=null&&fact.cell().equals(at)&&fact.source()==GroundReadSource.LIVE?fact.blockKey():Optional.empty();
        }
    }
    record Progress(String code,boolean driving,int confirmedPlantReceipts){ }
    record Admission(boolean complete,Set<ActorId> hungerEdge,Set<String> alarmed) {
        Admission {hungerEdge=Set.copyOf(hungerEdge);alarmed=Set.copyOf(alarmed);}
    }
    private final VillagerTreeFellingTasks parents;
    private final VillagerTreeReplantSteps steps;
    private final WorldActionService actions;
    private final InventoryService usable;
    private final Confirmation felling;
    private final Predicate<VillagerResidentView> ownerAllows;
    private final Supplier<Instant> clock;
    private final Function<ActorId,ApiResult<ActorSnapshot>> snapshots;
    private final Function<VillagerTreeFellingIntent,VillagerTreeReplantPolicy.Decision> replantScope;
    private boolean driving;
    VillagerTreeReplanting(VillagerTreeFellingTasks parents,VillagerTreeReplantSteps steps,WorldActionService actions,InventoryService usable,
        Confirmation felling,Predicate<VillagerResidentView> ownerAllows,Supplier<Instant> clock,Function<ActorId,ApiResult<ActorSnapshot>> snapshots,
        Function<VillagerTreeFellingIntent,VillagerTreeReplantPolicy.Decision> replantScope) {
        this.parents=parents;this.steps=steps;this.actions=actions;this.usable=usable;this.felling=felling;this.ownerAllows=ownerAllows;this.clock=clock;
        this.snapshots=snapshots;
        this.replantScope=Objects.requireNonNull(replantScope);
    }
    Progress tick(UUID task,VillagerResidentView view,Cells cells,Admission admission) {
        return tick(task, view, () -> cells, admission);
    }
    Progress tick(UUID task,VillagerResidentView view,Supplier<Cells> readCells,Admission admission) {
        return tick(task, view, readCells, admission, null);
    }
    Progress tick(UUID task,VillagerResidentView view,Supplier<Cells> readCells,Admission admission,
                  VillagerTreeReplantPolicy.Decision prepared) {
        this.driving=false;this.steps.retryMetadataOnly();
        var parent=this.parents.get(task);if(parent.isEmpty()||!this.steps.readable()){poll(task,true);return report(task,"replant_journal_unavailable");}
        if (this.steps.denialDurable(task)) {
            poll(task, true);
            return report(task, "replant_bill_durably_forbidden");
        }
        var intent=parent.orElseThrow().intent();var core=parent.orElseThrow().coreId();
        if (prepared == VillagerTreeReplantPolicy.Decision.ALLOW && !this.steps.denied(task)
            && this.steps.steps(task).isEmpty()) {
            String reason = null;
            if (!admission.complete() || admission.hungerEdge().contains(intent.actor())
                || admission.alarmed().contains(intent.village()) || !sameBody(intent, view)
                || !policy(view)) {
                reason = "waiting_for_current_owner_policy";
            } else if (!onRoots(intent, view) && !liveBody(intent)) {
                reason = "waiting_for_current_owner_policy";
            } else if (intent.replant().item().isPresent() && !intent.replant().positions().isEmpty()
                    && !seeds(intent, intent.replant().positions().size())) {
                reason = "waiting_for_all_real_usable_seeds";
            }
            if (reason != null) {
                boolean confirmed = false;
                try { confirmed = core.isPresent() && this.felling.confirmed(intent, core.orElseThrow()); }
                catch (RuntimeException unavailable) { /* No stored observation substitutes for a typed receipt. */ }
                if (!this.steps.denied(task) && this.steps.steps(task).isEmpty())
                    return report(task, confirmed ? reason : "waiting_for_typed_felling_confirmation");
            }
        }
        VillagerTreeReplantPolicy.Decision scope=VillagerTreeReplantPolicy.Decision.UNKNOWN;
        try{scope=Objects.requireNonNull(this.replantScope.apply(intent));}catch(RuntimeException unavailable){/* current geometry/growth unavailable */}
        final Cells cells = scope == VillagerTreeReplantPolicy.Decision.ALLOW && view != null && intent.sameOwnerBody(view)
            ? readCells.get() : new Cells(intent.topology().world(), intent.topology().worldKey(), Map.of());
        if(VillagerTreeReplantPolicy.forbidden(scope)){this.steps.deny(task,scope);}
        boolean confirmed = false;
        if (scope == VillagerTreeReplantPolicy.Decision.ALLOW && !this.steps.denied(task)) {
            try { confirmed = core.isPresent() && this.felling.confirmed(intent, core.orElseThrow()); }
            catch (RuntimeException unavailable) { /* no native completion inferred */ }
        }
        boolean currentOwner=confirmed&&scope==VillagerTreeReplantPolicy.Decision.ALLOW&&!this.steps.denied(task)&&admission.complete()&&!admission.hungerEdge().contains(intent.actor())&&!admission.alarmed().contains(intent.village())
            &&sameBody(intent,view)&&policy(view);
        boolean allowed=currentOwner&&liveBody(intent);
        poll(task,!allowed);
        var existing=this.steps.steps(task);
        if(this.steps.denied(task)){return report(task,this.steps.denialDurable(task)?"replant_bill_durably_forbidden":"replant_bill_forbidden_pending_save");}
        if(scope!=VillagerTreeReplantPolicy.Decision.ALLOW){return report(task,"waiting_for_known_area_and_grown_clearance");}
        if(existing.stream().anyMatch(step->step.state()==VillagerTreeReplantSteps.State.REVIEW_REQUIRED||step.state()==VillagerTreeReplantSteps.State.FAILED)) {
            return report(task,"replant_step_review_or_failed");
        }
        if(!confirmed){return report(task,"waiting_for_typed_felling_confirmation");}
        int unplanted = intent.replant().positions().size() - (int) existing.stream()
            .filter(step -> step.state() == VillagerTreeReplantSteps.State.COMPLETED).count();
        if (currentOwner && onRoots(intent, view) && unplanted > 0 && intent.replant().item().isPresent()) {
            return report(task, seeds(intent, unplanted)
                ? "waiting_for_actor_off_all_root_cells" : "waiting_for_all_real_usable_seeds");
        }
        if(!allowed){return report(task,"waiting_for_current_owner_policy");}
        if(intent.replant().item().isEmpty()||intent.replant().positions().isEmpty()){return report(task,"no_authorized_replant_bill");}
        if(onRoots(intent,view)){return report(task,"waiting_for_actor_off_all_root_cells");}
        if(existing.size()==intent.replant().positions().size()&&existing.stream().allMatch(step->step.state()==VillagerTreeReplantSteps.State.COMPLETED)) {
            return report(task,"all_plant_receipts_committed");
        }
        if(this.driving||existing.stream().anyMatch(step->step.state()==VillagerTreeReplantSteps.State.SUBMITTED||step.state()==VillagerTreeReplantSteps.State.DISPATCHING)) {
            return report(task,"native_plant_pending");
        }
        if(!seeds(intent,unplanted)){return report(task,"waiting_for_all_real_usable_seeds");}
        if(existing.isEmpty()) {
            final Map<BlockCoordinate,String> air=new HashMap<>(),soil=new HashMap<>();
            for(var target:intent.replant().positions()) {
                var before=cells.live(intent,target);var support=cells.live(intent,VillagerTreeBaseSurvey.offset(target,0,-1,0));
                if(before.filter(VillagerTreeReplanting::air).isEmpty()||support.filter(VillagerTreeBaseSurvey::soil).isEmpty()){return report(task,"waiting_for_actual_empty_targets_and_soil");}
                air.put(target,before.orElseThrow());soil.put(target,support.orElseThrow());
            }
            if(!this.steps.prepare(intent,core.orElseThrow(),air,soil,this.clock.get())){return report(task,"replant_intent_write_unavailable");}
            existing=this.steps.steps(task);
        }
        var next=existing.stream().filter(step->step.state()==VillagerTreeReplantSteps.State.PREPARED).findFirst();
        if(next.isEmpty()){return report(task,"replant_no_new_claim");}
        var step=next.orElseThrow();var target=VillagerTreeReplantSteps.cell(step.request().target());
        if(!step.request().authorization().expiresAt().isAfter(this.clock.get())){this.steps.review(step.request().requestId());return report(task,"replant_authorization_expired");}
        if(cells.live(intent,target).filter(step.request().expectedBlockKey()::equals).isEmpty()
            ||cells.live(intent,VillagerTreeBaseSurvey.offset(target,0,-1,0)).filter(step.soil()::equals).isEmpty()){return report(task,"replant_current_cell_changed_or_unknown");}
        try {
            if(!this.usable.selectHeldItem(VillagerOwnership.PLUGIN_KEY,intent.actor(),intent.replant().item()).succeeded()) {
                this.steps.review(step.request().requestId());return report(task,"usable_seed_hold_failed_no_replay");
            }
            // A held-item callback can change world policy/configuration. Read the full original
            // bill/current uses again before claiming a native placement, not a reduced remainder.
            var freshScope=Objects.requireNonNull(this.replantScope.apply(intent));
            if(VillagerTreeReplantPolicy.forbidden(freshScope)) {
                this.steps.deny(task,freshScope);return report(task,this.steps.denialDurable(task)?"replant_bill_durably_forbidden":"replant_bill_forbidden_pending_save");
            }
            if(freshScope!=VillagerTreeReplantPolicy.Decision.ALLOW){return report(task,"waiting_for_known_area_and_grown_clearance");}
            if(!liveBody(intent)){this.steps.review(step.request().requestId());return report(task,"body_or_root_stance_changed_before_native_plant");}
            var request=this.steps.claim(step.request().requestId());if(request.isEmpty()){return report(task,"replant_claim_unavailable");}
            var accepted=this.actions.submit(request.orElseThrow());
            if(accepted.value().filter(step.request().requestId()::equals).isEmpty()){this.steps.review(step.request().requestId());return report(task,"plant_submission_unknown_or_refused");}
            this.driving=true;
            if(!this.steps.submitted(step.request().requestId())){this.steps.review(step.request().requestId());return report(task,"plant_acceptance_write_unavailable");}
            return report(task,"native_plant_submitted");
        }catch(RuntimeException unknown){this.steps.review(step.request().requestId());return report(task,"plant_reply_unknown_no_replay");}
    }
    Progress stop(UUID task){this.driving=false;poll(task,true);return report(task,"replant_stopping");}
    private void poll(UUID task,boolean stop) {
        for(var step:this.steps.steps(task)) {
            if(step.state()==VillagerTreeReplantSteps.State.PREPARED||step.state()==VillagerTreeReplantSteps.State.COMPLETED||step.state()==VillagerTreeReplantSteps.State.FAILED
                ||step.state()==VillagerTreeReplantSteps.State.REVIEW_REQUIRED&&step.receipt().isPresent()){continue;}
            var id=step.request().requestId();
            try {
                var read=stop?this.actions.cancel(VillagerOwnership.PLUGIN_KEY,id):this.actions.status(id);
                if(read.value().isEmpty()){this.steps.review(id);continue;}
                var status=read.value().orElseThrow();
                if(!status.requestId().equals(id)||!status.actorId().equals(step.request().actorId())){this.steps.review(id);continue;}
                switch(status.state()) {
                    case COMPLETED -> {var receipt=this.actions.receipt(id);if(receipt.value().isPresent()){this.steps.observe(id,receipt.value().orElseThrow());}else{this.steps.review(id);}}
                    case FAILED -> this.steps.failed(id);
                    case REVIEW_REQUIRED -> this.steps.review(id);
                    default -> this.driving=true;
                }
            }catch(RuntimeException unknown){this.steps.review(id);}
        }
    }
    private boolean seeds(VillagerTreeFellingIntent intent,int remaining) {
        try{var read=this.usable.snapshot(intent.actor());return read.succeeded()&&read.value().filter(s->s.actorId().equals(intent.actor())&&s.detailsComplete()
            &&s.aggregateCounts().getOrDefault(intent.replant().item().orElseThrow(),0)>=remaining).isPresent();}catch(RuntimeException unavailable){return false;}
    }
    private boolean policy(VillagerResidentView view){try{return view!=null&&view.phase()==VillagerDailyPhase.ACTIVE&&!view.onDuty()&&this.ownerAllows.test(view);}catch(RuntimeException unknown){return false;}}
    private static boolean sameBody(VillagerTreeFellingIntent intent,VillagerResidentView view) {
        return view!=null&&view.position()!=null&&view.actorId().equals(intent.actor())&&view.resident().identityId().equals(intent.identity())&&view.snapshot().bindingAvailable()
            &&view.snapshot().ownerKey().equals(intent.authorization().ownerKey())&&view.resident().owner().ownerKey().equals(intent.authorization().ownerKey())
            &&VillagerResidentDirectory.providerEntityId(view.snapshot()).filter(intent.body()::equals).isPresent()&&view.world().getUID().equals(intent.topology().world())
            &&view.snapshot().position().filter(p->p.worldId().equals(intent.topology().world())&&p.worldKey().equals(intent.topology().worldKey())).isPresent();
    }
    private boolean liveBody(VillagerTreeFellingIntent intent) {
        try{var read=this.snapshots.apply(intent.actor());return read.succeeded()&&read.value().filter(snapshot->snapshot.actorId().equals(intent.actor())&&snapshot.bindingAvailable()
            &&snapshot.ownerKey().equals(intent.authorization().ownerKey())&&VillagerResidentDirectory.providerEntityId(snapshot).filter(intent.body()::equals).isPresent()
            &&snapshot.position().filter(p->p.worldId().equals(intent.topology().world())&&p.worldKey().equals(intent.topology().worldKey())
                &&!onRootColumns(intent,p.x(),p.z())).isPresent()).isPresent();}
        catch(RuntimeException unavailable){return false;}
    }
    private static boolean onRoots(VillagerTreeFellingIntent intent,VillagerResidentView view){return onRootColumns(intent,view.position().getX(),view.position().getZ());}
    private static boolean onRootColumns(VillagerTreeFellingIntent intent,double x,double z){return intent.replant().positions().stream().anyMatch(c->Math.floor(x)==c.x()&&Math.floor(z)==c.z());}
    private static boolean air(String key){return Set.of("minecraft:air","minecraft:cave_air","minecraft:void_air").contains(key);}
    private Progress report(UUID task,String code){return new Progress(code,this.driving,(int)this.steps.steps(task).stream().filter(s->s.state()==VillagerTreeReplantSteps.State.COMPLETED).count());}
}
