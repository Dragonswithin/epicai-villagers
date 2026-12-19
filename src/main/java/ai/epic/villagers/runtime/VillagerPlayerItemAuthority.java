package ai.epic.villagers.runtime;

import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;

/**
 * Durable one-use accounting admission for an actual player's item-authorising act. This owner
 * stores exact opaque domain terms, not inventory truth, prices or a native UI capability. Only
 * actual producer adapters may create them; they must canonicalize the FULL adjudicated intent.
 * No items move here and an unknown/reloaded claim never creates fresh permission.
 */
final class VillagerPlayerItemAuthority {
    enum Act { MERCHANT_RESULT, CHAT_APPROVAL, GIFT_CLOSE, PLAYER_DROP }
    enum State { OPEN, CLAIMED, DECLINED, EXPIRED, REVIEW_REQUIRED, RESOLVED, REFUSED }
    record Intent(UUID offer, PluginKey holder, ActorId actor, UUID character, UUID body, UUID world,
                  String worldKey, UUID player, Act act, Instant expiresAt, String exactTerms) {
        Intent {
            Objects.requireNonNull(offer);Objects.requireNonNull(holder);Objects.requireNonNull(actor);
            Objects.requireNonNull(character);Objects.requireNonNull(body);Objects.requireNonNull(world);
            Objects.requireNonNull(worldKey);Objects.requireNonNull(player);Objects.requireNonNull(act);
            if (act == Act.PLAYER_DROP) { throw new IllegalArgumentException("A drop settles an existing gift offer."); }
            Objects.requireNonNull(expiresAt);Objects.requireNonNull(exactTerms);
            if(worldKey.isBlank()||worldKey.length()>128||exactTerms.isBlank()||exactTerms.length()>65536) {
                throw new IllegalArgumentException("Complete bounded owner terms and world key required.");
            }
        }
    }
    record Evidence(Act act, UUID player, UUID event, OptionalLong submittedTick) {
        Evidence(Act act, UUID player, UUID event) { this(act,player,event,OptionalLong.empty()); }
        Evidence { Objects.requireNonNull(act);Objects.requireNonNull(player);Objects.requireNonNull(event); Objects.requireNonNull(submittedTick);
            if (submittedTick.isPresent() && act != Act.PLAYER_DROP) throw new IllegalArgumentException("Only ground pickups have a native submission tick.");
        }
        String encoded() {
            if (submittedTick.isPresent()) return "pickup:" + event + ":" + submittedTick.getAsLong();
            return act == Act.PLAYER_DROP ? "drop:" + event : event.toString();
        }
        static Evidence decode(Intent intent, String value) {
            if (value.startsWith("pickup:")) {
                String[] parts = value.split(":", -1);
                if (parts.length != 3 || intent.act() != Act.CHAT_APPROVAL) throw new IllegalArgumentException("Invalid keyed ground gift.");
                return new Evidence(Act.PLAYER_DROP,intent.player(),UUID.fromString(parts[1]),OptionalLong.of(Long.parseLong(parts[2])));
            }
            if (value.startsWith("drop:")) {
                if (intent.act() != Act.CHAT_APPROVAL) { throw new IllegalArgumentException("Ground gift requires a chat offer."); }
                return new Evidence(Act.PLAYER_DROP, intent.player(), UUID.fromString(value.substring(5)));
            }
            return new Evidence(intent.act(), intent.player(), UUID.fromString(value));
        }
    }
    record Entry(Intent intent, State state, Optional<Evidence> evidence) { }
    record Admission(Entry entry, boolean movementAuthorized) { }
    private final VillagerDatabase database;
    private final Supplier<Instant> clock;
    private final Map<UUID, Entry> entries = new HashMap<>();
    private boolean readable;

    VillagerPlayerItemAuthority(final VillagerDatabase database, final Supplier<Instant> clock) {
        this.database=Objects.requireNonNull(database);this.clock=Objects.requireNonNull(clock);
        try {
            database.read(connection->{
                try(var query=connection.prepareStatement("SELECT offer_id,payload,payload_hash,state,evidence_id,world_id FROM player_item_authorizations");
                    var rows=query.executeQuery()) {
                    while(rows.next()) {
                        final var intent=VillagerPlayerItemAuthorityCodec.decode(rows.getBytes(2),rows.getString(3));
                        if(!intent.offer().toString().equals(rows.getString(1))||!intent.world().toString().equals(rows.getString(6))) {
                            throw new IOException("Authorisation identity metadata differs from original intent.");
                        }
                        final var state=State.valueOf(rows.getString(4));
                        final var evidence=Optional.ofNullable(rows.getString(5)).map(value -> Evidence.decode(intent, value));
                        if((state==State.CLAIMED||state==State.DECLINED||state==State.REVIEW_REQUIRED||state==State.RESOLVED||state==State.REFUSED)!=evidence.isPresent()) {
                            throw new IOException("Authorisation state lacks its original actual-act evidence.");
                        }
                        entries.put(intent.offer(),new Entry(intent,state==State.CLAIMED?State.REVIEW_REQUIRED:state,evidence));
                    }
                }return null;
            });
            this.readable=true;
        }catch(IOException|RuntimeException unavailable){this.entries.clear();this.readable=false;}
    }

    boolean readable(){return this.readable;}
    Optional<Entry> get(UUID offer){return this.readable?Optional.ofNullable(this.entries.get(offer)):Optional.empty();}

    /** Only these claimed originals elected durable Core pickup at admission. Prior transient claims retain their review state. */
    List<Entry> pendingGroundGifts() {
        return entries.values().stream().filter(entry -> entry.state() == State.REVIEW_REQUIRED
            && entry.evidence().filter(e -> e.act() == Act.PLAYER_DROP && e.submittedTick().isPresent()).isPresent()).toList();
    }

    /** Retained native windows of one kind that can still receive physical confirmation, including cold claims. */
    List<Entry> pendingWindows(Act act) {
        if (act == Act.CHAT_APPROVAL) { throw new IllegalArgumentException("A native window act is required."); }
        return this.entries.values().stream().filter(entry -> entry.intent().act() == act
            && (entry.state() == State.OPEN || entry.state() == State.CLAIMED || entry.state() == State.REVIEW_REQUIRED)).toList();
    }

    /** Any still-open physical claim for this resident also blocks new commissioned transfers. */
    boolean canPrepare(UUID character) {
        return this.readable && this.entries.values().stream().noneMatch(entry -> entry.intent().character().equals(character)
            && (entry.state() == State.CLAIMED || entry.state() == State.REVIEW_REQUIRED));
    }

    /** A player can hold only one native menu, and a character's unsettled result bars a new claim. */
    boolean mayOpenWindow(UUID character, UUID player) {
        if (!canPrepare(character)) { return false; }
        final Instant now = clock.get();
        return entries.values().stream().noneMatch(entry -> entry.intent().act() != Act.CHAT_APPROVAL
            && entry.state() == State.OPEN && now.isBefore(entry.intent().expiresAt())
            && entry.intent().player().equals(player));
    }

    /** Exclusive stock fetching cannot start while another player's native offer on the seller is still open. */
    boolean mayStartStore(UUID character, UUID player) {
        return mayOpenWindow(character, player) && entries.values().stream().noneMatch(entry ->
            entry.intent().character().equals(character) && entry.intent().act() != Act.CHAT_APPROVAL
                && entry.state() == State.OPEN && clock.get().isBefore(entry.intent().expiresAt()));
    }

    /** Resolves only the identical durable original window operation, including after plugin restart. */
    boolean resolveWindow(UUID offer, Act act, UUID operation) {
        if (act == Act.CHAT_APPROVAL) { return false; }
        var entry = this.get(offer).orElse(null);
        if (entry == null || entry.intent().act() != act
            || entry.evidence().filter(e -> e.event().equals(operation)).isEmpty()) { return false; }
        return this.resolve(offer, State.RESOLVED, true);
    }

    /** Persists exact original owner terms before a button/window can be offered. Never extends a replay's expiry. */
    boolean prepare(final Intent intent) {
        if(!this.readable){return false;}
        final var prior=this.entries.get(intent.offer());
        if(prior!=null){return prior.intent().equals(intent)&&prior.state()==State.OPEN&&this.clock.get().isBefore(prior.intent().expiresAt());}
        if(!this.canPrepare(intent.character())){return false;}
        final Instant now=this.clock.get();
        if(!intent.expiresAt().isAfter(now)||intent.expiresAt().isAfter(now.plus(Duration.ofMinutes(1)))){return false;}
        final byte[] payload;
        try{payload=VillagerPlayerItemAuthorityCodec.encode(intent);}catch(IOException failure){return false;}
        try {
            this.database.writeDurable(connection->{try(var insert=connection.prepareStatement(
                "INSERT INTO player_item_authorizations(offer_id,world_id,payload,payload_hash,state,evidence_id) VALUES(?,?,?,?,?,NULL)")) {
                insert.setString(1,intent.offer().toString());insert.setString(2,intent.world().toString());insert.setBytes(3,payload);
                insert.setString(4,VillagerPlayerItemAuthorityCodec.hash(payload));insert.setString(5,State.OPEN.name());insert.executeUpdate();
            }});
            this.entries.put(intent.offer(),new Entry(intent,State.OPEN,Optional.empty()));return true;
        }catch(IOException failure){return false;}
    }

    /**
     * The single admission point. Fresh current binding/full terms must equal the original offer;
     * actual event kind/player must match. Persist consumption BEFORE any producer can submit Core.
     * Replays return the original evidence without fresh permission; changed evidence conflicts.
     */
    Optional<Admission> decide(final Intent freshCurrentIntent, final Evidence evidence, final boolean agree) {
        if (evidence.act() == Act.PLAYER_DROP) { return Optional.empty(); }
        return decide(freshCurrentIntent, evidence, agree, false);
    }

    /** The gift owner has matched its explicitly offered free item to a real directed throw. */
    Optional<Admission> claimDrop(Intent intent, UUID drop, long submittedTick) {
        if (intent.act() != Act.CHAT_APPROVAL) { return Optional.empty(); }
        return decide(intent, new Evidence(Act.PLAYER_DROP, intent.player(), drop, OptionalLong.of(submittedTick)), true, true);
    }

    private Optional<Admission> decide(Intent freshCurrentIntent, Evidence evidence, boolean agree, boolean directedGift) {
        if(!this.readable){return Optional.empty();}
        final var old=this.entries.get(freshCurrentIntent.offer());
        if(old==null||!old.intent().equals(freshCurrentIntent)||(!directedGift && evidence.act()!=old.intent().act())
            ||!evidence.player().equals(old.intent().player())){return Optional.empty();}
        if(old.evidence().isPresent()) {
            final boolean same=old.evidence().orElseThrow().equals(evidence)
                && (agree ? old.state()==State.CLAIMED||old.state()==State.REVIEW_REQUIRED : old.state()==State.DECLINED);
            return same?Optional.of(new Admission(old,false)):Optional.empty();
        }
        if(old.state()!=State.OPEN){return Optional.empty();}
        if(this.entries.values().stream().anyMatch(entry->!entry.intent().offer().equals(old.intent().offer())
            &&entry.intent().character().equals(old.intent().character())
            &&(entry.state()==State.CLAIMED||entry.state()==State.REVIEW_REQUIRED))){return Optional.empty();}
        if(!this.clock.get().isBefore(old.intent().expiresAt())) {
            this.transition(old,new Entry(old.intent(),State.EXPIRED,Optional.empty()));return Optional.empty();
        }
        if(this.entries.values().stream().anyMatch(entry->entry.evidence().map(Evidence::event).filter(evidence.event()::equals).isPresent())) {
            return Optional.empty();
        }
        final Entry next=new Entry(old.intent(),agree?State.CLAIMED:State.DECLINED,Optional.of(evidence));
        return this.transition(old,next)?Optional.of(new Admission(next,agree)):Optional.empty();
    }

    /** Owner window cancellation can retire only an unconsumed offer; never a claimed/unknown physical act. */
    boolean abandonUnconsumed(final UUID offer) {
        if(!this.readable){return false;}
        final var old=this.entries.get(offer);
        if(old==null){return false;}
        if(old.state()==State.EXPIRED){return true;}
        return old.state()==State.OPEN&&old.evidence().isEmpty()
            &&this.transition(old,new Entry(old.intent(),State.EXPIRED,Optional.empty()));
    }

    /** Commits the same original evidence and the typed pickup result in one durable transaction. */
    boolean finishDrop(UUID offer, UUID drop, boolean received, VillagerDatabase.Write recordResult) {
        var entry = get(offer).orElse(null);
        if (entry == null || entry.evidence().filter(e -> e.act() == Act.PLAYER_DROP && e.event().equals(drop)).isEmpty()) {
            return false;
        }
        return resolve(offer, received ? State.RESOLVED : State.REFUSED, entry.evidence().orElseThrow().submittedTick().isPresent(), recordResult);
    }

    boolean resolve(final UUID offer) { return this.resolve(offer,State.RESOLVED); }
    boolean refuse(final UUID offer) { return this.resolve(offer,State.REFUSED); }
    private boolean resolve(final UUID offer,final State terminal) { return this.resolve(offer, terminal, false); }
    private boolean resolve(final UUID offer,final State terminal,final boolean verifiedColdWindow) {
        return resolve(offer, terminal, verifiedColdWindow, connection -> {});
    }
    private boolean resolve(UUID offer, State terminal, boolean verifiedColdWindow, VillagerDatabase.Write recordResult) {
        final var old=this.entries.get(offer);
        if(!this.readable||old==null||old.evidence().isEmpty()||(old.state()!=State.CLAIMED && !(verifiedColdWindow && old.state()==State.REVIEW_REQUIRED))){return false;}
        try {
            this.database.writeDurable(connection->{try(var update=connection.prepareStatement(
                "UPDATE player_item_authorizations SET state=? WHERE offer_id=? AND state='CLAIMED' AND evidence_id=?")) {
                update.setString(1,terminal.name());update.setString(2,offer.toString());update.setString(3,old.evidence().orElseThrow().encoded());
                if(update.executeUpdate()!=1){throw new IOException("Original authority claim was not retained.");}
            } recordResult.run(connection); });
            this.entries.put(offer,new Entry(old.intent(),terminal,old.evidence()));return true;
        }catch(IOException failure){return false;}
    }

    private boolean transition(final Entry old, final Entry next) {
        try {
            this.database.writeDurable(connection->{try(var update=connection.prepareStatement(
                "UPDATE player_item_authorizations SET state=?,evidence_id=? WHERE offer_id=? AND state=? AND evidence_id IS NULL")) {
                update.setString(1,next.state().name());update.setString(2,next.evidence().map(Evidence::encoded).orElse(null));
                update.setString(3,old.intent().offer().toString());update.setString(4,old.state().name());
                if(update.executeUpdate()!=1){throw new IOException("Authorisation was not in its original unconsumed state.");}
            }});
            this.entries.put(next.intent().offer(),next);return true;
        }catch(IOException failure){return false;}
    }
}
