package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.control.ControlRequestId;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.util.*;

/** Saves the exact rider incarnation/target before boarding; no ownership or historical outcome is inferred. */
final class VillagerMountAttempts {
    record Attempt(ActorId actor,UUID identity,UUID world,UUID target,UUID body,Optional<ControlRequestId> request,
        boolean stopping,boolean dismounting) {
        Attempt {
            Objects.requireNonNull(actor);Objects.requireNonNull(identity);Objects.requireNonNull(world);Objects.requireNonNull(target);
            Objects.requireNonNull(body);Objects.requireNonNull(request);
        }
        Attempt request(ControlRequestId request,boolean dismount) { return new Attempt(actor,identity,world,target,body,Optional.of(request),false,dismount); }
        Attempt stop() { return new Attempt(actor,identity,world,target,body,request,true,dismounting); }
        Attempt beforeDismount() { return new Attempt(actor,identity,world,target,body,Optional.empty(),false,false); }
    }
    private final VillagerDatabase database;
    VillagerMountAttempts(VillagerDatabase database) { this.database=Objects.requireNonNull(database); }
    List<Attempt> load() throws IOException {
        try {
            return this.database.read(c->{
                final List<Attempt> found=new ArrayList<>();
                try(var query=c.prepareStatement("SELECT actor_id,identity_id,world_id,target_id,body_id,request_id,stopping,dismounting FROM mount_attempts");var row=query.executeQuery()) {
                    while(row.next()) { final var request=row.getString(6);
                        found.add(new Attempt(new ActorId(UUID.fromString(row.getString(1))),UUID.fromString(row.getString(2)),UUID.fromString(row.getString(3)),
                            UUID.fromString(row.getString(4)),UUID.fromString(row.getString(5)),request.isEmpty()?Optional.empty():Optional.of(new ControlRequestId(UUID.fromString(request))),row.getInt(7)!=0,row.getInt(8)!=0));
                    }
                }return List.copyOf(found);
            });
        }catch(RuntimeException malformed) { throw new IOException("Malformed mount attempt; boarding disabled.",malformed); }
    }
    void save(Attempt attempt) throws IOException {
        this.database.writeDurable(c->{
            try(var write=c.prepareStatement("INSERT INTO mount_attempts VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(actor_id) DO UPDATE SET "
                +"identity_id=excluded.identity_id,world_id=excluded.world_id,target_id=excluded.target_id,body_id=excluded.body_id,request_id=excluded.request_id,stopping=excluded.stopping,dismounting=excluded.dismounting")) {
                write.setString(1,attempt.actor().value().toString());write.setString(2,attempt.identity().toString());write.setString(3,attempt.world().toString());
                write.setString(4,attempt.target().toString());write.setString(5,attempt.body().toString());write.setString(6,attempt.request().map(id->id.value().toString()).orElse(""));
                write.setInt(7,attempt.stopping()?1:0);write.setInt(8,attempt.dismounting()?1:0);write.executeUpdate();
            }
        });
    }
    void clear(ActorId actor) throws IOException {
        this.database.writeDurable(c->{try(var delete=c.prepareStatement("DELETE FROM mount_attempts WHERE actor_id=?")){delete.setString(1,actor.value().toString());delete.executeUpdate();}});
    }
}
