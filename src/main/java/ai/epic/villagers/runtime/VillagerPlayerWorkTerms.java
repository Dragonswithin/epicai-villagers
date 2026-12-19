package ai.epic.villagers.runtime;

import ai.epic.core.api.PluginKey;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.*;
import java.io.*;
import java.util.*;

/** Full existing commissioned-work intent codec, not a merchant/gift custody or consent API. */
final class VillagerPlayerWorkTerms {
    record Work(VillagerResidentRequest request, List<WorldPosition> targets) {
        Work {
            Objects.requireNonNull(request);targets=List.copyOf(targets);
            final int expected=switch(request.action()) {
                case VillagerRequestAction.Take ignored -> 0;
                case VillagerRequestAction.Hire ignored -> 0;
                case VillagerRequestAction.CraftToOrder ignored -> 0;
                case VillagerRequestAction.Plant ignored -> 1;
                case VillagerRequestAction.Place blocks -> blocks.blocks().amount();
                default -> throw new IllegalArgumentException("Only actual non-goods commissioned requests use chat approval.");
            };
            if(targets.size()!=expected){throw new IllegalArgumentException("The full original work target bill is required.");}
        }
    }
    private VillagerPlayerWorkTerms(){ }

    static VillagerPlayerItemAuthority.Intent bind(UUID offer,Work work,UUID body,UUID world,String worldKey,
        java.time.Instant expiresAt)throws IOException {
        if(work.targets().stream().anyMatch(target->!target.worldId().equals(world)||!target.worldKey().equals(worldKey))) {
            throw new IOException("Original work targets do not belong to the offered body world.");
        }
        final var request=work.request();
        return new VillagerPlayerItemAuthority.Intent(offer,request.holder(),request.actorId(),request.identityId(),body,world,
            worldKey,request.playerId(),VillagerPlayerItemAuthority.Act.CHAT_APPROVAL,expiresAt,encode(work));
    }

    static String encode(Work work)throws IOException {
        final var bytes=new ByteArrayOutputStream();try(var out=new DataOutputStream(bytes)) {
            final var request=work.request();out.writeInt(1);out.writeUTF(request.holder().value());uuid(out,request.actorId().value());
            uuid(out,request.identityId());uuid(out,request.playerId());out.writeInt(request.maxTicks());
            out.writeUTF(request.action().kind().name());
            switch(request.action()) {
                case VillagerRequestAction.Take take -> lines(out,take.items());
                case VillagerRequestAction.Hire hire -> {out.writeUTF(hire.work().name());lines(out,hire.carry());lines(out,hire.playerGives());}
                case VillagerRequestAction.CraftToOrder craft -> {line(out,craft.made());lines(out,craft.playerGives());}
                case VillagerRequestAction.Plant plant -> {out.writeUTF(plant.item().value());lines(out,plant.playerGives());}
                case VillagerRequestAction.Place place -> line(out,place.blocks());
                default -> throw new IOException("Unsupported non-goods work intent.");
            }
            out.writeInt(work.targets().size());for(var target:work.targets()) {
                uuid(out,target.worldId());out.writeUTF(target.worldKey());out.writeDouble(target.x());out.writeDouble(target.y());
                out.writeDouble(target.z());out.writeFloat(target.yaw());out.writeFloat(target.pitch());
            }
        }return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    static Work decode(String encoded)throws IOException {
        if(encoded==null||encoded.length()>65536){throw new IOException("Invalid owner work payload bounds.");}
        try(var in=new DataInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(encoded)))) {
            if(in.readInt()!=1){throw new IOException("Unknown commissioned work codec.");}
            final var holder=new PluginKey(in.readUTF());final var actor=new ActorId(uuid(in));
            final var character=uuid(in);final var player=uuid(in);final int ticks=in.readInt();
            final VillagerRequestAction action=switch(VillagerRequestKind.valueOf(in.readUTF())) {
                case TAKE -> new VillagerRequestAction.Take(lines(in));
                case HIRE -> new VillagerRequestAction.Hire(VillagerHireWork.valueOf(in.readUTF()),lines(in),lines(in));
                case CRAFT_TO_ORDER -> new VillagerRequestAction.CraftToOrder(line(in),lines(in));
                case PLANT -> new VillagerRequestAction.Plant(new ItemKey(in.readUTF()),lines(in));
                case PLACE -> new VillagerRequestAction.Place(line(in));
                default -> throw new IOException("Merchant/gift/unrelated work is not chat authorisation.");
            };
            final int count=in.readInt();if(count<0||count>VillagerRequestAction.MAX_PLACED){throw new IOException("Invalid work target count.");}
            final List<WorldPosition> targets=new ArrayList<>();for(int i=0;i<count;i++) {
                targets.add(new WorldPosition(uuid(in),in.readUTF(),in.readDouble(),in.readDouble(),in.readDouble(),in.readFloat(),in.readFloat()));
            }
            if(in.available()!=0){throw new IOException("Unexpected work intent suffix.");}
            final var work=new Work(new VillagerResidentRequest(holder,actor,character,player,action,ticks),targets);
            if(!encode(work).equals(encoded)){throw new IOException("Non-canonical commissioned work intent.");}
            return work;
        }catch(RuntimeException malformed){throw new IOException("Unreadable commissioned work intent.",malformed);}
    }

    private static void lines(DataOutputStream out,List<ExchangeLine> lines)throws IOException {
        out.writeInt(lines.size());for(var line:lines){line(out,line);}
    }
    private static List<ExchangeLine> lines(DataInputStream in)throws IOException {
        final int count=in.readInt();if(count<0||count>VillagerRequestAction.MAX_LINES){throw new IOException("Invalid item-line count.");}
        final List<ExchangeLine> lines=new ArrayList<>();for(int i=0;i<count;i++){lines.add(line(in));}return lines;
    }
    private static void line(DataOutputStream out,ExchangeLine line)throws IOException{out.writeUTF(line.item().value());out.writeInt(line.amount());}
    private static ExchangeLine line(DataInputStream in)throws IOException{return new ExchangeLine(new ItemKey(in.readUTF()),in.readInt());}
    private static void uuid(DataOutputStream out,UUID id)throws IOException{out.writeLong(id.getMostSignificantBits());out.writeLong(id.getLeastSignificantBits());}
    private static UUID uuid(DataInputStream in)throws IOException{return new UUID(in.readLong(),in.readLong());}
}
