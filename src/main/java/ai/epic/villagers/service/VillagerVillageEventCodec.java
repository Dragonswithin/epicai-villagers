package ai.epic.villagers.service;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.*;
import java.io.*;
import java.time.Instant;
import java.util.*;
import static ai.epic.villagers.service.VillagerResidentEventCodec.uuid;
import static ai.epic.villagers.service.VillagerResidentEventCodec.profile;

/** Exact bounded delivery evidence; decoding never consults today's roster or village. */
final class VillagerVillageEventCodec {
    private VillagerVillageEventCodec() { }
    static byte[] encode(VillagerVillageEvent event) throws IOException {
        final var bytes=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(bytes)) {
            out.writeInt(1);out.writeLong(event.sequence());uuid(out,event.sourceId());uuid(out,event.eventId());uuid(out,event.worldId());
            out.writeUTF(event.kind().name());out.writeUTF(event.villageKey());out.writeBoolean(event.raid());
            out.writeBoolean(event.place().isPresent());if(event.place().isPresent()){place(out,event.place().orElseThrow());}
            out.writeLong(event.serverTick());out.writeLong(event.occurredAt().getEpochSecond());out.writeInt(event.occurredAt().getNano());
            text(out,event.name());
            out.writeBoolean(event.visit().isPresent());if(event.visit().isPresent()){visit(out,event.visit().orElseThrow());}
            out.writeBoolean(event.kill().isPresent());if(event.kill().isPresent()) {
                var kill=event.kill().orElseThrow();uuid(out,kill.identityId());out.writeUTF(kill.entityTypeKey());uuid(out,kill.worldId());
                out.writeDouble(kill.x());out.writeDouble(kill.y());out.writeDouble(kill.z());
            }
            out.writeBoolean(event.villageMembers().isPresent());if(event.villageMembers().isPresent()) {
                out.writeInt(event.villageMembers().orElseThrow().size());
                for(var member:event.villageMembers().orElseThrow()){uuid(out,member.actorId().value());uuid(out,member.characterId());}
            }
            out.writeBoolean(event.killerProfile().isPresent());if(event.killerProfile().isPresent()){profile(out,event.killerProfile().orElseThrow());}
        }return bytes.toByteArray();
    }
    static VillagerVillageEvent decode(byte[] payload) throws IOException {
        try(var in=new DataInputStream(new ByteArrayInputStream(payload))) {
            if(in.readInt()!=1){throw new IOException("Unsupported village publication schema.");}
            final long sequence=in.readLong();final UUID source=uuid(in),id=uuid(in),world=uuid(in);
            final var kind=VillagerVillageEventKind.valueOf(in.readUTF());final String village=in.readUTF();final boolean raid=in.readBoolean();
            final Optional<VillagerVillagePlace> place=in.readBoolean()?Optional.of(place(in)):Optional.empty();
            final long tick=in.readLong();final var at=Instant.ofEpochSecond(in.readLong(),in.readInt());final var name=text(in);
            final Optional<VillagerVisit> visit=in.readBoolean()?Optional.of(visit(in)):Optional.empty();
            final Optional<VillagerKill> kill=in.readBoolean()?Optional.of(new VillagerKill(uuid(in),in.readUTF(),uuid(in),in.readDouble(),in.readDouble(),in.readDouble())):Optional.empty();
            Optional<List<VillagerEventWitness>> members=Optional.empty();
            if(in.readBoolean()) {
                int count=count(in,VillagerEventService.MAX_EVENT_MEMBERS);final var retained=new ArrayList<VillagerEventWitness>();
                for(int i=0;i<count;i++){retained.add(new VillagerEventWitness(new ActorId(uuid(in)),uuid(in)));}members=Optional.of(retained);
            }
            final Optional<VillagerResidentProfile> killer=in.readBoolean()?Optional.of(profile(in)):Optional.empty();
            if(in.available()!=0){throw new IOException("Unexpected village publication suffix.");}
            return new VillagerVillageEvent(sequence,source,id,world,kind,village,raid,place,tick,at,name,visit,kill,members,killer);
        }catch(RuntimeException malformed){throw new IOException("Malformed village publication evidence.",malformed);}
    }
    private static void place(DataOutputStream out,VillagerVillagePlace value) throws IOException {
        out.writeUTF(value.kind().name());var p=value.position();uuid(out,p.worldId());out.writeUTF(p.worldKey());
        out.writeDouble(p.x());out.writeDouble(p.y());out.writeDouble(p.z());out.writeFloat(p.yaw());out.writeFloat(p.pitch());
        out.writeUTF(value.label());out.writeBoolean(value.ownerIdentityId().isPresent());if(value.ownerIdentityId().isPresent()){uuid(out,value.ownerIdentityId().orElseThrow());}
    }
    private static VillagerVillagePlace place(DataInputStream in) throws IOException {
        var kind=VillagerVillageFeatureKind.valueOf(in.readUTF());var p=new WorldPosition(uuid(in),in.readUTF(),in.readDouble(),in.readDouble(),in.readDouble(),in.readFloat(),in.readFloat());
        return new VillagerVillagePlace(kind,p,in.readUTF(),in.readBoolean()?Optional.of(uuid(in)):Optional.empty());
    }
    private static void visit(DataOutputStream out,VillagerVisit value) throws IOException {
        uuid(out,value.visitId().value());uuid(out,value.trader().actorId().value());uuid(out,value.trader().identityId());
        out.writeUTF(value.homeVillage());out.writeUTF(value.hostVillage());out.writeUTF(value.state().name());
        if(value.carried().size()>1024 || value.wanted().size()>1024){throw new IOException("Unbounded retained visit.");}
        out.writeInt(value.carried().size());for(var line:value.carried()){out.writeUTF(line.item().value());out.writeInt(line.amount());}
        out.writeInt(value.wanted().size());for(var item:value.wanted()){out.writeUTF(item.value());}
        out.writeLong(value.startedTick());number(out,value.arrivedTick());number(out,value.endedTick());text(out,value.outcome());
    }
    private static VillagerVisit visit(DataInputStream in) throws IOException {
        var id=new VillagerVisitId(uuid(in));var trader=new VillagerEncounterParty(new ActorId(uuid(in)),uuid(in));
        String home=in.readUTF(),host=in.readUTF();var state=VillagerVisitState.valueOf(in.readUTF());
        int carried=count(in,1024);var lines=new ArrayList<ExchangeLine>();for(int i=0;i<carried;i++){lines.add(new ExchangeLine(new ItemKey(in.readUTF()),in.readInt()));}
        int wanted=count(in,1024);var items=new ArrayList<ItemKey>();for(int i=0;i<wanted;i++){items.add(new ItemKey(in.readUTF()));}
        return new VillagerVisit(id,trader,home,host,state,lines,items,in.readLong(),number(in),number(in),text(in));
    }
    private static int count(DataInputStream in,int max) throws IOException {int n=in.readInt();if(n<0||n>max){throw new IOException("Unbounded village publication collection.");}return n;}
    private static void text(DataOutputStream out,Optional<String> value)throws IOException{out.writeBoolean(value.isPresent());if(value.isPresent()){out.writeUTF(value.orElseThrow());}}
    private static Optional<String> text(DataInputStream in)throws IOException{return in.readBoolean()?Optional.of(in.readUTF()):Optional.empty();}
    private static void number(DataOutputStream out,Optional<Long> value)throws IOException{out.writeBoolean(value.isPresent());if(value.isPresent()){out.writeLong(value.orElseThrow());}}
    private static Optional<Long> number(DataInputStream in)throws IOException{return in.readBoolean()?Optional.of(in.readLong()):Optional.empty();}
}
