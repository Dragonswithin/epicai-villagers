package ai.epic.villagers.runtime;

import ai.epic.core.api.SubmissionKey;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.RecipeKey;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.*;
import java.util.logging.Logger;

/** Durable producer intents; a lost submit reply never selects a new key or reconstructs work from stock. */
final class VillagerCraftTasks {
    enum State { PREPARED, REFUSED, DISPATCHED, OBSERVED, FAILED, REVIEW_REQUIRED, ACKNOWLEDGED }
    record Task(UUID id,UUID world,UUID identity,ActorId actor,String owner,UUID ownerTask,String context,SubmissionKey key,
        RecipeKey recipe,int crafts,Optional<WorldPosition> table,State state,String evidence) {
        Task {
            Objects.requireNonNull(id);Objects.requireNonNull(world);Objects.requireNonNull(identity);Objects.requireNonNull(actor);
            Objects.requireNonNull(owner);Objects.requireNonNull(ownerTask);Objects.requireNonNull(context);Objects.requireNonNull(key);Objects.requireNonNull(recipe);
            Objects.requireNonNull(table);Objects.requireNonNull(state);Objects.requireNonNull(evidence);
            if(owner.isBlank() || context.isBlank() || crafts<1 || crafts>64 || table.filter(at->!at.worldId().equals(world)).isPresent()) {
                throw new IllegalArgumentException("A craft intent needs its full owner context and matching world/payload.");
            }
        }
        Task state(State next,String proof) { return new Task(id,world,identity,actor,owner,ownerTask,context,key,recipe,crafts,table,next,proof); }
    }
    /** Only a newly persisted intent may make its first external submission in this running process. */
    record Prepared(Task task,boolean newlyPersisted) { }

    private final VillagerDatabase database;
    private final Logger logger;
    private final Map<UUID,Task> tasks=new LinkedHashMap<>();
    private boolean readable;
    private boolean warned;

    VillagerCraftTasks(final VillagerDatabase database,final Logger logger) {
        this.database=database;this.logger=Objects.requireNonNull(logger);
        if(database==null) { this.readable=true;return; }
        try {
            final var loaded=database.read(connection->{
                final Map<UUID,Task> found=new LinkedHashMap<>();
                try(var query=connection.prepareStatement("SELECT task_id,world_id,identity_id,actor_id,owner,owner_task,context,payload,state,evidence FROM craft_tasks");var row=query.executeQuery()) {
                    while(row.next()) {
                        final var task=decode(UUID.fromString(row.getString(1)),UUID.fromString(row.getString(2)),UUID.fromString(row.getString(3)),
                            new ActorId(UUID.fromString(row.getString(4))),row.getString(5),UUID.fromString(row.getString(6)),row.getString(7),row.getBytes(8),State.valueOf(row.getString(9)),row.getString(10));
                        final var receipt=VillagerCraftEvidence.decode(task.evidence());
                        if(task.state()==State.OBSERVED && receipt.isEmpty() || task.evidence().startsWith("receipt:") && receipt.isEmpty()) {
                            throw new IOException("Unreadable persisted craft completion evidence.");
                        }
                        if(receipt.isPresent() && (!receipt.orElseThrow().actor().equals(task.actor()) || !receipt.orElseThrow().recipe().equals(task.recipe())
                            || receipt.orElseThrow().crafted()!=task.crafts() || !receipt.orElseThrow().craft().equals(
                                ai.epic.core.api.inventory.CraftRequestId.forSubmission(ai.epic.villagers.subject.VillagerOwnership.PLUGIN_KEY,task.key()).value()))) {
                            throw new IOException("Persisted craft receipt does not fit its original intent.");
                        }
                        found.put(task.id(),task);
                    }
                }
                return found;
            });
            this.tasks.putAll(loaded);this.readable=true;
        } catch(IOException|RuntimeException failure) { this.warning("Craft-task evidence is unreadable; new craft submission is disabled: "+failure.getMessage()); }
    }

    boolean readable() { return this.readable; }
    List<Task> all() { return List.copyOf(this.tasks.values()); }
    List<Task> pending() { return this.tasks.values().stream().filter(task->task.state()!=State.ACKNOWLEDGED).toList(); }
    Optional<Task> get(final UUID id) { return Optional.ofNullable(this.tasks.get(id)); }

    Optional<Prepared> prepare(final UUID world,final UUID identity,final ActorId actor,final String owner,final UUID ownerTask,final String context,
        final RecipeKey recipe,final int crafts,final Optional<WorldPosition> table) {
        if(!this.readable) { return Optional.empty(); }
        final var pending=this.pending().stream().filter(task->task.actor().equals(actor)).toList();
        if(!pending.isEmpty()) {
            if(pending.size()!=1) { this.warning("Multiple unresolved craft intents for "+identity+"; no new submission.");return Optional.empty(); }
            final var task=pending.getFirst();
            if(task.identity().equals(identity) && task.world().equals(world) && task.owner().equals(owner) && task.ownerTask().equals(ownerTask) && task.context().equals(context) && task.recipe().equals(recipe)
                && task.crafts()==crafts && task.table().equals(table)) { return Optional.of(new Prepared(task,false)); }
            // A different owner-selected task may replace a PROVEN unadmitted old intent, never uncertain work.
            if(task.state()!=State.REFUSED || !this.state(task.id(),State.ACKNOWLEDGED,task.evidence())) { return Optional.empty(); }
        }
        final var id=UUID.randomUUID();
        final var task=new Task(id,world,identity,actor,owner,ownerTask,context,new SubmissionKey("villagers/craft/"+id),recipe,crafts,table,
            State.PREPARED,"Full logical task and directed payload saved before first submission.");
        return this.save(task) ? Optional.of(new Prepared(task,true)) : Optional.empty();
    }

    boolean state(final UUID id,final State next,final String evidence) {
        final var task=this.tasks.get(id);
        if(!this.readable || task==null || task.state()==State.ACKNOWLEDGED) { return false; }
        if(next!=task.state() && !switch(task.state()) {
            case PREPARED -> Set.of(State.REFUSED,State.DISPATCHED,State.OBSERVED,State.FAILED,State.REVIEW_REQUIRED).contains(next);
            case REFUSED -> next==State.PREPARED || next==State.ACKNOWLEDGED;
            case DISPATCHED,REVIEW_REQUIRED -> Set.of(State.OBSERVED,State.FAILED,State.REVIEW_REQUIRED).contains(next);
            case OBSERVED,FAILED -> next==State.ACKNOWLEDGED;
            case ACKNOWLEDGED -> false;
        }) { return false; }
        return this.save(task.state(next,next==State.ACKNOWLEDGED ? task.evidence() : evidence));
    }

    private boolean save(final Task task) {
        try {
            if(this.database!=null) {
                final byte[] payload=encode(task);
                this.database.writeDurable(connection->{
                    try(var insert=connection.prepareStatement("INSERT INTO craft_tasks(task_id,world_id,identity_id,actor_id,owner,owner_task,context,payload,state,evidence)"
                        +" VALUES(?,?,?,?,?,?,?,?,?,?) ON CONFLICT(task_id) DO UPDATE SET state=excluded.state,evidence=excluded.evidence")) {
                        insert.setString(1,task.id().toString());insert.setString(2,task.world().toString());insert.setString(3,task.identity().toString());
                        insert.setString(4,task.actor().value().toString());insert.setString(5,task.owner());insert.setString(6,task.ownerTask().toString());insert.setString(7,task.context());
                        insert.setBytes(8,payload);insert.setString(9,task.state().name());insert.setString(10,task.evidence());insert.executeUpdate();
                    }
                });
            }
            this.tasks.put(task.id(),task);return true;
        } catch(IOException failure) { this.warning("Craft intent was not durably written; no new physical submission: "+failure.getMessage());return false; }
    }

    private void warning(final String message) { if(!this.warned) { this.warned=true;this.logger.warning(message); } }

    private static byte[] encode(final Task task) throws IOException {
        final var p=new Properties();p.setProperty("key",task.key().value());p.setProperty("recipe",task.recipe().value());p.setProperty("crafts",Integer.toString(task.crafts()));
        task.table().ifPresent(at->{
            p.setProperty("world-key",at.worldKey());p.setProperty("x",Double.toString(at.x()));p.setProperty("y",Double.toString(at.y()));
            p.setProperty("z",Double.toString(at.z()));p.setProperty("yaw",Float.toString(at.yaw()));p.setProperty("pitch",Float.toString(at.pitch()));
        });
        final var bytes=new ByteArrayOutputStream();p.store(bytes,"Exact directed craft payload");return bytes.toByteArray();
    }

    private static Task decode(final UUID id,final UUID world,final UUID identity,final ActorId actor,final String owner,final UUID ownerTask,final String context,
        final byte[] payload,final State state,final String evidence) throws IOException {
        final var p=new Properties();p.load(new ByteArrayInputStream(payload));
        final var at=p.containsKey("world-key") ? Optional.of(new WorldPosition(world,p.getProperty("world-key"),
            Double.parseDouble(p.getProperty("x")),Double.parseDouble(p.getProperty("y")),Double.parseDouble(p.getProperty("z")),
            Float.parseFloat(p.getProperty("yaw")),Float.parseFloat(p.getProperty("pitch")))) : Optional.<WorldPosition>empty();
        return new Task(id,world,identity,actor,owner,ownerTask,context,new SubmissionKey(p.getProperty("key")),new RecipeKey(p.getProperty("recipe")),
            Integer.parseInt(p.getProperty("crafts")),at,state,evidence);
    }
}
