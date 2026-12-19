package ai.epic.villagers.runtime;

import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.trade.ExchangeLine;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.villagers.api.*;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Exact original owner request results and attempted native operations, never inventory inference. */
final class VillagerPlayerItemResults {
    private final VillagerDatabase database;
    private final Map<UUID,VillagerRequestStatus> results=new HashMap<>();
    private final Map<ExchangeRequestId,Operation> operations=new HashMap<>();
    private boolean readable;
    record Operation(UUID offer,String terms,boolean settled) { }
    VillagerPlayerItemResults(VillagerDatabase database) {
        this.database=Objects.requireNonNull(database);
        try {
            database.read(connection->{
                try(var query=connection.prepareStatement("SELECT offer_id,payload,payload_hash FROM player_item_results");var rows=query.executeQuery()) {
                    while(rows.next()) {
                        byte[] bytes=rows.getBytes(2);
                        if(!VillagerPlayerItemAuthorityCodec.hash(bytes).equals(rows.getString(3))){throw new IOException("Changed player request result.");}
                        UUID offer=UUID.fromString(rows.getString(1));var status=decode(bytes);
                        if(!status.requestId().value().equals(offer)){throw new IOException("Changed original player request identity.");}
                        this.results.put(offer,status);
                    }
                }
                try(var query=connection.prepareStatement("SELECT operation_id,offer_id,terms,terms_hash,settled FROM player_item_operations");var rows=query.executeQuery()) {
                    while(rows.next()) {
                        String terms=rows.getString(3);int settled=rows.getInt(5);
                        if(terms.length()>131072||!VillagerPlayerItemAuthorityCodec.hash(terms.getBytes(StandardCharsets.UTF_8)).equals(rows.getString(4))
                            ||settled<0||settled>1){throw new IOException("Changed original player operation.");}
                        this.operations.put(new ExchangeRequestId(UUID.fromString(rows.getString(1))),new Operation(UUID.fromString(rows.getString(2)),terms,settled==1));
                    }
                }return null;
            });this.readable=true;
        }catch(IOException|RuntimeException unavailable){this.results.clear();this.operations.clear();this.readable=false;}
    }
    VillagerDatabase database(){return this.database;}
    Optional<Operation> operation(ExchangeRequestId id){return this.readable?Optional.ofNullable(this.operations.get(id)):Optional.empty();}
    boolean readable(){return this.readable;}
    Optional<VillagerRequestStatus> result(UUID offer){return Optional.ofNullable(this.results.get(offer));}
    boolean unresolved(UUID offer){return !this.readable||this.operations.values().stream().anyMatch(op->op.offer().equals(offer)&&!op.settled());}
    boolean save(VillagerPlayerItemAuthority.Intent intent,VillagerRequestStatus status) {
        if(!this.readable||!intent.offer().equals(status.requestId().value())){return false;}
        try {
            database.writeDurable(writeResult(intent, status));
            results.put(intent.offer(), status);
            return true;
        } catch (IOException failure) { return false; }
    }

    boolean finishGround(VillagerPlayerItemAuthority authority, VillagerPlayerItemAuthority.Intent intent,
            UUID originalDrop, VillagerRequestStatus status) {
        if (!readable || !intent.offer().equals(status.requestId().value()) || results.containsKey(intent.offer())) { return false; }
        try {
            if (!authority.finishDrop(intent.offer(), originalDrop, status.groundPickup().isPresent(),
                    writeResult(intent, status))) { return false; }
            results.put(intent.offer(), status);
            return true;
        } catch (IOException failure) { return false; }
    }

    private static VillagerDatabase.Write writeResult(VillagerPlayerItemAuthority.Intent intent,
            VillagerRequestStatus status) throws IOException {
        byte[] bytes = encode(status);
        return connection -> {
            try (var statement = connection.prepareStatement(
                    "INSERT INTO player_item_results(offer_id,world_id,payload,payload_hash) VALUES(?,?,?,?) ON CONFLICT(offer_id) DO UPDATE SET payload=excluded.payload,payload_hash=excluded.payload_hash")) {
                statement.setString(1, intent.offer().toString()); statement.setString(2, intent.world().toString());
                statement.setBytes(3, bytes); statement.setString(4, VillagerPlayerItemAuthorityCodec.hash(bytes));
                statement.executeUpdate();
            }
        };
    }
    /** Stable per original request/stage. This is Villagers' own exchange id, not a guessed Core id. */
    static ExchangeRequestId operationId(UUID offer,String stage) {
        return new ExchangeRequestId(UUID.nameUUIDFromBytes(("villagers-player-work:"+offer+":"+stage).getBytes(StandardCharsets.UTF_8)));
    }
    /** Persist BEFORE calling Core. A retained attempted operation never authorises another submit. */
    boolean begin(VillagerPlayerItemAuthority.Intent intent,ExchangeRequestId id,String stage,List<ExchangeLine> resident,List<ExchangeLine> player) {
        if(!this.readable||this.operations.containsKey(id)){return false;}
        final String terms=intent.exactTerms()+"\n"+stage+"\n"+resident+"\n"+player;
        try {
            database.writeDurable(connection->{try(var statement=connection.prepareStatement(
                "INSERT INTO player_item_operations(operation_id,offer_id,world_id,terms,terms_hash,settled) VALUES(?,?,?,?,?,0)")) {
                statement.setString(1,id.value().toString());statement.setString(2,intent.offer().toString());
                statement.setString(3,intent.world().toString());statement.setString(4,terms);statement.setString(5,VillagerPlayerItemAuthorityCodec.hash(terms.getBytes(StandardCharsets.UTF_8)));statement.executeUpdate();
            }});this.operations.put(id,new Operation(intent.offer(),terms,false));return true;
        }catch(IOException failure){return false;}
    }
    boolean settle(ExchangeRequestId id) {
        final var old=this.operations.get(id);if(old==null||!this.readable){return false;}
        if(old.settled()){return true;}
        try {
            database.writeDurable(connection->{try(var statement=connection.prepareStatement("UPDATE player_item_operations SET settled=1 WHERE operation_id=?")) {
                statement.setString(1,id.value().toString());if(statement.executeUpdate()!=1){throw new IOException("Original operation missing.");}
            }});this.operations.put(id,new Operation(old.offer(),old.terms(),true));return true;
        }catch(IOException failure){return false;}
    }
    private static byte[] encode(VillagerRequestStatus s)throws IOException {
        var bytes=new ByteArrayOutputStream();try(var out=new DataOutputStream(bytes)) {
            out.writeInt(s.groundPickup().isPresent() ? 2 : 1);uuid(out,s.requestId().value());out.writeUTF(s.holder().value());uuid(out,s.actorId().value());
            uuid(out,s.identityId());uuid(out,s.playerId());out.writeUTF(s.kind().name());out.writeUTF(s.state().name());out.writeUTF(s.outcomeCode());
            out.writeBoolean(s.exchangeId().isPresent());if(s.exchangeId().isPresent()){uuid(out,s.exchangeId().orElseThrow().value());}
            out.writeLong(s.submittedTick());out.writeLong(s.expiresTick());out.writeBoolean(s.endedTick().isPresent());
            if(s.endedTick().isPresent()){out.writeLong(s.endedTick().orElseThrow());}
            if (s.groundPickup().isPresent()) {
                var pickup = s.groundPickup().orElseThrow();
                uuid(out, pickup.requestId().value()); uuid(out, pickup.receiptId()); uuid(out, pickup.itemEntityId());
                out.writeUTF(pickup.item().value()); out.writeInt(pickup.amount());
            }
        }return bytes.toByteArray();
    }
    private static VillagerRequestStatus decode(byte[] bytes)throws IOException {
        if(bytes.length>4096){throw new IOException("Oversized player request result.");}
        try(var in=new DataInputStream(new ByteArrayInputStream(bytes))) {
            int version = in.readInt();
            if (version != 1 && version != 2) { throw new IOException("Unknown player request result."); }
            var id=new VillagerRequestId(uuid(in));var holder=new PluginKey(in.readUTF());var actor=new ActorId(uuid(in));
            var character=uuid(in);var player=uuid(in);var kind=VillagerRequestKind.valueOf(in.readUTF());var state=VillagerRequestState.valueOf(in.readUTF());
            var code=in.readUTF();var exchange=in.readBoolean()?Optional.of(new ExchangeRequestId(uuid(in))):Optional.<ExchangeRequestId>empty();
            long start=in.readLong(),end=in.readLong();var ended=in.readBoolean()?OptionalLong.of(in.readLong()):OptionalLong.empty();
            var pickup = version == 2 ? Optional.of(new VillagerGroundPickup(
                new ai.epic.core.api.inventory.PickupRequestId(uuid(in)), uuid(in), uuid(in),
                new ai.epic.core.api.inventory.ItemKey(in.readUTF()), in.readInt())) : Optional.<VillagerGroundPickup>empty();
            var status=new VillagerRequestStatus(id,holder,actor,character,player,kind,state,code,exchange,start,end,ended,pickup);
            if(in.available()!=0||!Arrays.equals(bytes,encode(status))){throw new IOException("Noncanonical player request result.");}return status;
        }catch(RuntimeException invalid){throw new IOException("Invalid player request result.",invalid);}
    }
    private static void uuid(DataOutputStream out,UUID id)throws IOException{out.writeLong(id.getMostSignificantBits());out.writeLong(id.getLeastSignificantBits());}
    private static UUID uuid(DataInputStream in)throws IOException{return new UUID(in.readLong(),in.readLong());}
}
