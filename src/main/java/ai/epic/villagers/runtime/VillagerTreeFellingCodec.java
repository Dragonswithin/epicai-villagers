package ai.epic.villagers.runtime;

import ai.epic.core.api.PluginKey;
import ai.epic.core.api.SubmissionKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.OwnerKey;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.*;
import java.io.*;
import java.time.Instant;
import java.util.*;

/** Versioned lossless logical context; provider receipt bytes have their own opaque, hash-checked storage. */
final class VillagerTreeFellingCodec {
    private VillagerTreeFellingCodec(){ }
    static byte[] encode(VillagerTreeFellingIntent t)throws IOException {
        var bytes=new ByteArrayOutputStream();try(var out=new DataOutputStream(bytes)) {
            out.writeInt(1);uuid(out,t.task());out.writeUTF(t.key().value());uuid(out,t.identity());uuid(out,t.actor().value());uuid(out,t.body());out.writeUTF(t.village());
            var topology=t.topology();uuid(out,topology.world());out.writeUTF(topology.worldKey());cells(out,topology.logs());roots(out,topology.roots());
            cells(out,topology.rootSupportUnknown());cells(out,topology.missing());cells(out,topology.savedOnly());out.writeBoolean(topology.canopyHint());
            root(out,t.selected());cell(out,t.base());
            var retained=t.retained().stream().sorted(Comparator.comparing(k->k.root().first(),VillagerTreeBaseSurvey.ORDER)).toList();out.writeInt(retained.size());
            for(var key:retained){uuid(out,key.world());out.writeUTF(key.worldKey());root(out,key.root());}
            out.writeUTF(t.replant().reason());out.writeUTF(t.replant().item().map(ItemKey::value).orElse(""));cells(out,t.replant().positions());
            var auth=t.authorization();out.writeUTF(auth.submitter().value());out.writeUTF(auth.ownerKey().namespace());out.writeUTF(auth.ownerKey().value());
            var kinds=auth.allowedKinds().stream().sorted().toList();out.writeInt(kinds.size());for(var kind:kinds){out.writeUTF(kind.name());}
            out.writeUTF(auth.purposeCode());out.writeLong(auth.expiresAt().getEpochSecond());out.writeInt(auth.expiresAt().getNano());
        }return bytes.toByteArray();
    }
    static VillagerTreeFellingIntent decode(byte[] bytes)throws IOException {
        try(var in=new DataInputStream(new ByteArrayInputStream(bytes))) {
            if(in.readInt()!=1){throw new IOException("Unknown tree owner payload version.");}
            var task=uuid(in);var key=new SubmissionKey(in.readUTF());var identity=uuid(in);var actor=new ActorId(uuid(in));var body=uuid(in);var village=in.readUTF();
            var world=uuid(in);var worldKey=in.readUTF();var logs=cells(in);var roots=roots(in);var support=cells(in);var missing=cells(in);var saved=cells(in);var canopy=in.readBoolean();
            var topology=new VillagerTreeBaseSurvey.Topology(world,worldKey,logs,roots,support,missing,saved,canopy);
            var chosen=root(in);var base=cell(in);final Set<VillagerTreeBasePolicy.Key> retained=new HashSet<>();
            int count=count(in,1);for(int n=0;n<count;n++){if(!retained.add(new VillagerTreeBasePolicy.Key(uuid(in),in.readUTF(),root(in)))){throw new IOException("Repeated retained root.");}}
            var reason=in.readUTF();var item=in.readUTF();var replant=new VillagerTreeBasePolicy.Replant(reason,item.isEmpty()?Optional.empty():Optional.of(new ItemKey(item)),cells(in));
            var plugin=new PluginKey(in.readUTF());var owner=new OwnerKey(in.readUTF(),in.readUTF());final Set<WorldActionKind> kinds=new HashSet<>();
            count=count(in,2);for(int n=0;n<count;n++){if(!kinds.add(WorldActionKind.valueOf(in.readUTF()))){throw new IOException("Repeated authorization kind.");}}
            var auth=new WorldActionAuthorization(plugin,owner,kinds,in.readUTF(),Instant.ofEpochSecond(in.readLong(),in.readInt()));
            if(in.available()!=0){throw new IOException("Unexpected tree owner payload suffix.");}
            return new VillagerTreeFellingIntent(task,key,identity,actor,body,village,topology,chosen,base,retained,replant,auth);
        }catch(RuntimeException malformed){throw new IOException("Invalid tree owner payload.",malformed);}
    }
    private static void uuid(DataOutputStream out,UUID id)throws IOException{out.writeLong(id.getMostSignificantBits());out.writeLong(id.getLeastSignificantBits());}
    private static UUID uuid(DataInputStream in)throws IOException{return new UUID(in.readLong(),in.readLong());}
    private static void cell(DataOutputStream out,BlockCoordinate cell)throws IOException{out.writeInt(cell.x());out.writeInt(cell.y());out.writeInt(cell.z());}
    private static BlockCoordinate cell(DataInputStream in)throws IOException{return new BlockCoordinate(in.readInt(),in.readInt(),in.readInt());}
    private static void cells(DataOutputStream out,Collection<BlockCoordinate> cells)throws IOException {
        out.writeInt(cells.size());for(var cell:cells.stream().sorted(VillagerTreeBaseSurvey.ORDER).toList()){cell(out,cell);}
    }
    private static Set<BlockCoordinate> cells(DataInputStream in)throws IOException {
        int count=count(in,12);final Set<BlockCoordinate> cells=new HashSet<>();for(int n=0;n<count;n++){if(!cells.add(cell(in))){throw new IOException("Repeated root/evidence cell.");}}return Set.copyOf(cells);
    }
    private static void root(DataOutputStream out,VillagerTreeBaseSurvey.Root root)throws IOException{out.writeUTF(root.log());out.writeUTF(root.shape().name());cells(out,root.bases());}
    private static VillagerTreeBaseSurvey.Root root(DataInputStream in)throws IOException{var log=in.readUTF();var shape=VillagerTreeBaseSurvey.Shape.valueOf(in.readUTF());return new VillagerTreeBaseSurvey.Root(log,cells(in),shape);}
    private static void roots(DataOutputStream out,List<VillagerTreeBaseSurvey.Root> roots)throws IOException{out.writeInt(roots.size());for(var r:roots){root(out,r);}}
    private static List<VillagerTreeBaseSurvey.Root> roots(DataInputStream in)throws IOException{int count=count(in,1);var roots=new ArrayList<VillagerTreeBaseSurvey.Root>();for(int n=0;n<count;n++){var root=root(in);if(roots.contains(root)){throw new IOException("Repeated topology root.");}roots.add(root);}return List.copyOf(roots);}
    /** No tree-size policy cap: a count can consume only bytes actually present in the durable payload. */
    private static int count(DataInputStream in,int minimumBytes)throws IOException{int count=in.readInt();if(count<0||count>in.available()/minimumBytes){throw new IOException("Invalid tree payload count.");}return count;}
}
