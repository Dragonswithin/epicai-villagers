package ai.epic.villagers.runtime;

import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.villagers.api.*;
import java.io.*;
import java.time.Instant;
import java.util.*;

/**
 * Owner recipe/session terms, not native window permission. Native output components/stack limit,
 * exact deposited inputs/cursor and returns remain Core's custody boundary. No hidden player
 * inventory read is needed to choose or rejudge these terms.
 */
final class VillagerMerchantTerms {
    static final String JUDGED = "merchant_terms_judged";
    record Recipe(List<ExchangeLine> inputs,ExchangeLine output) {
        Recipe { inputs=List.copyOf(inputs);Objects.requireNonNull(output);
            if(inputs.isEmpty()||inputs.size()>2){throw new IllegalArgumentException("A standard merchant has one or two input types.");} }
    }
    record Judgement(Optional<Recipe> recipe,String code) { }
    private VillagerMerchantTerms(){ }

    /** Same exact proposal, fresh owner quote; no repricing, splitting into uses, or invented bundled output. */
    static Judgement judge(VillagerResidentRequest request,VillagerTradeQuote quote) {
        if(!(request.action() instanceof VillagerRequestAction.Trade||request.action() instanceof VillagerRequestAction.SellFromStore)) {
            return no("not_merchant_goods");
        }
        if(!request.actorId().equals(quote.actorId())||!request.identityId().equals(quote.identityId())||!request.playerId().equals(quote.playerId())) {
            return no("merchant_quote_identity_changed");
        }
        try {
            final var inputs=merge(VillagerRequestPolicy.playerGives(request.action()));
            final var outputs=merge(VillagerRequestPolicy.residentGives(request.action()));
            if(!inputs.equals(merge(quote.playerLines().stream().map(line->new ExchangeLine(line.item(),line.amount())).toList()))
                ||!outputs.equals(merge(quote.residentLines().stream().map(line->new ExchangeLine(line.item(),line.amount())).toList()))) {
                return no("merchant_quote_terms_changed");
            }
            if(!quote.acceptable()){return no(quote.refusal().orElse("merchant_quote_refused"));}
            if(inputs.isEmpty()||inputs.size()>2||outputs.size()!=1){return no("merchant_recipe_unrepresentable");}
            return new Judgement(Optional.of(new Recipe(inputs,outputs.getFirst())),JUDGED);
        }catch(ArithmeticException excessive){return no("merchant_amount_overflow");}
    }

    /** Reconstructs the exact native display shape from previously adjudicated and persisted proposal lines. */
    static Optional<Recipe> recipe(VillagerResidentRequest request) {
        var inputs = merge(VillagerRequestPolicy.playerGives(request.action()));
        var outputs = merge(VillagerRequestPolicy.residentGives(request.action()));
        if (inputs.isEmpty() || inputs.size() > 2 || outputs.size() != 1) { return Optional.empty(); }
        return Optional.of(new Recipe(inputs, outputs.getFirst()));
    }

    /** Full original one-use session context, ready for the shared durable actual-act owner. */
    static Optional<VillagerPlayerItemAuthority.Intent> intent(UUID session,VillagerResidentRequest request,VillagerTradeQuote quote,
        UUID body,UUID world,String worldKey,Instant expiresAt)throws IOException {
        if(judge(request,quote).recipe().isEmpty()){return Optional.empty();}
        return Optional.of(new VillagerPlayerItemAuthority.Intent(session,request.holder(),request.actorId(),request.identityId(),body,world,worldKey,
            request.playerId(),VillagerPlayerItemAuthority.Act.MERCHANT_RESULT,expiresAt,encode(request)));
    }

    /**
     * Result-take policy gate only: original native session/actual player/body/world must still be
     * the SAME owner scope. Actual result suppression, deposited custody and one-use settlement
     * are not emulated here. Changed quote worth may refuse the original price, never change it.
     */
    static String rejudge(VillagerPlayerItemAuthority.Intent original,VillagerResidentRequest current,VillagerTradeQuote fresh,
        UUID body,UUID world,String worldKey,Instant now)throws IOException {
        if(original.act()!=VillagerPlayerItemAuthority.Act.MERCHANT_RESULT){return "merchant_wrong_act";}
        if(!now.isBefore(original.expiresAt())){return "merchant_expired";}
        final var judged=judge(current,fresh);if(judged.recipe().isEmpty()){return judged.code();}
        final var same=intent(original.offer(),current,fresh,body,world,worldKey,original.expiresAt());
        return same.filter(original::equals).isPresent()?JUDGED:"merchant_session_changed";
    }

    static String encode(VillagerResidentRequest request)throws IOException {
        if(!(request.action() instanceof VillagerRequestAction.Trade||request.action() instanceof VillagerRequestAction.SellFromStore)) {
            throw new IOException("Only actual immediate goods belong to merchant terms.");
        }
        var bytes=new ByteArrayOutputStream();try(var out=new DataOutputStream(bytes)) {
            out.writeUTF("merchant_v1");out.writeUTF(request.holder().value());uuid(out,request.actorId().value());uuid(out,request.identityId());
            uuid(out,request.playerId());out.writeInt(request.maxTicks());out.writeUTF(request.action().kind().name());
            lines(out,VillagerRequestPolicy.residentGives(request.action()));lines(out,VillagerRequestPolicy.playerGives(request.action()));
        }return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }
    static VillagerResidentRequest decode(String encoded)throws IOException {
        if(encoded==null||encoded.length()>65536){throw new IOException("Invalid merchant terms bounds.");}
        try(var in=new DataInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(encoded)))) {
            if(!in.readUTF().equals("merchant_v1")){throw new IOException("Unknown merchant terms.");}
            var holder=new PluginKey(in.readUTF());var actor=new ActorId(uuid(in));var character=uuid(in);var player=uuid(in);int ticks=in.readInt();
            var kind=VillagerRequestKind.valueOf(in.readUTF());var resident=lines(in);var customer=lines(in);
            VillagerRequestAction action=switch(kind) {
                case TRADE -> new VillagerRequestAction.Trade(resident,customer);
                case SELL_FROM_STORE -> new VillagerRequestAction.SellFromStore(resident,customer);
                default -> throw new IOException("Non-merchant work in merchant session.");
            };
            var request=new VillagerResidentRequest(holder,actor,character,player,action,ticks);
            if(in.available()!=0||!encode(request).equals(encoded)){throw new IOException("Changed original merchant terms.");}
            return request;
        }catch(RuntimeException invalid){throw new IOException("Unreadable merchant terms.",invalid);}
    }
    private static List<ExchangeLine> merge(List<ExchangeLine> lines) {
        var amounts=new TreeMap<ItemKey,Integer>(Comparator.comparing(ItemKey::value));
        for(var line:lines){amounts.merge(line.item(),line.amount(),Math::addExact);}
        return amounts.entrySet().stream().map(entry->new ExchangeLine(entry.getKey(),entry.getValue())).toList();
    }
    private static void lines(DataOutputStream out,List<ExchangeLine> lines)throws IOException {
        out.writeInt(lines.size());for(var line:lines){out.writeUTF(line.item().value());out.writeInt(line.amount());}
    }
    private static List<ExchangeLine> lines(DataInputStream in)throws IOException {
        int count=in.readInt();if(count<1||count>VillagerRequestAction.MAX_LINES){throw new IOException("Invalid merchant line count.");}
        var result=new ArrayList<ExchangeLine>();for(int i=0;i<count;i++){result.add(new ExchangeLine(new ItemKey(in.readUTF()),in.readInt()));}return result;
    }
    private static Judgement no(String code){return new Judgement(Optional.empty(),code);}
    private static void uuid(DataOutputStream out,UUID id)throws IOException{out.writeLong(id.getMostSignificantBits());out.writeLong(id.getLeastSignificantBits());}
    private static UUID uuid(DataInputStream in)throws IOException{return new UUID(in.readLong(),in.readLong());}
}
