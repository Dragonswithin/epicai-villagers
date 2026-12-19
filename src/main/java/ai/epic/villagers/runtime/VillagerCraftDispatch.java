package ai.epic.villagers.runtime;

import ai.epic.core.api.*;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.*;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.logging.Logger;

/** Producer-side durable submission and recovery on the server thread.
 * Core executes and attests the craft. The startup index can restore an essential pickaxe or crafted upgrade's
 * recipient from a saved receipt while the maker's exact inventory checkpoint still matches. */
final class VillagerCraftDispatch {
    private static final Set<String> UNCERTAIN_SUBMIT=Set.of("craft_recovery_unavailable","craft_intent_write_unavailable","submission_key_conflict");
    private final VillagerCraftTasks tasks;
    private final InventoryService inventory;
    private final Logger logger;
    private VillagerObligations obligations;
    private int recoveryOffset;
    private record Owner(String kind,UUID task) { }
    private final Map<UUID,UUID> requests=new HashMap<>();
    private final Map<Owner,UUID> owners=new HashMap<>();

    /** Saved recipient and exact maker scope for a completed gear workpiece. */
    record GearDelivery(UUID world, UUID identity, String provider, String village,
                           ActorId receiver, ItemKey item, long checkpoint) {}

    private final Map<ActorId, GearDelivery> savedGear = new HashMap<>();

    VillagerCraftDispatch(final VillagerCraftTasks tasks,final InventoryService inventory,final Logger logger) {
        this.tasks=Objects.requireNonNull(tasks);this.inventory=Objects.requireNonNull(inventory);this.logger=Objects.requireNonNull(logger);this.tasks.all().forEach(task -> {
            this.index(task);
            savedDelivery(task).ifPresent(delivery -> this.savedGear.merge(task.actor(), delivery,
                (first, second) -> first.checkpoint() > second.checkpoint() ? first : second));
        });
    }
    Set<ActorId> savedGearMakers() { return Set.copyOf(this.savedGear.keySet()); }

    Optional<GearDelivery> readSavedGear(final ActorId maker, final InventorySnapshot stock) {
        if (!stock.actorId().equals(maker) || !stock.detailsComplete()) return Optional.empty();
        return Optional.ofNullable(this.savedGear.remove(maker))
            .filter(saved -> stock.checkpointSequence() == saved.checkpoint()
                && stock.aggregateCounts().getOrDefault(saved.item(), 0) > 0);
    }

    private static Optional<GearDelivery> savedDelivery(final VillagerCraftTasks.Task task) {
        if (!task.owner().equals("village")) return Optional.empty();
        final var target = field(task.context(), "target");
        if (target.isEmpty()) return Optional.empty();
        try {
            if (!directedGear(task.context(), target.orElseThrow())) return Optional.empty();
            final var item = new ItemKey(target.orElseThrow());
            final var proof = VillagerCraftEvidence.decode(task.evidence())
                .filter(receipt -> receipt.made().getOrDefault(item, 0) == 1);
            final var receiver = field(task.context(), "receiver").map(UUID::fromString).map(ActorId::new);
            final var village = field(task.context(), "village");
            final var provider = field(task.context(), "provider");
            if (proof.isEmpty() || receiver.isEmpty() || village.isEmpty() || provider.isEmpty()) return Optional.empty();
            return Optional.of(new GearDelivery(task.world(), task.identity(), provider.orElseThrow(),
                village.orElseThrow(), receiver.orElseThrow(), item, proof.orElseThrow().checkpoint()));
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    /** Matches the order shapes that have priority when handed to their original recipient. */
    private static boolean directedGear(final String context, final String target) {
        final var purpose = field(context, "purpose").orElse("");
        final var want = field(context, "want").orElse("");
        if ("false".equals(want)) return "TOOL".equals(purpose) && target.endsWith("_pickaxe");
        if (!"true".equals(want) || !Set.of("TOOL", "WEAPON").contains(purpose)) return false;
        final String stone = "minecraft:stone_", copper = "minecraft:copper_";
        if (!target.startsWith(stone) && !target.startsWith(copper)) return false;
        final String suffix = target.substring(target.startsWith(copper) ? copper.length() : stone.length());
        final var accepted = List.of(new ItemKey(stone + suffix), new ItemKey(copper + suffix));
        return field(context, "accepted").filter(accepted.toString()::equals).isPresent();
    }

    boolean blocked(final ActorId actor) {
        return !this.tasks.readable() || this.tasks.pending().stream().anyMatch(task->task.actor().equals(actor)
            && task.state()!=VillagerCraftTasks.State.REFUSED && task.state()!=VillagerCraftTasks.State.FAILED);
    }
    boolean readable() { return this.tasks.readable(); }
    void accounting(final VillagerObligations ledger) { this.obligations=Objects.requireNonNull(ledger); }

    static String context(final Map<String,String> fields) {
        final var text=new StringBuilder();
        fields.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(field->{
            if(!field.getKey().matches("[A-Za-z0-9_-]+")) { throw new IllegalArgumentException("Invalid craft context key."); }
            text.append(field.getKey()).append('=').append(Base64.getEncoder().encodeToString(field.getValue().getBytes(StandardCharsets.UTF_8))).append('\n');
        });
        return text.toString();
    }
    private static Optional<String> field(final String context,final String name) {
        try { return context.lines().filter(line->line.startsWith(name+"=")).findFirst()
            .map(line->new String(Base64.getDecoder().decode(line.substring(name.length()+1)),StandardCharsets.UTF_8)); }
        catch(RuntimeException malformed) { return Optional.empty(); }
    }
    private static CraftRequestId id(final VillagerCraftTasks.Task task) { return CraftRequestId.forSubmission(VillagerOwnership.PLUGIN_KEY,task.key()); }
    private void index(final VillagerCraftTasks.Task task) {
        this.requests.put(id(task).value(),task.id());
        this.owners.compute(new Owner(task.owner(),task.ownerTask()),(owner,previous)->previous==null
            || this.tasks.get(previous).orElseThrow().state()==VillagerCraftTasks.State.ACKNOWLEDGED ? task.id() : previous);
    }
    Optional<VillagerCraftTasks.Task> task(final UUID request) { return Optional.ofNullable(this.requests.get(request)).flatMap(this.tasks::get); }
    Optional<CraftRequestId> owned(final String owner,final UUID ownerTask) {
        return Optional.ofNullable(this.owners.get(new Owner(owner,ownerTask))).flatMap(this.tasks::get).map(VillagerCraftDispatch::id);
    }

    ApiResult<CraftRequestId> submit(final UUID world,final UUID identity,final ActorId actor,final String owner,final UUID ownerTask,
        final String fullContext,final RecipeKey recipe,final int crafts,final Optional<WorldPosition> table) {
        final var prepared=this.tasks.prepare(world,identity,actor,owner,ownerTask,fullContext,recipe,crafts,table);
        if(prepared.isEmpty()) { return ApiResult.failure(ApiOutcome.UNAVAILABLE,"craft_task_unresolved","Full craft intent could not be persisted or prior work remains unresolved."); }
        final var intent=prepared.orElseThrow();final var task=intent.task();final var expected=id(task);this.index(task);
        final boolean safeRetry=task.state()==VillagerCraftTasks.State.REFUSED;
        if(safeRetry && !this.tasks.state(task.id(),VillagerCraftTasks.State.PREPARED,"Same stable intent key; known pre-admission refusal retry boundary persisted.")) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE,"craft_task_write_unavailable","Cannot persist same-key retry boundary.");
        }
        if(!intent.newlyPersisted() && !safeRetry) {
            final var observed=this.poll(expected.value());
            if(observed.isEmpty() || observed.orElseThrow().completed()) { return ApiResult.accepted(expected); }
            final var current=this.tasks.get(task.id()).orElseThrow();
            if(current.state()==VillagerCraftTasks.State.REVIEW_REQUIRED) { return ApiResult.failure(ApiOutcome.UNAVAILABLE,"craft_review_required","Original craft evidence remains uncertain; no resubmission."); }
            if(current.state()==VillagerCraftTasks.State.FAILED) { this.ack(expected.value());return ApiResult.failure(ApiOutcome.CONFLICT,"craft_precommit_failed","Original intent failed before commit."); }
            return ApiResult.failure(ApiOutcome.UNAVAILABLE,"craft_review_required","Terminal evidence could not be persisted; original intent remains reserved.");
        }
        final ApiResult<CraftRequestId> submitted;
        try { submitted=this.inventory.submitCraft(new CraftRequest(VillagerOwnership.PLUGIN_KEY,actor,task.key(),recipe,crafts,table)); }
        catch(RuntimeException lostReply) {
            this.tasks.state(task.id(),VillagerCraftTasks.State.REVIEW_REQUIRED,"Submit reply lost; derive original id, never select a new key: "+lostReply.getClass().getSimpleName());
            return ApiResult.accepted(expected);
        }
        if(submitted.value().isPresent()) {
            if(!submitted.value().orElseThrow().equals(expected)) {
                this.tasks.state(task.id(),VillagerCraftTasks.State.REVIEW_REQUIRED,"Core returned an id different from the public submission-key derivation.");
                return ApiResult.failure(ApiOutcome.UNAVAILABLE,"craft_identity_mismatch","Original intent requires review.");
            }
            this.tasks.state(task.id(),VillagerCraftTasks.State.DISPATCHED,"Original Core id "+expected.value()+" captured; no completion inferred.");
        } else if(UNCERTAIN_SUBMIT.contains(submitted.code())) {
            this.tasks.state(task.id(),VillagerCraftTasks.State.REVIEW_REQUIRED,"Core submit evidence unavailable/conflicting: "+submitted.code());
        } else {
            // Only this newly persisted, first-ever invocation has an observed pre-admission refusal.
            this.tasks.state(task.id(),VillagerCraftTasks.State.REFUSED,"Observed pre-admission refusal for this attempt; same key only: "+submitted.code());
        }
        return submitted;
    }

    Optional<VillagerCraftEvidence> evidence(final UUID request) {
        final var associated=this.task(request);
        if(associated.isEmpty()) { return Optional.empty(); }
        final var task=associated.orElseThrow();
        final var saved=VillagerCraftEvidence.decode(task.evidence()).filter(proof->fits(task,proof));
        if(saved.isPresent()) { return saved; }
        final var receipt=this.inventory.craftReceipt(new CraftRequestId(request));
        if(receipt.value().isEmpty()) { return Optional.empty(); }
        final var proof=VillagerCraftEvidence.observed(receipt.value().orElseThrow());
        if(!fits(task,proof)) { this.tasks.state(task.id(),VillagerCraftTasks.State.REVIEW_REQUIRED,"Exact receipt does not fit persisted intent.");return Optional.empty(); }
        try { return this.tasks.state(task.id(),VillagerCraftTasks.State.OBSERVED,proof.encode()) ? Optional.of(proof) : Optional.empty(); }
        catch(IOException failure) { this.logger.warning("Exact craft receipt could not be encoded: "+failure.getMessage());return Optional.empty(); }
    }
    private static boolean fits(final VillagerCraftTasks.Task task,final VillagerCraftEvidence proof) {
        return proof.craft().equals(id(task).value()) && proof.actor().equals(task.actor()) && proof.recipe().equals(task.recipe()) && proof.crafted()==task.crafts();
    }

    Optional<VillagerWorkOutcomes.Outcome> poll(final UUID request) {
        final var task=this.task(request);
        if(task.isEmpty()) { return Optional.of(new VillagerWorkOutcomes.Outcome(false,"craft_task_missing")); }
        if(task.orElseThrow().state()==VillagerCraftTasks.State.REFUSED) { return Optional.of(new VillagerWorkOutcomes.Outcome(false,"craft_not_admitted")); }
        if(this.evidence(request).isPresent()) { return Optional.of(new VillagerWorkOutcomes.Outcome(true,"craft_completed")); }
        final var status=this.inventory.craftStatus(new CraftRequestId(request));
        if(status.value().isPresent()) {
            final var actual=status.value().orElseThrow();
            if(!actual.requestId().value().equals(request) || !actual.actorId().equals(task.orElseThrow().actor())) {
                this.tasks.state(task.orElseThrow().id(),VillagerCraftTasks.State.REVIEW_REQUIRED,"Core status association mismatch.");
                return Optional.of(new VillagerWorkOutcomes.Outcome(false,"craft_review_required"));
            }
            return switch(actual.state()) {
                case PREPARING,APPROACHING,COMMITTING -> Optional.empty();
                case FAILED -> {
                    this.tasks.state(task.orElseThrow().id(),VillagerCraftTasks.State.FAILED,actual.detailCode());
                    yield Optional.of(new VillagerWorkOutcomes.Outcome(false,"craft_failed_"+actual.detailCode()));
                }
                case REVIEW_REQUIRED,COMPLETED -> {
                    this.tasks.state(task.orElseThrow().id(),VillagerCraftTasks.State.REVIEW_REQUIRED,
                        "No persisted exact completion receipt; Core state="+actual.state()+" code="+actual.detailCode());
                    yield Optional.of(new VillagerWorkOutcomes.Outcome(false,"craft_review_required"));
                }
            };
        }
        this.tasks.state(task.orElseThrow().id(),VillagerCraftTasks.State.REVIEW_REQUIRED,"Core evidence "+status.outcome()+":"+status.code()+"; not proof of noncommit.");
        return Optional.of(new VillagerWorkOutcomes.Outcome(false,"craft_review_required"));
    }
    Optional<VillagerWorkOutcomes.Outcome> cancelAndPoll(final UUID request) {
        this.inventory.cancelCraft(VillagerOwnership.PLUGIN_KEY,new CraftRequestId(request));
        return this.poll(request);
    }
    boolean refused(final String owner,final UUID ownerTask) {
        return this.owned(owner,ownerTask).flatMap(request->this.task(request.value()))
            .map(task->task.state()==VillagerCraftTasks.State.REFUSED).orElse(false);
    }
    boolean ack(final UUID request) {
        return this.task(request).map(task->task.state()==VillagerCraftTasks.State.ACKNOWLEDGED
            || this.tasks.state(task.id(),VillagerCraftTasks.State.ACKNOWLEDGED,task.evidence())).orElse(false);
    }
    boolean unresolved(final VillagerRequestId request) {
        return !this.tasks.readable() || this.tasks.pending().stream().anyMatch(task->task.owner().equals("player") && task.ownerTask().equals(request.value())
            && task.state()!=VillagerCraftTasks.State.REFUSED && task.state()!=VillagerCraftTasks.State.FAILED);
    }
    /** Bounded recovery reads/accounting only: never reissues a physical craft or recreates a player request. */
    void recover() {
        final var pending=this.tasks.pending();
        if(pending.isEmpty()) { return; }
        for(int count=0;count<Math.min(8,pending.size());count++) {
            final var task=pending.get(Math.floorMod(this.recoveryOffset++,pending.size()));final var request=id(task).value();
            if(task.state()==VillagerCraftTasks.State.REFUSED) { continue; }
            final var result=this.poll(request);
            if(result.isEmpty()) { continue; }
            if(task.owner().equals("player")) {
                final var proof=this.evidence(request);
                if(proof.isPresent() && this.obligations!=null) {
                    final var ordered=field(task.context(),"ordered").map(ItemKey::new);
                    if(ordered.isPresent() && VillagerCraftUse.write(proof,this.obligations,this.logger,new VillagerRequestId(task.ownerTask()),
                        task.identity(),task.world(),task.actor(),request,ordered.orElseThrow())) { this.ack(request); }
                } else if(this.tasks.get(task.id()).orElseThrow().state()==VillagerCraftTasks.State.FAILED) { this.ack(request); }
            } else if(task.owner().equals("village") && (result.orElseThrow().completed()
                || this.tasks.get(task.id()).orElseThrow().state()==VillagerCraftTasks.State.FAILED)) { this.ack(request); }
        }
    }
}
