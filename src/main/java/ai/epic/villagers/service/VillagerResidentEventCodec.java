package ai.epic.villagers.service;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.OwnerKey;
import ai.epic.villagers.api.*;
import java.io.*;
import java.time.Instant;
import java.util.*;

/** Exact immutable event evidence, including historical identities; no live-roster reconstruction on replay. */
final class VillagerResidentEventCodec {
    private VillagerResidentEventCodec() { }
    static byte[] encode(VillagerResidentEvent event) throws IOException {
        final var bytes=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(bytes)) {
            out.writeInt(1);out.writeLong(event.sequence());uuid(out,event.sourceId());uuid(out,event.eventId());uuid(out,event.worldId());out.writeUTF(event.kind().name());profile(out,event.resident());
            out.writeBoolean(event.predecessor().isPresent());if(event.predecessor().isPresent()){profile(out,event.predecessor().orElseThrow());}
            out.writeBoolean(event.deathCause().isPresent());if(event.deathCause().isPresent()){out.writeUTF(event.deathCause().orElseThrow());}
            out.writeLong(event.serverTick());out.writeLong(event.occurredAt().getEpochSecond());out.writeInt(event.occurredAt().getNano());
            out.writeBoolean(event.villageMembers().isPresent());
            if(event.villageMembers().isPresent()) {
                out.writeInt(event.villageMembers().orElseThrow().size());
                for(var member:event.villageMembers().orElseThrow()){uuid(out,member.actorId().value());uuid(out,member.characterId());}
            }
        }return bytes.toByteArray();
    }
    static VillagerResidentEvent decode(byte[] payload) throws IOException {
        try(var in=new DataInputStream(new ByteArrayInputStream(payload))) {
            if(in.readInt()!=1) { throw new IOException("Unsupported resident event evidence schema."); }
            final long sequence=in.readLong();final UUID source=uuid(in),id=uuid(in),world=uuid(in);
            final var kind=VillagerResidentEventKind.valueOf(in.readUTF());final var resident=profile(in);
            final var predecessor=in.readBoolean()?Optional.of(profile(in)):Optional.<VillagerResidentProfile>empty();
            final var cause=in.readBoolean()?Optional.of(in.readUTF()):Optional.<String>empty();
            final long tick=in.readLong();final var at=Instant.ofEpochSecond(in.readLong(),in.readInt());
            Optional<List<VillagerEventWitness>> members=Optional.empty();
            if(in.readBoolean()) {
                final int count=in.readInt();if(count<0 || count>VillagerEventService.MAX_EVENT_MEMBERS){throw new IOException("Unbounded historical membership.");}
                final var recorded=new ArrayList<VillagerEventWitness>();
                for(int index=0;index<count;index++){recorded.add(new VillagerEventWitness(new ActorId(uuid(in)),uuid(in)));}
                members=Optional.of(List.copyOf(recorded));
            }
            if(in.available()!=0) { throw new IOException("Unexpected resident event evidence suffix."); }
            return new VillagerResidentEvent(sequence,source,id,world,kind,resident,predecessor,cause,tick,at,members);
        }catch(RuntimeException malformed) { throw new IOException("Malformed resident event evidence.",malformed); }
    }
    static void uuid(DataOutputStream out,UUID id) throws IOException {out.writeLong(id.getMostSignificantBits());out.writeLong(id.getLeastSignificantBits());}
    static UUID uuid(DataInputStream in) throws IOException {return new UUID(in.readLong(),in.readLong());}
    static void profile(DataOutputStream out,VillagerResidentProfile p) throws IOException {
        uuid(out,p.identityId());out.writeUTF(p.identityName());uuid(out,p.actorId().value());out.writeUTF(p.ownerKey().namespace());out.writeUTF(p.ownerKey().value());
        out.writeUTF(p.bedSlotKey());out.writeUTF(p.professionId());out.writeUTF(p.professionDisplayName());out.writeUTF(p.genderId());out.writeUTF(p.scheduleKind().name());
        out.writeUTF(p.villageKey());out.writeLong(p.createdAtMillis());
    }
    static VillagerResidentProfile profile(DataInputStream in) throws IOException {
        return new VillagerResidentProfile(uuid(in),in.readUTF(),new ActorId(uuid(in)),new OwnerKey(in.readUTF(),in.readUTF()),in.readUTF(),in.readUTF(),in.readUTF(),
            in.readUTF(),VillagerScheduleKind.valueOf(in.readUTF()),in.readUTF(),in.readLong());
    }
}
