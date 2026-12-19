package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * One V-owned original-handover cap reserved for still-unknown native input/return custody.
 * This is accounting authority, never a Core receipt/physical return, delivered credit or gift deed.
 * The entire original authorized bill remains reserved until an implemented typed Core source/
 * return decoder can prove its disposition. No method releases that reservation from counts.
 */
final class VillagerPlayerHandoverCaps {
    record Reservation(UUID operation,UUID offer,UUID world,String stage,ItemKey item,int maximum,
        int returnReserved,String sourceHash,UUID claim) { }
    private final VillagerDatabase database;
    private final VillagerPlayerItemAuthority authority;
    private final VillagerPlayerItemResults operations;
    private final Map<UUID,List<Reservation>> reservations=new HashMap<>();
    private boolean readable;

    VillagerPlayerHandoverCaps(VillagerDatabase database,VillagerPlayerItemAuthority authority,VillagerPlayerItemResults operations) {
        this.database=Objects.requireNonNull(database);this.authority=Objects.requireNonNull(authority);this.operations=Objects.requireNonNull(operations);
        try {this.reservations.putAll(database.read(connection->{
            final Map<UUID,List<Reservation>> found=new HashMap<>();
            try(var query=connection.prepareStatement("SELECT operation_id,offer_id,world_id,stage,item,maximum,return_reserved,source_hash,claim_id FROM player_handover_reservations");var rows=query.executeQuery()) {
                while(rows.next()) {
                    var row=new Reservation(UUID.fromString(rows.getString(1)),UUID.fromString(rows.getString(2)),UUID.fromString(rows.getString(3)),
                        rows.getString(4),new ItemKey(rows.getString(5)),rows.getInt(6),rows.getInt(7),rows.getString(8),UUID.fromString(rows.getString(9)));
                    found.computeIfAbsent(row.operation(),ignored->new ArrayList<>()).add(row);
                }
            }
            for(var group:found.entrySet()) {
                var first=group.getValue().getFirst();var expected=expected(first.offer(),first.stage());
                if(!same(group.getValue(),expected)){throw new IOException("Original handover reservation is incomplete or changed.");}
            }
            return found;
        }));this.readable=authority.readable()&&operations.readable();}
        catch(IOException|RuntimeException unavailable){this.reservations.clear();this.readable=false;}
    }

    /**
     * Reserves once from actual durable owner terms and original operation BEFORE native execution.
     * Repeating the exact reservation is evidence-only; SQL/ACK failure never frees its budget.
     * GIFT_CLOSE needs a real deposited-source projection and cannot be derived from TAKE.
     */
    boolean reserve(UUID offer,String stage) {
        if(!this.readable){return false;}
        try {
            var expected=expected(offer,stage);var operation=expected.getFirst().operation();
            if(this.reservations.containsKey(operation)){return same(this.reservations.get(operation),expected);}
            database.writeDurable(connection->{
                for(var row:expected) {
                    try(var insert=connection.prepareStatement("INSERT OR IGNORE INTO player_handover_reservations(operation_id,offer_id,world_id,stage,item,maximum,return_reserved,source_hash,claim_id) VALUES(?,?,?,?,?,?,?,?,?)")) {
                        insert.setString(1,row.operation().toString());insert.setString(2,row.offer().toString());insert.setString(3,row.world().toString());
                        insert.setString(4,row.stage());insert.setString(5,row.item().value());insert.setInt(6,row.maximum());insert.setInt(7,row.returnReserved());
                        insert.setString(8,row.sourceHash());insert.setString(9,row.claim().toString());insert.executeUpdate();
                    }
                }
                final List<Reservation> retained=new ArrayList<>();
                try(var query=connection.prepareStatement("SELECT operation_id,offer_id,world_id,stage,item,maximum,return_reserved,source_hash,claim_id FROM player_handover_reservations WHERE operation_id=? OR offer_id=?")) {
                    query.setString(1,operation.toString());query.setString(2,offer.toString());
                    try(var rows=query.executeQuery()) {while(rows.next()){retained.add(new Reservation(UUID.fromString(rows.getString(1)),UUID.fromString(rows.getString(2)),UUID.fromString(rows.getString(3)),rows.getString(4),new ItemKey(rows.getString(5)),rows.getInt(6),rows.getInt(7),rows.getString(8),UUID.fromString(rows.getString(9))));}}
                }
                if(!same(retained,expected)){throw new IOException("Original handover already has a different claim or amount.");}
            });
            this.reservations.put(operation,List.copyOf(expected));return true;
        }catch(IOException|RuntimeException unavailable){return false;}
    }

    /** Normal non-UI legacy settlement remains intact; unknown authority never authorizes stock inference. */
    boolean allowsLegacyReview(VillagerRequestId request) {
        if(!this.readable||!this.authority.readable()){return false;}
        var original=this.authority.get(request.value());
        return original.isEmpty()||original.orElseThrow().intent().act()==VillagerPlayerItemAuthority.Act.CHAT_APPROVAL;
    }
    /** UI debt/adjustment cannot exceed or bypass its one original pending native-return claim. */
    boolean allowsAdjustment(VillagerRequestId request,ItemKey item,int amount) {
        if(!this.readable||amount<1){return false;}
        return this.reservations.values().stream().flatMap(Collection::stream)
            .filter(row->row.offer().equals(request.value())&&row.item().equals(item))
            .anyMatch(row->amount<=row.maximum()-row.returnReserved());
    }
    List<Reservation> reservations(UUID offer) {
        return this.readable?this.reservations.values().stream().flatMap(Collection::stream).filter(row->row.offer().equals(offer)).toList():List.of();
    }

    private List<Reservation> expected(UUID offer,String stage)throws IOException {
        if(stage==null||!stage.matches("[a-z0-9_]{1,128}")){throw new IOException("A bounded original operation stage is required.");}
        var original=this.authority.get(offer).orElseThrow(()->new IOException("Original actual player act is unavailable."));
        if(original.evidence().isEmpty()||original.state()==VillagerPlayerItemAuthority.State.DECLINED
            ||original.state()==VillagerPlayerItemAuthority.State.EXPIRED||original.intent().act()!=VillagerPlayerItemAuthority.Act.MERCHANT_RESULT) {
            throw new IOException("Merchant authority required; gift deposits cannot come from TAKE or invented counts.");
        }
        var intent=original.intent();var request=VillagerMerchantTerms.decode(intent.exactTerms());
        if(!request.holder().equals(intent.holder())||!request.actorId().equals(intent.actor())||!request.identityId().equals(intent.character())
            ||!request.playerId().equals(intent.player())) {throw new IOException("Original merchant terms have different attribution.");}
        var id=VillagerPlayerItemResults.operationId(offer,stage);var operation=this.operations.operation(id).orElseThrow(()->new IOException("Original operation is unavailable."));
        String full=intent.exactTerms()+"\n"+stage+"\n"+VillagerRequestPolicy.residentGives(request.action())+"\n"+VillagerRequestPolicy.playerGives(request.action());
        if(!operation.offer().equals(offer)||!operation.terms().equals(full)){throw new IOException("Operation differs from original complete price/terms.");}
        String hash=VillagerPlayerItemAuthorityCodec.hash(VillagerPlayerItemAuthorityCodec.encode(intent));
        var amounts=new TreeMap<ItemKey,Integer>(Comparator.comparing(ItemKey::value));
        for(var line:VillagerRequestPolicy.playerGives(request.action())){amounts.merge(line.item(),line.amount(),Math::addExact);}
        var result=new ArrayList<Reservation>();
        for(var line:amounts.entrySet()) {
            UUID claim=UUID.nameUUIDFromBytes(("villagers-owned-return-reservation:"+id+":"+line.getKey().value()).getBytes(StandardCharsets.UTF_8));
            result.add(new Reservation(id.value(),offer,intent.world(),stage,line.getKey(),line.getValue(),line.getValue(),hash,claim));
        }
        if(result.isEmpty()){throw new IOException("Original handover bill is empty.");}return result;
    }
    private static boolean same(List<Reservation> actual,List<Reservation> expected) {
        return actual.size()==expected.size()&&new HashSet<>(actual).equals(new HashSet<>(expected));
    }
}
