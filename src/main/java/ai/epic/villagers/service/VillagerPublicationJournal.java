package ai.epic.villagers.service;

import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.util.*;

/**
 * Writes and replays separate SQLite streams for resident events, village events and private gift or merchant
 * deeds. A private deed retains its original physical operation identity across replay.
 * Public event streams have bounded retention. A replacement world explicitly removes its own rows.
 */
final class VillagerPublicationJournal implements AutoCloseable {
    static final int CAPACITY=256;
    enum Stream {
        RESIDENT("resident_event","identity_id"), VILLAGE("village_event","village_key"),
        GIFT("gift_receipt", "identity_id"), MERCHANT("merchant_receipt", "identity_id");
        final String prefix,subjectColumn;
        Stream(String prefix,String subjectColumn) { this.prefix=prefix;this.subjectColumn=subjectColumn; }
    }
    record Entry(long sequence,UUID event,UUID world,String subject,byte[] payload,String gap) {
        Entry { payload=payload.clone(); }
        @Override public byte[] payload() { return this.payload.clone(); }
        boolean isGap() { return !this.gap.isEmpty(); }
    }
    record Page(UUID source,long oldest,long head,long next,List<Entry> entries,boolean gap,boolean sourceChanged) {
        Page { entries=List.copyOf(entries); }
    }
    private record State(UUID source,long head,boolean open) { }
    private final VillagerDatabase database;
    private final Stream stream;
    private final String eventTable,gapTable,stateTable,subjectColumn;
    private UUID source;
    private long head;
    private boolean healthy,closed;

    VillagerPublicationJournal(VillagerDatabase database,Stream stream) throws IOException {
        this.database=Objects.requireNonNull(database);
        this.stream=Objects.requireNonNull(stream);
        this.eventTable=stream.prefix+"_journal";this.gapTable=stream.prefix+"_gaps";
        this.stateTable=stream.prefix+"_journal_state";this.subjectColumn=stream.subjectColumn;
        this.database.writeDurable(c->{
            State state=state(c);
            if(state==null) {
                try(var count=c.prepareStatement("SELECT (SELECT COUNT(*) FROM "+this.eventTable+")+(SELECT COUNT(*) FROM "+this.gapTable+")");var row=count.executeQuery()) {
                    if(row.next() && row.getLong(1)!=0) { throw new IOException("Publication journal header is missing beside retained history; no source replacement."); }
                }
                state=new State(UUID.randomUUID(),0,false);
                try(var insert=c.prepareStatement("INSERT INTO "+this.stateTable+" VALUES(1,?,0,0)")){insert.setString(1,state.source().toString());insert.executeUpdate();}
                gap(c,1,"journal_started_prior_history_unknown");state=new State(state.source(),1,false);
            }else if(state.open()) {
                gap(c,state.head()+1,"previous_writer_session_unconfirmed");state=new State(state.source(),state.head()+1,false);
            }
            trim(c,state.head());
            set(c,new State(state.source(),state.head(),true));
            this.source=state.source();this.head=state.head();
        });
        this.healthy=true;
    }
    UUID source() { return this.source; }
    long head() { return this.head; }
    void unconfirmed() { this.healthy=false; }
    long nextSequence() throws IOException {
        if(!this.healthy || this.closed) { throw new IOException("Publication journal unavailable."); }
        return Math.addExact(this.head,1);
    }

    Entry append(UUID event,UUID world,String subject,byte[] payload) throws IOException {
        Objects.requireNonNull(event);Objects.requireNonNull(world);Objects.requireNonNull(subject);Objects.requireNonNull(payload);
        if(this.closed || !this.healthy) { throw new IOException("Publication journal is unavailable; no confirmed event publication."); }
        if(payload.length==0 || payload.length>262144) { throw new IOException("Publication event payload exceeds its bounded evidence format."); }
        final Entry[] result={null};final long[] next={this.head};
        try {
            this.database.writeDurable(c->{
                final var state=require(c);
                try(var query=c.prepareStatement("SELECT sequence,world_id,"+this.subjectColumn+",payload,payload_hash FROM "+this.eventTable+" WHERE event_id=?")) {
                    query.setString(1,event.toString());try(var row=query.executeQuery()) {
                        if(row.next()) {
                            if(!world.toString().equals(row.getString(2)) || !subject.equals(row.getString(3)) || !Arrays.equals(payload,row.getBytes(4)) || !hash(row.getBytes(4)).equals(row.getString(5))) {
                                throw new IOException("Publication event id conflicts with its original evidence.");
                            }
                            result[0]=new Entry(row.getLong(1),event,world,subject,row.getBytes(4),"");return;
                        }
                    }
                }
                next[0]=Math.addExact(state.head(),1);
                try(var insert=c.prepareStatement("INSERT INTO "+this.eventTable+" VALUES(?,?,?,?,?,?)")) {
                    insert.setLong(1,next[0]);insert.setString(2,event.toString());insert.setString(3,world.toString());insert.setString(4,subject);insert.setBytes(5,payload);insert.setString(6,hash(payload));insert.executeUpdate();
                }
                set(c,new State(this.source,next[0],true));trim(c,next[0]);
                result[0]=new Entry(next[0],event,world,subject,payload,"");
            });
            this.head=next[0];return result[0];
        }catch(IOException failure) { this.healthy=false;throw failure; }
    }

    /** Owner maintenance only. Never retries the lost transition or invents an event payload. */
    void recoverGap() throws IOException {
        if(this.closed || this.healthy) { return; }
        final long[] recovered={0};
        this.database.writeDurable(c->{
            final var state=state(c);
            if(state==null || !state.source().equals(this.source)) { throw new IOException("Publication journal source changed; recovery refused."); }
            recovered[0]=Math.addExact(state.head(),1);gap(c,recovered[0],"append_or_commit_outcome_unconfirmed");
            set(c,new State(this.source,recovered[0],true));trim(c,recovered[0]);
        });
        this.head=recovered[0];this.healthy=true;
    }

    Page replay(Optional<UUID> expectedSource,long after,int limit) throws IOException {
        if(this.closed || !this.healthy) { throw new IOException("Publication journal unavailable; history is not confirmed empty."); }
        if(after<0 || limit<1 || limit>CAPACITY) { throw new IllegalArgumentException("Publication replay needs a nonnegative cursor and bounded page."); }
        if(expectedSource.filter(this.source::equals).isPresent() && after>this.head) { throw new IllegalArgumentException("Publication cursor is ahead of confirmed journal history."); }
        try {
            return this.database.read(c->{
                final var state=require(c);final boolean changed=expectedSource.filter(id->!id.equals(state.source())).isPresent();
                final long from=changed ? 0 : after;
                if(from>state.head()) { throw new IOException("Publication cursor is ahead of confirmed journal history."); }
                final List<Entry> entries=new ArrayList<>();
                try(var query=c.prepareStatement("SELECT sequence,event_id,world_id,"+this.subjectColumn+",payload,'' AS reason,payload_hash FROM "+this.eventTable+" WHERE sequence>?"
                    +" UNION ALL SELECT sequence,'','','',X'',reason,'' FROM "+this.gapTable+" WHERE sequence>? ORDER BY sequence LIMIT ?")) {
                    query.setLong(1,from);query.setLong(2,from);query.setInt(3,limit);
                    try(var row=query.executeQuery()) { while(row.next()) {
                        final String reason=row.getString(6);
                        if(reason.isEmpty() && !hash(row.getBytes(5)).equals(row.getString(7))) { throw new IOException("Publication event evidence checksum mismatch."); }
                        entries.add(new Entry(row.getLong(1),reason.isEmpty()?UUID.fromString(row.getString(2)):null,
                            reason.isEmpty()?UUID.fromString(row.getString(3)):null,reason.isEmpty()?row.getString(4):null,row.getBytes(5),reason));
                    }}
                }
                final long oldest;
                try(var query=c.prepareStatement("SELECT MIN(sequence) FROM (SELECT sequence FROM "+this.eventTable+" UNION ALL SELECT sequence FROM "+this.gapTable+")" );var row=query.executeQuery()) {
                    oldest=row.next() && row.getObject(1)!=null ? row.getLong(1) : state.head()+1;
                }
                final long next=entries.size()==limit ? entries.getLast().sequence() : state.head();
                long previous=from;boolean gap=changed;
                for(var entry:entries) { gap|=entry.isGap() || entry.sequence()!=previous+1;previous=entry.sequence(); }
                gap|=previous<next;
                return new Page(state.source(),oldest,state.head(),next,entries,gap,changed);
            });
        }catch(IOException|RuntimeException failure) { this.healthy=false;throw failure instanceof IOException io ? io : new IOException("Publication journal is corrupt/unreadable.",failure); }
    }

    private State require(java.sql.Connection c) throws java.sql.SQLException,IOException {
        final var found=state(c);
        if(found==null || !found.source().equals(this.source) || found.head()!=this.head || !found.open()) { throw new IOException("Publication journal writer state changed unexpectedly."); }
        return found;
    }
    private State state(java.sql.Connection c) throws java.sql.SQLException,IOException {
        try(var query=c.prepareStatement("SELECT source_id,head,session_open FROM "+this.stateTable+" WHERE id=1");var row=query.executeQuery()) {
            if(!row.next()) { return null; }
            try { final long head=row.getLong(2);if(head<0){throw new IllegalArgumentException();}return new State(UUID.fromString(row.getString(1)),head,row.getInt(3)!=0); }
            catch(RuntimeException malformed) { throw new IOException("Publication event journal source/header is corrupt.",malformed); }
        }
    }
    private void set(java.sql.Connection c,State state) throws java.sql.SQLException {
        try(var update=c.prepareStatement("UPDATE "+this.stateTable+" SET head=?,session_open=? WHERE id=1 AND source_id=?")) {
            update.setLong(1,state.head());update.setInt(2,state.open()?1:0);update.setString(3,state.source().toString());
            if(update.executeUpdate()!=1) { throw new java.sql.SQLException("Publication journal state disappeared."); }
        }
    }
    private void gap(java.sql.Connection c,long sequence,String reason) throws java.sql.SQLException {
        try(var insert=c.prepareStatement("INSERT INTO "+this.gapTable+" VALUES(?,?)")){insert.setLong(1,sequence);insert.setString(2,reason);insert.executeUpdate();}
    }
    private void trim(java.sql.Connection c,long head) throws java.sql.SQLException {
        if (this.stream == Stream.GIFT || this.stream == Stream.MERCHANT) {
            return;
        }
        for(String table:List.of(this.eventTable,this.gapTable)) {
            try(var delete=c.prepareStatement("DELETE FROM "+table+" WHERE sequence<=?")){delete.setLong(1,Math.max(0,head-CAPACITY));delete.executeUpdate();}
        }
    }
    private static String hash(byte[] payload) {
        try { return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(payload)); }
        catch(java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    @Override public void close() throws IOException {
        if(this.closed) { return; }
        if(this.healthy) { this.database.writeDurable(c->{final var state=require(c);set(c,new State(state.source(),state.head(),false));}); }
        this.closed=true;
    }
}
