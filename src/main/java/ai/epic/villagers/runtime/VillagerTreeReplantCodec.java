package ai.epic.villagers.runtime;

import ai.epic.core.api.*;
import ai.epic.core.api.actor.*;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.*;
import ai.epic.villagers.subject.VillagerOwnership;
import java.io.*;
import java.time.Instant;
import java.security.*;
import java.util.*;

/** Lossless fixed-shape native planting requests and complete typed world-action receipts. */
final class VillagerTreeReplantCodec {
    private VillagerTreeReplantCodec(){ }
    static byte[] encode(VillagerTreeReplantSteps.Step step)throws IOException {
        var bytes=new ByteArrayOutputStream();try(var out=new DataOutputStream(bytes)) {
            out.writeInt(1);uuid(out,step.parent());uuid(out,step.fellingCore());uuid(out,step.identity());uuid(out,step.body());out.writeInt(step.ordinal());
            var r=step.request();uuid(out,r.requestId().value());uuid(out,r.actorId().value());position(out,r.target());out.writeUTF(r.carriedItem().orElseThrow().value());out.writeUTF(r.expectedBlockKey());
            out.writeUTF(r.authorization().ownerKey().namespace());out.writeUTF(r.authorization().ownerKey().value());out.writeUTF(r.authorization().purposeCode());instant(out,r.authorization().expiresAt());
            out.writeUTF(step.soil());instant(out,step.preparedAt());
        }return bytes.toByteArray();
    }
    static VillagerTreeReplantSteps.Step decode(byte[] bytes,VillagerTreeReplantSteps.State state,byte[] receipt)throws IOException {
        try(var in=new DataInputStream(new ByteArrayInputStream(bytes))) {
            if(in.readInt()!=1){throw new IOException("Unknown replant intent schema");}
            var parent=uuid(in);var felling=uuid(in);var identity=uuid(in);var body=uuid(in);int ordinal=in.readInt();
            var id=new WorldActionRequestId(uuid(in));var actor=new ActorId(uuid(in));var at=position(in);var seed=new ItemKey(in.readUTF());var before=in.readUTF();
            var owner=new OwnerKey(in.readUTF(),in.readUTF());var auth=new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY,owner,Set.of(WorldActionKind.PLACE_BLOCK),in.readUTF(),instant(in));
            var request=new WorldActionRequest(id,actor,WorldActionKind.PLACE_BLOCK,at,Optional.of(seed),before,auth,MutationConstraints.strictSingleBlock(),true,Optional.empty(),Optional.empty(),Optional.of(BlockSide.DOWN),Optional.empty());
            var soil=in.readUTF();var prepared=instant(in);if(in.available()!=0){throw new IOException("Unexpected replant payload suffix");}
            return new VillagerTreeReplantSteps.Step(parent,felling,identity,body,ordinal,request,soil,prepared,state,receipt==null?Optional.empty():Optional.of(readReceipt(receipt)));
        }catch(RuntimeException malformed){throw new IOException("Invalid replant intent",malformed);}
    }
    static byte[] receipt(WorldActionReceipt receipt)throws IOException {
        var bytes=new ByteArrayOutputStream();try(var out=new DataOutputStream(bytes)) {
            out.writeInt(1);uuid(out,receipt.requestId().value());uuid(out,receipt.actorId().value());out.writeUTF(receipt.kind().name());position(out,receipt.target());
            out.writeUTF(receipt.beforeBlockKey());out.writeUTF(receipt.afterBlockKey());out.writeInt(receipt.inventoryDelta().size());
            for(var entry:receipt.inventoryDelta().entrySet().stream().sorted(Comparator.comparing(e->e.getKey().value())).toList()){out.writeUTF(entry.getKey().value());out.writeInt(entry.getValue());}
            out.writeUTF(receipt.attributionId());instant(out,receipt.committedAt());
        }return bytes.toByteArray();
    }
    private static WorldActionReceipt readReceipt(byte[] bytes)throws IOException {
        try(var in=new DataInputStream(new ByteArrayInputStream(bytes))) {
            if(in.readInt()!=1){throw new IOException("Unknown native receipt encoding");}
            var id=new WorldActionRequestId(uuid(in));var actor=new ActorId(uuid(in));var kind=WorldActionKind.valueOf(in.readUTF());var at=position(in);var before=in.readUTF();var after=in.readUTF();
            int count=in.readInt();if(count<0||count>in.available()/6){throw new IOException("Invalid native delta count");}
            final Map<ItemKey,Integer> delta=new HashMap<>();for(int n=0;n<count;n++){if(delta.put(new ItemKey(in.readUTF()),in.readInt())!=null){throw new IOException("Repeated native item delta");}}
            var attribution=in.readUTF();var committed=instant(in);if(in.available()!=0){throw new IOException("Unexpected native receipt suffix");}
            return new WorldActionReceipt(id,actor,kind,at,before,after,delta,attribution,committed);
        }catch(RuntimeException malformed){throw new IOException("Invalid native planting receipt",malformed);}
    }
    static String hash(byte[] bytes){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}}
    private static void position(DataOutputStream out,WorldPosition p)throws IOException{uuid(out,p.worldId());out.writeUTF(p.worldKey());out.writeDouble(p.x());out.writeDouble(p.y());out.writeDouble(p.z());out.writeFloat(p.yaw());out.writeFloat(p.pitch());}
    private static WorldPosition position(DataInputStream in)throws IOException{return new WorldPosition(uuid(in),in.readUTF(),in.readDouble(),in.readDouble(),in.readDouble(),in.readFloat(),in.readFloat());}
    private static void uuid(DataOutputStream out,UUID id)throws IOException{out.writeLong(id.getMostSignificantBits());out.writeLong(id.getLeastSignificantBits());}
    private static UUID uuid(DataInputStream in)throws IOException{return new UUID(in.readLong(),in.readLong());}
    private static void instant(DataOutputStream out,Instant at)throws IOException{out.writeLong(at.getEpochSecond());out.writeInt(at.getNano());}
    private static Instant instant(DataInputStream in)throws IOException{return Instant.ofEpochSecond(in.readLong(),in.readInt());}
}
