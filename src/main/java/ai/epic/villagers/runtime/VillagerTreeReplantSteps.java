package ai.epic.villagers.runtime;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.world.*;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.IOException;
import java.time.Instant;
import java.util.*;

/**
 * Stable per-cell planting intents and exact typed receipts. No native call, seed supply or felling inference.
 *
 * <p>A saved denial or step is checked against the felling record it belongs to, and one that differs from it makes
 * the whole owner unreadable, so nothing is planted on doubtful records. A denial or step whose felling record is no
 * longer on record at all is another matter: it has no bill left to deny or plant, so it is passed over and counted
 * ({@link #orphans}), and the rest are read (live 2026-11-30 on the test server: 14 of 21 saved denials named fellings no
 * longer on record, reading them threw, and no tree was replanted in either village since).</p>
 */
final class VillagerTreeReplantSteps {
    enum State { PREPARED, DISPATCHING, SUBMITTED, REVIEW_REQUIRED, COMPLETED, FAILED }
    record Step(UUID parent,UUID fellingCore,UUID identity,UUID body,int ordinal,WorldActionRequest request,String soil,Instant preparedAt,
        State state,Optional<WorldActionReceipt> receipt) {
        Step {
            Objects.requireNonNull(parent);Objects.requireNonNull(fellingCore);Objects.requireNonNull(identity);Objects.requireNonNull(body);
            Objects.requireNonNull(request);Objects.requireNonNull(soil);Objects.requireNonNull(preparedAt);Objects.requireNonNull(state);Objects.requireNonNull(receipt);
            if(ordinal<0||soil.isBlank()||request.kind()!=WorldActionKind.PLACE_BLOCK||request.carriedItem().isEmpty()||!request.approach()
                ||!request.constraints().equals(MutationConstraints.strictSingleBlock())||!request.placedAgainst().equals(Optional.of(BlockSide.DOWN))
                ||request.placedState().isPresent()||request.carriedSpec().isPresent()||request.desiredState().isPresent()
                ||!request.authorization().submitter().equals(VillagerOwnership.PLUGIN_KEY)
                ||!request.authorization().allowedKinds().equals(Set.of(WorldActionKind.PLACE_BLOCK))
                ||!request.authorization().purposeCode().equals("villagers/tree-replant/"+parent)
                ||!request.authorization().expiresAt().equals(preparedAt.plusSeconds(60))
                ||!Set.of("minecraft:air","minecraft:cave_air","minecraft:void_air").contains(request.expectedBlockKey())) {
                throw new IllegalArgumentException("Replant step must preserve the exact single-seed supported placement.");
            }
            if(state==State.COMPLETED&&(receipt.isEmpty()||!matches(request,preparedAt,receipt.orElseThrow()))) {throw new IllegalArgumentException("Completion requires exact native placement evidence.");}
        }
        Step state(State state,Optional<WorldActionReceipt> receipt){return new Step(parent,fellingCore,identity,body,ordinal,request,soil,preparedAt,state,receipt);}
        static boolean matches(WorldActionRequest request,Instant prepared,WorldActionReceipt receipt) {
            return receipt.requestId().equals(request.requestId())&&receipt.actorId().equals(request.actorId())&&receipt.kind()==WorldActionKind.PLACE_BLOCK
                &&receipt.target().equals(request.target())&&receipt.beforeBlockKey().equals(request.expectedBlockKey())
                &&receipt.afterBlockKey().equals(request.carriedItem().orElseThrow().value())
                &&receipt.inventoryDelta().equals(Map.of(request.carriedItem().orElseThrow(),-1))
                &&receipt.attributionId().equals(request.actorId().value().toString())&&!receipt.committedAt().isBefore(prepared);
        }
    }
    private final VillagerDatabase database;
    private final VillagerTreeFellingTasks parents;
    private final Map<WorldActionRequestId,Step> steps=new LinkedHashMap<>();
    private final Set<WorldActionRequestId> fresh=new HashSet<>();
    private final Map<WorldActionRequestId,WorldActionReceipt> unsavedReceipts=new LinkedHashMap<>();
    private final Set<UUID> denied=new HashSet<>();
    private final Map<UUID,VillagerTreeReplantPolicy.Decision> unsavedDenials=new HashMap<>();
    private boolean readable;
    private int orphans;
    VillagerTreeReplantSteps(VillagerDatabase database,VillagerTreeFellingTasks parents) {
        this.database=database;this.parents=parents;
        try {
            database.read(c->{try(var s=c.createStatement();var r=s.executeQuery("SELECT parent_task,world_id,identity_id,reason,policy FROM tree_replant_denials")) {
                while(r.next()) {
                    var id=UUID.fromString(r.getString(1));var known=parents.get(id);
                    // A denial of a felling no longer on record denies nothing; it must not make every other record unreadable.
                    if(known.isEmpty()){this.orphans++;continue;}
                    var parent=known.orElseThrow().intent();
                    if(!parent.topology().world().toString().equals(r.getString(2))||!parent.identity().toString().equals(r.getString(3))
                        ||!VillagerTreeReplantPolicy.forbidden(VillagerTreeReplantPolicy.Decision.valueOf(r.getString(4)))
                        ||!VillagerTreeReplantPolicy.REVISION.equals(r.getString(5))){throw new IOException("Invalid durable replant denial.");}
                    this.denied.add(id);
                }
            }return null;});
            var loaded=database.read(c->{final Map<WorldActionRequestId,Step> found=new LinkedHashMap<>();
                try(var s=c.prepareStatement("SELECT parent_task,world_id,identity_id,body_id,request_id,payload,state,receipt,payload_hash,receipt_hash,ordinal FROM tree_replant_steps");var r=s.executeQuery()) {
                    while(r.next()) {
                        if(!VillagerTreeReplantCodec.hash(r.getBytes(6)).equals(r.getString(9))
                            ||!(r.getBytes(8)==null?"":VillagerTreeReplantCodec.hash(r.getBytes(8))).equals(r.getString(10))){throw new IOException("Replant payload/receipt hash mismatch.");}
                        var step=VillagerTreeReplantCodec.decode(r.getBytes(6),State.valueOf(r.getString(7)),r.getBytes(8));
                        // A step of a felling no longer on record has no bill to belong to and is passed over likewise.
                        if(this.parents.get(step.parent()).isEmpty()){this.orphans++;continue;}
                        if(!step.parent().toString().equals(r.getString(1))||!step.request().target().worldId().toString().equals(r.getString(2))
                            ||!step.identity().toString().equals(r.getString(3))||!step.body().toString().equals(r.getString(4))||!step.request().requestId().value().toString().equals(r.getString(5))||step.ordinal()!=r.getInt(11)
                            ||!validParent(step)){throw new IOException("Replant metadata differs from original felling intent.");}
                        found.put(step.request().requestId(),step);
                    }
                }
                for(var parent:found.values().stream().map(Step::parent).collect(java.util.stream.Collectors.toSet())) {
                    if(found.values().stream().filter(step->step.parent().equals(parent)).count()!=this.parents.get(parent).orElseThrow().intent().replant().positions().size()) {
                        throw new IOException("Incomplete durable replant bill.");
                    }
                }return found;
            });
            if(loaded.values().stream().anyMatch(step->step.state()!=State.COMPLETED&&step.state()!=State.FAILED&&step.state()!=State.REVIEW_REQUIRED)) {
                database.writeDurable(c->{for(var step:loaded.values()){if(step.state()!=State.COMPLETED&&step.state()!=State.FAILED&&step.state()!=State.REVIEW_REQUIRED){update(c,step.state(State.REVIEW_REQUIRED,step.receipt()));}}});
            }
            loaded.forEach((id,step)->this.steps.put(id,step.state()==State.COMPLETED||step.state()==State.FAILED?step:step.state(State.REVIEW_REQUIRED,step.receipt())));
            this.readable=parents.readable();
        }catch(IOException|RuntimeException corrupt){this.readable=false;}
    }
    boolean readable(){return this.readable&&this.parents.readable();}
    /** Saved denials and steps passed over at load because their felling record is no longer on record. */
    int orphans(){return this.orphans;}
    List<Step> steps(UUID task){return this.steps.values().stream().filter(step->step.parent().equals(task)).sorted(Comparator.comparingInt(Step::ordinal)).toList();}
    Optional<Step> get(WorldActionRequestId id){return Optional.ofNullable(this.steps.get(id));}
    boolean denied(UUID task){return this.denied.contains(task);}
    boolean denialDurable(UUID task){return this.denied.contains(task)&&!this.unsavedDenials.containsKey(task);}
    /** Audit intent stays immutable; durable policy denial suppresses its effective material bill. */
    Optional<VillagerTreeBasePolicy.Replant> effectiveBill(UUID task) {
        if(!readable()){return Optional.empty();}
        return this.parents.get(task).map(parent->denied(task)?new VillagerTreeBasePolicy.Replant("forbidden_"+VillagerTreeReplantPolicy.REVISION,Optional.empty(),Set.of()):parent.intent().replant());
    }
    boolean deny(UUID task,VillagerTreeReplantPolicy.Decision reason) {
        if(!VillagerTreeReplantPolicy.forbidden(reason)||this.parents.get(task).isEmpty()){return false;}
        if(this.denied.contains(task)&&!this.unsavedDenials.containsKey(task)){return true;}
        this.denied.add(task);this.fresh.removeIf(id->this.steps.get(id).parent().equals(task));
        if(!readable()){this.unsavedDenials.put(task,reason);return false;}
        var parent=this.parents.get(task).orElseThrow().intent();
        try {
            database.writeDurable(c->{try(var s=c.prepareStatement("INSERT OR IGNORE INTO tree_replant_denials(parent_task,world_id,identity_id,reason,policy,recorded_at) VALUES(?,?,?,?,?,?)")) {
                s.setString(1,task.toString());s.setString(2,parent.topology().world().toString());s.setString(3,parent.identity().toString());s.setString(4,reason.name());
                s.setString(5,VillagerTreeReplantPolicy.REVISION);s.setString(6,Instant.now().toString());s.executeUpdate();
            }
                try(var s=c.prepareStatement("SELECT world_id,identity_id,reason,policy FROM tree_replant_denials WHERE parent_task=?")) {
                    s.setString(1,task.toString());try(var row=s.executeQuery()) {
                        if(!row.next()||!parent.topology().world().toString().equals(row.getString(1))||!parent.identity().toString().equals(row.getString(2))
                            ||!VillagerTreeReplantPolicy.forbidden(VillagerTreeReplantPolicy.Decision.valueOf(row.getString(3)))||!VillagerTreeReplantPolicy.REVISION.equals(row.getString(4))) {
                            throw new IOException("Existing replant restriction metadata differs.");
                        }
                    }
                }
                for(var step:steps(task)){if(step.state()!=State.PREPARED&&step.state()!=State.COMPLETED&&step.state()!=State.FAILED){update(c,step.state(State.REVIEW_REQUIRED,step.receipt()));}}
            });
            for(var step:steps(task)){if(step.state()!=State.PREPARED&&step.state()!=State.COMPLETED&&step.state()!=State.FAILED){this.steps.put(step.request().requestId(),step.state(State.REVIEW_REQUIRED,step.receipt()));}}
            this.unsavedDenials.remove(task);return true;
        }catch(IOException|RuntimeException unavailable){this.unsavedDenials.put(task,reason);return false;}
    }
    boolean validParent(Step step) {
        return this.parents.get(step.parent()).filter(p->p.intent().identity().equals(step.identity())&&p.intent().body().equals(step.body())
            &&p.intent().actor().equals(step.request().actorId())&&p.intent().topology().world().equals(step.request().target().worldId())
            &&p.intent().topology().worldKey().equals(step.request().target().worldKey())
            &&p.intent().authorization().ownerKey().equals(step.request().authorization().ownerKey())
            &&p.intent().replant().item().equals(step.request().carriedItem())&&step.ordinal()<p.intent().replant().positions().size()
            &&p.intent().replant().positions().stream().sorted(VillagerTreeBaseSurvey.ORDER).toList().get(step.ordinal()).equals(cell(step.request().target())))
            .flatMap(VillagerTreeFellingTasks.Entry::coreId).filter(step.fellingCore()::equals).isPresent();
    }
    boolean prepare(VillagerTreeFellingIntent intent,UUID fellingCore,Map<BlockCoordinate,String> air,Map<BlockCoordinate,String> soil,Instant now) {
        if(!readable()||denied(intent.task())||this.parents.get(intent.task()).filter(entry->entry.intent().equals(intent)).flatMap(VillagerTreeFellingTasks.Entry::coreId).filter(fellingCore::equals).isEmpty()||!steps(intent.task()).isEmpty()
            ||intent.replant().item().isEmpty()||intent.replant().positions().isEmpty()){return false;}
        final List<Step> prepared=new ArrayList<>();int ordinal=0;
        for(var target:intent.replant().positions().stream().sorted(VillagerTreeBaseSurvey.ORDER).toList()) {
            var auth=new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY,intent.authorization().ownerKey(),Set.of(WorldActionKind.PLACE_BLOCK),"villagers/tree-replant/"+intent.task(),now.plusSeconds(60));
            var stableId=UUID.nameUUIDFromBytes(("epicai-villagers/tree-replant/"+intent.task()+"/"+target.x()+"/"+target.y()+"/"+target.z()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var request=new WorldActionRequest(new WorldActionRequestId(stableId),intent.actor(),WorldActionKind.PLACE_BLOCK,
                new WorldPosition(intent.topology().world(),intent.topology().worldKey(),target.x()+0.5,target.y(),target.z()+0.5,0,0),intent.replant().item(),
                Objects.requireNonNull(air.get(target)),auth,MutationConstraints.strictSingleBlock(),true,Optional.empty(),Optional.empty(),Optional.of(BlockSide.DOWN),Optional.empty());
            prepared.add(new Step(intent.task(),fellingCore,intent.identity(),intent.body(),ordinal++,request,Objects.requireNonNull(soil.get(target)),now,State.PREPARED,Optional.empty()));
        }
        try {
            database.writeDurable(c->{for(var step:prepared){try(var s=c.prepareStatement("INSERT INTO tree_replant_steps(parent_task,world_id,identity_id,body_id,request_id,payload,payload_hash,state,ordinal,receipt,receipt_hash) VALUES(?,?,?,?,?,?,?,?,?,NULL,'')")) {
                s.setString(1,step.parent().toString());s.setString(2,step.request().target().worldId().toString());s.setString(3,step.identity().toString());s.setString(4,step.body().toString());
                byte[] payload=VillagerTreeReplantCodec.encode(step);s.setString(5,step.request().requestId().value().toString());s.setBytes(6,payload);s.setString(7,VillagerTreeReplantCodec.hash(payload));s.setString(8,step.state().name());s.setInt(9,step.ordinal());s.executeUpdate();
            }}});for(var step:prepared){this.steps.put(step.request().requestId(),step);this.fresh.add(step.request().requestId());}return true;
        }catch(IOException unavailable){return false;}
    }
    Optional<WorldActionRequest> claim(WorldActionRequestId id) {
        var step=this.steps.get(id);if(!readable()||step==null||denied(step.parent())||step.state()!=State.PREPARED||!this.fresh.contains(id)){return Optional.empty();}
        if(!save(step.state(State.DISPATCHING,Optional.empty()))){return Optional.empty();}this.fresh.remove(id);return Optional.of(step.request());
    }
    boolean submitted(WorldActionRequestId id){var step=this.steps.get(id);return step!=null&&step.state()==State.DISPATCHING&&save(step.state(State.SUBMITTED,step.receipt()));}
    boolean review(WorldActionRequestId id){this.fresh.remove(id);var step=this.steps.get(id);return step!=null&&step.state()!=State.COMPLETED&&(step.state()==State.REVIEW_REQUIRED||save(step.state(State.REVIEW_REQUIRED,step.receipt())));}
    boolean failed(WorldActionRequestId id){var step=this.steps.get(id);return step!=null&&step.state()!=State.COMPLETED&&save(step.state(State.FAILED,step.receipt()));}
    boolean observe(WorldActionRequestId id,WorldActionReceipt receipt) {
        var step=this.steps.get(id);if(step==null){return false;}
        if(step.state()==State.COMPLETED){return step.receipt().filter(receipt::equals).isPresent();}
        var next=step.state(Step.matches(step.request(),step.preparedAt(),receipt)?State.COMPLETED:State.REVIEW_REQUIRED,Optional.of(receipt));
        if(save(next)){this.unsavedReceipts.remove(id);return true;}this.unsavedReceipts.put(id,receipt);return false;
    }
    void retryMetadataOnly(){for(var pending:Map.copyOf(this.unsavedDenials).entrySet()){deny(pending.getKey(),pending.getValue());}for(var pending:Map.copyOf(this.unsavedReceipts).entrySet()){observe(pending.getKey(),pending.getValue());}}
    int unsavedEvidence(){return this.unsavedReceipts.size()+this.unsavedDenials.size();}
    private boolean save(Step step) {
        if(!readable()){return false;}
        try{database.writeDurable(c->update(c,step));this.steps.put(step.request().requestId(),step);return true;}catch(IOException unavailable){return false;}
    }
    private static void update(java.sql.Connection c,Step step)throws java.sql.SQLException,IOException {
        try(var s=c.prepareStatement("UPDATE tree_replant_steps SET state=?,receipt=?,receipt_hash=? WHERE request_id=?")) {
            s.setString(1,step.state().name());if(step.receipt().isPresent()){byte[] receipt=VillagerTreeReplantCodec.receipt(step.receipt().orElseThrow());s.setBytes(2,receipt);s.setString(3,VillagerTreeReplantCodec.hash(receipt));}else{s.setNull(2,java.sql.Types.BLOB);s.setString(3,"");}
            s.setString(4,step.request().requestId().value().toString());if(s.executeUpdate()!=1){throw new IOException("Replant step disappeared.");}
        }
    }
    static BlockCoordinate cell(WorldPosition at){return new BlockCoordinate((int)Math.floor(at.x()),(int)Math.floor(at.y()),(int)Math.floor(at.z()));}
}
