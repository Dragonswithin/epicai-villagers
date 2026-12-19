package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.*;
import ai.epic.core.api.world.*;
import ai.epic.villagers.population.VillagerResidentDirectory;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Instant;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

/** Owns the durable first dispatch and exact Core read/cancel lifecycle. A retained receipt is
 * checked before live controls, and the receipt this owner just verified closes the task without
 * a second journal read. A complete failed or cancelled receipt with zero cells can release an
 * untouched graph. Only a live original on its current body asks the coordinator
 * for current protection before calling Core status. Explicit stops cancel that same original.
 * Core can also confirm that the original request is absent. The worker can then take a different
 * tree while the durable review continues to reserve the original graph. The first dispatch
 * records Core’s immediate admission outcome before recovery polls the deterministic request.
 * A fresh, definite pre-admission refusal can close only after Core independently confirms that
 * exact key is absent. The server-thread poll retains that first reply across pending reads in
 * this process only. A present status, lost reply, changed journal entry or restart leaves the
 * original on the ordinary recovery path. */
final class VillagerTreeFelling {
    static final String UNLOADED_ROOT_CLOSED = "tree_unloaded_root_closed";
    static final String RETAINED_ROOT_REFUSAL = "tree_component_contains_retained_root";

    record Progress(String code,boolean driving,Optional<TreeFellingReceipt> receipt,boolean originalAbsent){ }
    private final VillagerTreeFellingTasks tasks;
    private final VillagerTreeFellingEvidence evidence;
    private final TreeService trees;
    private final Function<ActorId,ApiResult<ActorSnapshot>> bodies;
    private final Consumer<ActorId> equip;
    private final Consumer<String> activity;
    /** Couples the first reply to the exact in-memory entry until native absence is confirmed. */
    private record FreshRefusal(VillagerTreeFellingTasks.Entry entry, String code) {}
    private final Map<UUID, FreshRefusal> freshRefusals = new HashMap<>();
    VillagerTreeFelling(VillagerTreeFellingTasks tasks,VillagerTreeFellingEvidence evidence,TreeService trees,Function<ActorId,ApiResult<ActorSnapshot>> bodies, Consumer<ActorId> equip, Consumer<String> activity) {
        this.tasks=Objects.requireNonNull(tasks);this.evidence=Objects.requireNonNull(evidence);this.trees=Objects.requireNonNull(trees);this.bodies=Objects.requireNonNull(bodies);this.equip=Objects.requireNonNull(equip);this.activity=Objects.requireNonNull(activity);
    }
    Progress start(VillagerTreeFellingIntent intent,VillagerResidentView view,Instant now) {
        var prepared=this.tasks.prepare(intent,now);
        if(prepared.isEmpty()){return result("tree_owner_intent_unavailable",false);}
        if(!prepared.orElseThrow().newlyPersisted()){return poll(intent.task(),false);}
        if(!intent.current(view,now)||!currentBody(intent)||this.tasks.claim(intent.task(),view,now).isEmpty()){return result("tree_owner_claim_unavailable",false);}
        // The official deterministic ID is persisted BEFORE calling native admission, including a lost reply.
        var request=prepared.orElseThrow().entry().request();if(!this.tasks.accepted(intent.task(),request.requestId().value())){this.tasks.review(intent.task());return result("tree_read_identity_write_unavailable",false);}
        if(!currentBody(intent)){this.tasks.review(intent.task());return result("tree_original_body_changed",false);}
        var submitted = this.tasks.get(intent.task()).orElseThrow();
        try { this.equip.accept(intent.actor()); }
        catch(RuntimeException unavailable){this.tasks.review(intent.task());return result("tree_equipment_unavailable",false);}
        if(!currentBody(intent)){this.tasks.review(intent.task());return result("tree_original_body_changed",false);}
        try {
            var admitted=this.trees.fell(request);
            boolean original = admitted.value().filter(request.requestId()::equals).isPresent();
            this.activity.accept("Tree felling admission task=" + intent.task() + " request=" + request.requestId().value()
                + " actor=" + intent.actor().value() + " base=" + intent.base() + " outcome=" + admitted.outcome()
                + " code=" + admitted.code() + " original=" + original);
            if (refusedBeforeAdmission(admitted)) {
                this.freshRefusals.put(intent.task(), new FreshRefusal(submitted, admitted.code()));
            } else if (!original) {
                this.tasks.review(intent.task());
            }
            return poll(intent.task(),false);
        }catch(RuntimeException lost){this.tasks.review(intent.task());return result("tree_submission_reply_unknown",false);}
    }
    /** Paper checks these specific transient conditions before installing the new root. */
    private static boolean refusedBeforeAdmission(ApiResult<WorldActionRequestId> reply) {
        return switch (reply.outcome()) {
            case UNAVAILABLE -> reply.code().equals("actor_unbound") || reply.code().equals("target_not_loaded");
            case CONFLICT -> reply.code().equals("actor_world_action_busy") || reply.code().equals("actor_tree_busy");
            default -> false;
        };
    }
    Progress poll(UUID task, boolean stop) {
        return poll(task, stop, () -> true);
    }
    Progress poll(UUID task, boolean stop, BooleanSupplier permitted) {
        this.tasks.retryMetadataOnly();var parent=this.tasks.get(task);if(parent.isEmpty()||!this.tasks.readable()){return result("tree_owner_journal_unavailable",false);}
        var entry = parent.orElseThrow();
        var refusal = this.freshRefusals.remove(task);
        boolean freshRefusal = refusal != null && refusal.entry() == entry;
        if (entry.state() == VillagerTreeFellingTasks.State.CLOSED_UNSUBMITTED) {
            return result("tree_closed_unsubmitted", false);
        }
        var intent=parent.orElseThrow().intent();var expected=parent.orElseThrow().expectedId();var known=this.tasks.knownCoreId(task);
        if(known.isPresent()&&!known.orElseThrow().equals(expected.value())){this.tasks.review(task);return result("tree_original_id_mismatch",false);}
        var verified=this.evidence.verified(task);if(verified.isPresent()) {
            var receipt=verified.orElseThrow().receipt();this.tasks.settle(verified.orElseThrow());
            return new Progress("tree_retained_"+receipt.state().name().toLowerCase(Locale.ROOT),false,Optional.of(receipt),false);
        }
        // A restart/lost reply uses the public deterministic ID, never another fell invocation/key.
        if(known.isEmpty()&&!this.tasks.accepted(task,expected.value())){return result("tree_recovery_id_unavailable",false);}
        try {
            var read = !freshRefusal && (stop || !currentBody(intent) || !permitted.getAsBoolean())
                ? this.trees.cancel(VillagerOwnership.PLUGIN_KEY,expected) : this.trees.status(expected);
            if (freshRefusal && read.outcome() == ApiOutcome.UNAVAILABLE
                && (read.code().equals("tree_evidence_pending") || read.code().equals("tree_evidence_reads_saturated"))) {
                this.freshRefusals.put(task, refusal);
                return result(read.code(), false);
            }
            if (freshRefusal && read.outcome() == ApiOutcome.NOT_FOUND && read.code().equals("tree_felling_not_found")) {
                if (this.tasks.closeRefusedSubmission(entry)) {
                    return result(refusal.code().equals("target_not_loaded")
                        ? UNLOADED_ROOT_CLOSED : "tree_closed_unsubmitted", false);
                }
                this.tasks.review(task);
                return result("tree_refusal_write_unavailable", false);
            }
            if(read.value().isEmpty()){
                boolean recorded=this.tasks.review(task);
                return new Progress(read.code(),false,Optional.empty(),recorded && read.outcome()==ApiOutcome.NOT_FOUND);
            }
            var status=read.value().orElseThrow();if(!status.requestId().equals(expected)||!status.actorId().equals(intent.actor())){this.tasks.review(task);return result("tree_status_identity_mismatch",false);}
            if(!status.state().terminal()){return result(status.detail(),true);}
            var receipt=this.trees.receipt(expected);
            if(receipt.value().isEmpty()){this.tasks.review(task);return result("tree_terminal_receipt_unavailable",false);}
            if(!this.evidence.retain(task,receipt.value().orElseThrow())){return result("tree_receipt_write_unavailable",false);}
            verified=this.evidence.verified(task);
            if(verified.isEmpty()||verified.orElseThrow().receipt().state()!=status.state()){this.tasks.review(task);return result("tree_receipt_scope_mismatch",false);}
            this.tasks.settle(verified.orElseThrow());
            if (status.state() != TreeFellingState.COMPLETED) {
                this.activity.accept("Tree felling terminal task=" + task + " request=" + expected.value()
                    + " state=" + status.state() + " cells=" + verified.orElseThrow().receipt().cells().size() + " detail=" + status.detail());
            }
            var code = (status.detail().equals("no_interaction_standpoint") || status.detail().equals(RETAINED_ROOT_REFUSAL))
                ? status.detail()
                : "tree_" + status.state().name().toLowerCase(Locale.ROOT);
            return new Progress(code, false, verified.map(VillagerTreeFellingEvidence.Verified::receipt), false);
        }catch(RuntimeException unknown){this.tasks.review(task);return result("tree_read_unknown",false);}
    }
    private boolean currentBody(VillagerTreeFellingIntent intent) {
        try{var read=this.bodies.apply(intent.actor());return read.succeeded()&&read.value().filter(b->b.actorId().equals(intent.actor())&&b.bindingAvailable()
            &&b.ownerKey().equals(intent.authorization().ownerKey())&&VillagerResidentDirectory.providerEntityId(b).filter(intent.body()::equals).isPresent()
            &&b.position().filter(p->p.worldId().equals(intent.topology().world())&&p.worldKey().equals(intent.topology().worldKey())).isPresent()).isPresent();}
        catch(RuntimeException unknown){return false;}
    }
    private static Progress result(String code,boolean driving){return new Progress(code,driving,Optional.empty(),false);}
}
