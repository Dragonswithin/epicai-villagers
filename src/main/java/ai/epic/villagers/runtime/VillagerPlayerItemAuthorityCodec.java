package ai.epic.villagers.runtime;

import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

/** Canonical original owner context, with corruption/bounds refusal, never a native inventory codec. */
final class VillagerPlayerItemAuthorityCodec {
    private VillagerPlayerItemAuthorityCodec(){ }
    static byte[] encode(VillagerPlayerItemAuthority.Intent intent)throws IOException {
        final var bytes=new ByteArrayOutputStream();try(var out=new DataOutputStream(bytes)) {
            out.writeInt(1);uuid(out,intent.offer());out.writeUTF(intent.holder().value());uuid(out,intent.actor().value());
            uuid(out,intent.character());uuid(out,intent.body());uuid(out,intent.world());out.writeUTF(intent.worldKey());
            uuid(out,intent.player());out.writeUTF(intent.act().name());out.writeLong(intent.expiresAt().getEpochSecond());
            out.writeInt(intent.expiresAt().getNano());byte[] terms=intent.exactTerms().getBytes(StandardCharsets.UTF_8);
            out.writeInt(terms.length);out.write(terms);
        }return bytes.toByteArray();
    }
    static VillagerPlayerItemAuthority.Intent decode(byte[] bytes,String hash)throws IOException {
        if(bytes==null||bytes.length>270000||!hash(bytes).equals(hash)){throw new IOException("Unreadable authorisation payload hash/bounds.");}
        try(var in=new DataInputStream(new ByteArrayInputStream(bytes))) {
            if(in.readInt()!=1){throw new IOException("Unknown authorisation codec.");}
            final var offer=uuid(in);final var holder=new PluginKey(in.readUTF());final var actor=new ActorId(uuid(in));
            final var character=uuid(in);final var body=uuid(in);final var world=uuid(in);final var key=in.readUTF();
            final var player=uuid(in);final var act=VillagerPlayerItemAuthority.Act.valueOf(in.readUTF());
            final var expiry=Instant.ofEpochSecond(in.readLong(),in.readInt());final int length=in.readInt();
            if(length<1||length>262144||length>in.available()){throw new IOException("Invalid exact terms length.");}
            final byte[] terms=in.readNBytes(length);if(in.available()!=0){throw new IOException("Unknown authorisation suffix.");}
            final var intent=new VillagerPlayerItemAuthority.Intent(offer,holder,actor,character,body,world,key,player,act,expiry,
                new String(terms,StandardCharsets.UTF_8));
            if(!java.util.Arrays.equals(bytes,encode(intent))){throw new IOException("Non-canonical authorisation bytes.");}
            return intent;
        }catch(RuntimeException malformed){throw new IOException("Invalid authorisation context.",malformed);}
    }
    static String hash(byte[] bytes){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}}
    private static void uuid(DataOutputStream out,UUID id)throws IOException{out.writeLong(id.getMostSignificantBits());out.writeLong(id.getLeastSignificantBits());}
    private static UUID uuid(DataInputStream in)throws IOException{return new UUID(in.readLong(),in.readLong());}
}
