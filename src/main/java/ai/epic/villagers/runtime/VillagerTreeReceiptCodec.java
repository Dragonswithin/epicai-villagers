package ai.epic.villagers.runtime;

import ai.epic.core.api.*;
import ai.epic.core.api.actor.*;
import ai.epic.core.api.inventory.*;
import ai.epic.core.api.world.*;
import java.io.*;
import java.time.Instant;
import java.util.*;

/** Lossless Core20 terminal evidence, including actual tool stacks and native world-drop identities. */
final class VillagerTreeReceiptCodec {
    static final String FORMAT="core-tree-felling/3.20-v1";
    private VillagerTreeReceiptCodec(){ }
    static byte[] encode(TreeFellingReceipt receipt)throws IOException {
        var bytes=new ByteArrayOutputStream();try(var out=new DataOutputStream(bytes)) {
            out.writeInt(1);request(out,receipt.request());uuid(out,receipt.requestId().value());out.writeUTF(receipt.originalBody().namespace());out.writeUTF(receipt.originalBody().value());
            out.writeUTF(receipt.intentFingerprint());out.writeUTF(receipt.planFingerprint());out.writeUTF(receipt.state().name());integer(out,receipt.plannedCells());
            out.writeInt(receipt.cells().size());for(var cell:receipt.cells()) {
                out.writeInt(cell.ordinal());cell(out,cell.cell());out.writeUTF(cell.expectedState());out.writeBoolean(cell.outcome().isPresent());
                if(cell.outcome().isPresent()) {var value=cell.outcome().orElseThrow();out.writeUTF(value.state().name());string(out,value.after());tool(out,value.toolBefore());out.writeBoolean(value.toolAfter().isPresent());if(value.toolAfter().isPresent()){tool(out,value.toolAfter().orElseThrow());}
                    out.writeBoolean(value.nativeBreak().isPresent());if(value.nativeBreak().isPresent()){var nativeValue=value.nativeBreak().orElseThrow();out.writeBoolean(nativeValue.attempted());out.writeByte(nativeValue.nativeReturn().map(b->b?1:0).orElse(-1));
                        out.writeInt(nativeValue.drops().size());for(var drop:nativeValue.drops()){uuid(out,drop.entityId());out.writeUTF(drop.added().name());stack(out,drop.item());}out.writeBoolean(nativeValue.known());out.writeUTF(nativeValue.detail());}
                    out.writeBoolean(value.wearAttempted());out.writeBoolean(value.exhaustionAttempted());out.writeUTF(value.detail());
                }
            }
            out.writeBoolean(receipt.mutationEvidenceComplete());instant(out,receipt.observedAt());
        }return bytes.toByteArray();
    }
    static TreeFellingReceipt decode(byte[] bytes)throws IOException {
        try(var in=new DataInputStream(new ByteArrayInputStream(bytes))) {
            if(in.readInt()!=1){throw new IOException("Unknown Core tree receipt encoding");}
            var request=request(in);var id=new WorldActionRequestId(uuid(in));var body=new ActorProviderKey(in.readUTF(),in.readUTF());var intent=in.readUTF();var plan=in.readUTF();var state=TreeFellingState.valueOf(in.readUTF());var planned=integer(in);
            final List<TreeFellingCellReceipt> cells=new ArrayList<>();int size=count(in,1);
            for(int n=0;n<size;n++){int ordinal=in.readInt();var cell=cell(in);var expected=in.readUTF();Optional<TreeFellingCellReceipt.Outcome> outcome=Optional.empty();
                if(in.readBoolean()){var cellState=TreeFellingCellReceipt.State.valueOf(in.readUTF());var after=string(in);var beforeTool=tool(in);var afterTool=in.readBoolean()?Optional.of(tool(in)):Optional.<TreeFellingCellReceipt.Tool>empty();
                    Optional<TreeFellingCellReceipt.NativeBreak> nativeValue=Optional.empty();if(in.readBoolean()){boolean attempted=in.readBoolean();int result=in.readByte();if(result < -1||result>1){throw new IOException("Invalid native result");}
                        var returned=result==-1?Optional.<Boolean>empty():Optional.of(result==1);final List<TreeFellingCellReceipt.Drop> drops=new ArrayList<>();int dropsSize=count(in,1);
                        for(int d=0;d<dropsSize;d++){drops.add(new TreeFellingCellReceipt.Drop(uuid(in),TreeFellingCellReceipt.Added.valueOf(in.readUTF()),stack(in)));}
                        nativeValue=Optional.of(new TreeFellingCellReceipt.NativeBreak(attempted,returned,drops,in.readBoolean(),in.readUTF()));}
                    outcome=Optional.of(new TreeFellingCellReceipt.Outcome(cellState,after,beforeTool,afterTool,nativeValue,in.readBoolean(),in.readBoolean(),in.readUTF()));}
                cells.add(new TreeFellingCellReceipt(ordinal,cell,expected,outcome));
            }
            var result=new TreeFellingReceipt(request,id,body,intent,plan,state,planned,cells,in.readBoolean(),instant(in));if(in.available()!=0){throw new IOException("Unexpected Core tree receipt suffix");}return result;
        }catch(RuntimeException malformed){throw new IOException("Malformed Core tree receipt",malformed);}
    }
    /** Observation time may change on a new read; no actual effect field is excluded. */
    static boolean sameOutcome(TreeFellingReceipt first,TreeFellingReceipt second) {
        return first.request().equals(second.request())&&first.requestId().equals(second.requestId())&&first.originalBody().equals(second.originalBody())
            &&first.intentFingerprint().equals(second.intentFingerprint())&&first.planFingerprint().equals(second.planFingerprint())&&first.state()==second.state()
            &&first.plannedCells().equals(second.plannedCells())&&first.cells().equals(second.cells())&&first.mutationEvidenceComplete()==second.mutationEvidenceComplete();
    }
    private static void request(DataOutputStream out,TreeFellingRequest r)throws IOException {
        uuid(out,r.actorId().value());out.writeUTF(r.key().value());uuid(out,r.worldId());out.writeUTF(r.worldKey());cell(out,r.base());out.writeUTF(r.expectedBlockKey());cells(out,r.rootAliases());cells(out,r.retainedRoots());
        var auth=r.authorization();out.writeUTF(auth.submitter().value());out.writeUTF(auth.ownerKey().namespace());out.writeUTF(auth.ownerKey().value());out.writeInt(auth.allowedKinds().size());for(var kind:auth.allowedKinds().stream().sorted().toList()){out.writeUTF(kind.name());}out.writeUTF(auth.purposeCode());instant(out,auth.expiresAt());
    }
    private static TreeFellingRequest request(DataInputStream in)throws IOException {
        var actor=new ActorId(uuid(in));var key=new SubmissionKey(in.readUTF());var world=uuid(in);var worldKey=in.readUTF();var base=cell(in);var material=in.readUTF();var aliases=cells(in);var retained=cells(in);
        var plugin=new PluginKey(in.readUTF());var owner=new OwnerKey(in.readUTF(),in.readUTF());final Set<WorldActionKind> kinds=new HashSet<>();int size=count(in,2);for(int n=0;n<size;n++){if(!kinds.add(WorldActionKind.valueOf(in.readUTF()))){throw new IOException("Repeated authorization kind");}}
        return new TreeFellingRequest(actor,key,world,worldKey,base,material,aliases,retained,new WorldActionAuthorization(plugin,owner,kinds,in.readUTF(),instant(in)));
    }
    private static void tool(DataOutputStream out,TreeFellingCellReceipt.Tool tool)throws IOException{out.writeUTF(tool.fingerprint());out.writeLong(tool.checkpoint());stack(out,tool.item());}
    private static TreeFellingCellReceipt.Tool tool(DataInputStream in)throws IOException{return new TreeFellingCellReceipt.Tool(in.readUTF(),in.readLong(),stack(in));}
    private static void stack(DataOutputStream out,Optional<ItemStackSnapshot> item)throws IOException {
        out.writeBoolean(item.isPresent());if(item.isEmpty()){return;}var s=item.orElseThrow();out.writeUTF(s.key().value());out.writeInt(s.amount());out.writeInt(s.maxStackSize());integer(out,s.damage());integer(out,s.maxDamage());out.writeBoolean(s.unbreakable());
        out.writeInt(s.enchantments().size());for(var e:new TreeMap<>(s.enchantments()).entrySet()){out.writeUTF(e.getKey());out.writeInt(e.getValue());}out.writeBoolean(s.detailsComplete());string(out,s.potion());string(out,s.customName());out.writeInt(s.pluginData().size());for(var e:new TreeMap<>(s.pluginData()).entrySet()){out.writeUTF(e.getKey());out.writeUTF(e.getValue());}
    }
    private static Optional<ItemStackSnapshot> stack(DataInputStream in)throws IOException {
        if(!in.readBoolean()){return Optional.empty();}var key=new ItemKey(in.readUTF());int amount=in.readInt(),maximum=in.readInt();var damage=integer(in);var maxDamage=integer(in);boolean unbreakable=in.readBoolean();
        final Map<String,Integer> enchantments=new HashMap<>();int size=count(in,6);for(int n=0;n<size;n++){if(enchantments.put(in.readUTF(),in.readInt())!=null){throw new IOException("Repeated enchantment");}}
        boolean complete=in.readBoolean();var potion=string(in);var name=string(in);final Map<String,String> data=new HashMap<>();size=count(in,4);for(int n=0;n<size;n++){if(data.put(in.readUTF(),in.readUTF())!=null){throw new IOException("Repeated plugin data");}}
        return Optional.of(new ItemStackSnapshot(key,amount,maximum,damage,maxDamage,unbreakable,enchantments,complete,potion,name,data));
    }
    private static void string(DataOutputStream out,Optional<String> value)throws IOException{out.writeBoolean(value.isPresent());if(value.isPresent()){out.writeUTF(value.orElseThrow());}}
    private static Optional<String> string(DataInputStream in)throws IOException{return in.readBoolean()?Optional.of(in.readUTF()):Optional.empty();}
    private static void integer(DataOutputStream out,OptionalInt value)throws IOException{out.writeBoolean(value.isPresent());if(value.isPresent()){out.writeInt(value.getAsInt());}}
    private static OptionalInt integer(DataInputStream in)throws IOException{return in.readBoolean()?OptionalInt.of(in.readInt()):OptionalInt.empty();}
    private static void uuid(DataOutputStream out,UUID value)throws IOException{out.writeLong(value.getMostSignificantBits());out.writeLong(value.getLeastSignificantBits());}
    private static UUID uuid(DataInputStream in)throws IOException{return new UUID(in.readLong(),in.readLong());}
    private static void instant(DataOutputStream out,Instant value)throws IOException{out.writeLong(value.getEpochSecond());out.writeInt(value.getNano());}
    private static Instant instant(DataInputStream in)throws IOException{return Instant.ofEpochSecond(in.readLong(),in.readInt());}
    private static void cell(DataOutputStream out,BlockCoordinate c)throws IOException{out.writeInt(c.x());out.writeInt(c.y());out.writeInt(c.z());}
    private static BlockCoordinate cell(DataInputStream in)throws IOException{return new BlockCoordinate(in.readInt(),in.readInt(),in.readInt());}
    private static void cells(DataOutputStream out,Set<BlockCoordinate> cells)throws IOException{out.writeInt(cells.size());for(var c:cells.stream().sorted(VillagerTreeBaseSurvey.ORDER).toList()){cell(out,c);}}
    private static Set<BlockCoordinate> cells(DataInputStream in)throws IOException{int size=count(in,12);final Set<BlockCoordinate> found=new HashSet<>();for(int n=0;n<size;n++){if(!found.add(cell(in))){throw new IOException("Repeated root");}}return Set.copyOf(found);}
    private static int count(DataInputStream in,int min)throws IOException{int count=in.readInt();if(count<0||count>in.available()/min){throw new IOException("Invalid tree receipt collection size");}return count;}
}
