package ai.epic.villagers.runtime;

import ai.epic.core.api.*;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.navigation.*;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.*;
import java.time.Instant;
import java.util.*;

/** Original material-bearing navigation intents. They are not resumable navigation or stock evidence. */
final class VillagerCarriedBoatTasks {
    enum State { PREPARED, REFUSED, SUBMITTED, REVIEW_REQUIRED, CLOSED }
    record Task(UUID owner,UUID identity,UUID body,UUID world,NavigationRequest request,CarriedBoatPermission permission,
        State state,Optional<NavigationRequestId> root) {
        Task {
            Objects.requireNonNull(owner);Objects.requireNonNull(identity);Objects.requireNonNull(body);Objects.requireNonNull(world);
            Objects.requireNonNull(request);Objects.requireNonNull(permission);Objects.requireNonNull(state);Objects.requireNonNull(root);
            if(!request.submitter().equals(VillagerOwnership.PLUGIN_KEY)||!request.target().worldId().equals(world)
                ||request.mode()!=NavigationMode.PHYSICAL||request.submissionKey().isEmpty()||request.goalSequence().isPresent()
                ||request.follow().isPresent()||request.routeMutation().isPresent()||!request.avoidanceMask().overrides().isEmpty()
                ||!request.submissionKey().orElseThrow().value().equals("villagers/carried-go-to/"+owner)
                ||!permission.purposeCode().equals("villagers_go_to/"+owner)
                ||state==State.SUBMITTED&&root.isEmpty()) {
                throw new IllegalArgumentException("Carried intent requires the complete plain physical owner request.");
            }
        }
        Task state(State next,Optional<NavigationRequestId> root){return new Task(owner,identity,body,world,request,permission,next,root);}
    }
    record Prepared(Task task,boolean fresh) { }
    private final VillagerDatabase database;
    private final Map<UUID,Task> tasks=new HashMap<>();
    private boolean readable;
    VillagerCarriedBoatTasks(VillagerDatabase database) {
        this.database=Objects.requireNonNull(database);
        try {
            this.tasks.putAll(database.read(c->{
                final Map<UUID,Task> found=new HashMap<>();
                try(var query=c.prepareStatement("SELECT owner_task,identity_id,body_id,world_id,payload,state,root_id,actor_id FROM carried_boat_tasks");var rows=query.executeQuery()) {
                    while(rows.next()) {
                        var task=decode(UUID.fromString(rows.getString(1)),UUID.fromString(rows.getString(2)),UUID.fromString(rows.getString(3)),
                            UUID.fromString(rows.getString(4)),rows.getBytes(5),State.valueOf(rows.getString(6)),
                            rows.getString(7).isEmpty()?Optional.empty():Optional.of(new NavigationRequestId(UUID.fromString(rows.getString(7)))));
                        if(!task.request().actorId().value().toString().equals(rows.getString(8))){throw new IOException("Carried actor metadata differs from original payload.");}
                        found.put(task.owner(),task);
                    }
                }return found;
            }));this.readable=true;
        }catch(IOException|RuntimeException unavailable){this.readable=false;}
    }
    boolean readable(){return this.readable;}
    Optional<Task> get(UUID owner){return Optional.ofNullable(this.tasks.get(owner));}
    List<Task> all(){return List.copyOf(this.tasks.values());}
    boolean blocked(UUID identity,UUID except){return !this.readable||this.tasks.values().stream().anyMatch(t->t.identity().equals(identity)
        &&!t.owner().equals(except)&&t.state()!=State.CLOSED&&t.state()!=State.REFUSED);}
    Optional<Prepared> prepare(UUID owner,UUID identity,UUID body,NavigationRequest request,Instant expires) {
        if(!this.readable){return Optional.empty();}
        var previous=this.tasks.get(owner);if(previous!=null){return Optional.of(new Prepared(previous,false));}
        if(blocked(identity,owner)){return Optional.empty();}
        var key=new SubmissionKey("villagers/carried-go-to/"+owner);
        var task=new Task(owner,identity,body,request.target().worldId(),request.withSubmissionKey(key),
            new CarriedBoatPermission("villagers_go_to/"+owner,expires),State.PREPARED,Optional.empty());
        return save(task)?Optional.of(new Prepared(task,true)):Optional.empty();
    }
    boolean state(UUID owner,State next,Optional<NavigationRequestId> root) {
        var old=this.tasks.get(owner);if(!this.readable||old==null||old.state()==State.CLOSED){return false;}
        if(old.root().isPresent()&&!old.root().equals(root)){return false;}
        if(old.state()==State.REVIEW_REQUIRED&&next!=State.REVIEW_REQUIRED&&next!=State.CLOSED){return false;}
        if(old.state()==State.SUBMITTED&&next==State.REFUSED){return false;}
        return save(old.state(next,root));
    }
    private boolean save(Task task) {
        try {
            byte[] bytes=encode(task);
            database.writeDurable(c->{try(var insert=c.prepareStatement("INSERT INTO carried_boat_tasks(owner_task,identity_id,actor_id,body_id,world_id,payload,state,root_id) VALUES(?,?,?,?,?,?,?,?)"
                +" ON CONFLICT(owner_task) DO UPDATE SET state=excluded.state,root_id=excluded.root_id")) {
                insert.setString(1,task.owner().toString());insert.setString(2,task.identity().toString());insert.setString(3,task.request().actorId().value().toString());
                insert.setString(4,task.body().toString());insert.setString(5,task.world().toString());insert.setBytes(6,bytes);insert.setString(7,task.state().name());
                insert.setString(8,task.root().map(id->id.value().toString()).orElse(""));insert.executeUpdate();
            }});this.tasks.put(task.owner(),task);return true;
        }catch(IOException failure){return false;}
    }
    private static byte[] encode(Task task)throws IOException {
        final var bytes=new ByteArrayOutputStream();try(var out=new DataOutputStream(bytes)) {
            var r=task.request();out.writeInt(1);out.writeUTF(r.actorId().value().toString());out.writeUTF(r.submissionKey().orElseThrow().value());
            var p=r.target();out.writeUTF(p.worldKey());out.writeDouble(p.x());out.writeDouble(p.y());out.writeDouble(p.z());out.writeFloat(p.yaw());out.writeFloat(p.pitch());
            out.writeUTF(r.priority().name());out.writeUTF(r.mode().name());out.writeUTF(r.groundGait().name());var c=r.constraints();
            out.writeBoolean(c.allowDoors());out.writeBoolean(c.allowWater());out.writeBoolean(c.allowNetherPortals());out.writeBoolean(c.allowBlockBreaking());
            out.writeBoolean(c.allowBlockPlacement());out.writeBoolean(c.allowEmergencyTerrainEscape());out.writeDouble(c.maxSafeDropBlocks());out.writeUTF(c.surfaceRoutePreference().name());out.writeBoolean(c.spendFallDamage());
            out.writeDouble(r.arrival().horizontalRadius());out.writeDouble(r.arrival().verticalRadius());out.writeBoolean(r.arrival().requireStableSupport());
            out.writeUTF(task.permission().purposeCode());out.writeLong(task.permission().expiresAt().getEpochSecond());out.writeInt(task.permission().expiresAt().getNano());
        }return bytes.toByteArray();
    }
    private static Task decode(UUID owner,UUID identity,UUID body,UUID world,byte[] bytes,State state,Optional<NavigationRequestId> root)throws IOException {
        try(var in=new DataInputStream(new ByteArrayInputStream(bytes))) {
            if(in.readInt()!=1){throw new IOException("Unsupported carried owner intent schema.");}
            var actor=new ActorId(UUID.fromString(in.readUTF()));var key=new SubmissionKey(in.readUTF());
            var at=new WorldPosition(world,in.readUTF(),in.readDouble(),in.readDouble(),in.readDouble(),in.readFloat(),in.readFloat());
            var priority=NavigationPriority.valueOf(in.readUTF());var mode=NavigationMode.valueOf(in.readUTF());var gait=GroundGait.valueOf(in.readUTF());
            var constraints=new NavigationConstraints(in.readBoolean(),in.readBoolean(),in.readBoolean(),in.readBoolean(),in.readBoolean(),in.readBoolean(),in.readDouble(),SurfaceRoutePreference.valueOf(in.readUTF()),in.readBoolean());
            var arrival=new ArrivalEnvelope(in.readDouble(),in.readDouble(),in.readBoolean());var permission=new CarriedBoatPermission(in.readUTF(),Instant.ofEpochSecond(in.readLong(),in.readInt()));
            if(in.available()!=0){throw new IOException("Unexpected carried intent suffix.");}
            return new Task(owner,identity,body,world,new NavigationRequest(VillagerOwnership.PLUGIN_KEY,actor,at,priority,mode,constraints,arrival,gait).withSubmissionKey(key),permission,state,root);
        }catch(RuntimeException malformed){throw new IOException("Unreadable carried owner intent.",malformed);}
    }
}
