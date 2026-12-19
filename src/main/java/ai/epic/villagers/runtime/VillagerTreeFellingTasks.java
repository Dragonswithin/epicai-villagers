package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.world.TreeFellingRequest;
import ai.epic.core.api.world.TreeFellingState;
import ai.epic.core.api.world.TreeFellingReceipt;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;

/** Stores original tree intents, review state and native evidence for {@link VillagerTreeFelling}.
 * This server-thread owner installs a task state only after reading it back on startup or after
 * its durable write succeeds. A failed write leaves the corresponding row uncertain until the
 * next successful write, so repeated reviews may reuse only a confirmed state and Core ID.
 * Each evidence read checks the current SQL row, original identities and complete payload. A
 * previously verified observation may replace hashing only when all four key fields and every
 * freshly read byte agree. The caller owns its bounded store of verified observations.
 * Completion accepts a caller's {@link VillagerTreeFellingEvidence.Verified} receipt without a
 * second read only while its entry is still the installed object and no write for that task is
 * uncertain. Every committed task or evidence write installs a new entry, so any other case
 * repeats the independent journal read.
 * Immutable iteration snapshots and actor membership are rebuilt lazily after a committed
 * task change. In-flight polling keeps its original snapshot through reentrant callbacks.
 * A fresh refused submission can release its reservation only while the same successfully
 * written entry still owns the exact read identity and the caller has established native absence.
 * An accepted request can release an untouched graph after a verified, complete, zero-cell terminal.
 * The original ID and evidence remain durable and are checked again at startup.
 * A record also carries whether the collection of its felling's drops is closed ({@link #closeCollection}).
 * That mark is separate from the task state, never deletes or rewrites the row, and is read back at
 * startup, so a closed record's drops are not asked for again. */
final class VillagerTreeFellingTasks {
    enum State { PREPARED, DISPATCHING, SUBMITTED, REVIEW_REQUIRED, CLOSED_UNSUBMITTED, COMPLETED, NO_MUTATION;

        boolean reservesRoot() {
            return this != CLOSED_UNSUBMITTED && this != COMPLETED && this != NO_MUTATION;
        }
    }
    /** Derives Core's complete normalized request and official read identity once per immutable logical intent. */
    private record Original(VillagerTreeFellingIntent intent, TreeFellingRequest request, WorldActionRequestId expectedId) {
        static Original from(VillagerTreeFellingIntent intent) {
            var request = intent.request();
            return new Original(intent, request, request.requestId());
        }
    }
    /** State changes keep the original. Startup reconstructs it from the decoded intent before checking native evidence. */
    record Entry(Original original, State state, Optional<UUID> coreId) {
        private Entry(VillagerTreeFellingIntent intent, State state, Optional<UUID> coreId) {
            this(Original.from(intent), state, coreId);
        }
        Entry {
            Objects.requireNonNull(original); Objects.requireNonNull(state); Objects.requireNonNull(coreId);
            if (((state == State.SUBMITTED || state == State.COMPLETED || state == State.NO_MUTATION) && coreId.isEmpty())
                || (state == State.CLOSED_UNSUBMITTED && coreId.isPresent())) {
                throw new IllegalArgumentException("Native id/state mismatch");
            }
        }
        VillagerTreeFellingIntent intent() { return this.original.intent(); }
        TreeFellingRequest request() { return this.original.request(); }
        WorldActionRequestId expectedId() { return this.original.expectedId(); }
        Entry state(State next, Optional<UUID> id) { return new Entry(this.original, next, id); }
    }
    record Prepared(Entry entry,boolean newlyPersisted){ }
    /** Full journal identity of one native evidence payload. */
    record ObservationKey(UUID task, UUID coreId, String codec, String hash) {
        ObservationKey {
            Objects.requireNonNull(task); Objects.requireNonNull(coreId);
            Objects.requireNonNull(codec); Objects.requireNonNull(hash);
        }
    }
    /** Owns the immutable payload whose digest was checked against its original journal key. */
    record Observation(ObservationKey key, byte[] payload) {
        Observation {
            payload = payload.clone();
            if (key.codec().isBlank() || key.codec().length() > 128 || payload.length == 0
                || !key.hash().equals(digest(key.codec(), payload))) {
                throw new IllegalArgumentException("Unclassified provider bytes require exact hash/format");
            }
        }
        @Override public byte[] payload(){return payload.clone();}
        boolean matches(ObservationKey current, byte[] bytes) {
            return key.equals(current) && Arrays.equals(payload, bytes);
        }
        int payloadSize() { return this.payload.length; }
    }
    private final VillagerDatabase database;
    private final Map<UUID,Entry> tasks=new LinkedHashMap<>();
    private List<Entry> entries;
    private Map<ActorId,List<Entry>> admissionByActor;
    private final Set<UUID> fresh=new HashSet<>();
    /** A durable write can report an error even after commit (e.g. restoring the connection's synchronous mode). */
    private final Set<UUID> uncertainRows = new HashSet<>();
    private final Map<UUID,UUID> unsavedCoreIds=new LinkedHashMap<>();
    private final Map<ObservationKey,Observation> unsavedObservations=new LinkedHashMap<>();
    /** Records whose collection is durably closed; a mark is installed only after its write succeeds. */
    private final Set<UUID> collectionClosed = new HashSet<>();
    private boolean readable;
    VillagerTreeFellingTasks(VillagerDatabase database) {
        this.database=Objects.requireNonNull(database);
        try {
            final var loaded=database.read(c->{final Map<UUID,Entry> found=new LinkedHashMap<>();
                try(var s=c.prepareStatement("SELECT task_id,world_id,world_key,identity_id,actor_id,body_id,village_key,payload,state,core_id,collection_closed FROM tree_felling_tasks");var r=s.executeQuery()) {
                    while(r.next()) {
                        var intent=VillagerTreeFellingCodec.decode(r.getBytes(8));
                        if(!intent.task().toString().equals(r.getString(1))||!intent.topology().world().toString().equals(r.getString(2))
                            ||!intent.topology().worldKey().equals(r.getString(3))||!intent.identity().toString().equals(r.getString(4))
                            ||!intent.actor().value().toString().equals(r.getString(5))||!intent.body().toString().equals(r.getString(6))||!intent.village().equals(r.getString(7))) {
                            throw new IOException("Tree metadata differs from original durable payload.");
                        }
                        var id=r.getString(10).isEmpty()?Optional.<UUID>empty():Optional.of(UUID.fromString(r.getString(10)));
                        found.put(intent.task(),new Entry(intent,State.valueOf(r.getString(9)),id));
                        if (r.getInt(11) != 0) this.collectionClosed.add(intent.task());
                    }
                }return found;
            });
            // A persisted PREPARED row cannot prove the process never called Core. No recovered first call.
            if(loaded.values().stream().anyMatch(e->e.state().reservesRoot()&&e.state()!=State.REVIEW_REQUIRED)) {
                database.writeDurable(c->{for(var entry:loaded.values()){
                    if(entry.state().reservesRoot()&&entry.state()!=State.REVIEW_REQUIRED){update(c,entry.state(State.REVIEW_REQUIRED,entry.coreId()));}
                }});
            }
            loaded.forEach((id,entry)->this.tasks.put(id,!entry.state().reservesRoot()?entry:entry.state(State.REVIEW_REQUIRED,entry.coreId())));
            this.readable=true;
            // A terminal state label without matching durable typed evidence never releases a root reservation.
            for(var entry:List.copyOf(this.tasks.values())) {
                if (entry.state() == State.CLOSED_UNSUBMITTED || entry.state().reservesRoot()) continue;
                if (new VillagerTreeFellingEvidence(this).receipt(entry.intent().task())
                    .flatMap(VillagerTreeFellingTasks::terminalState).filter(entry.state()::equals).isEmpty()) {
                    if(!save(entry.state(State.REVIEW_REQUIRED,entry.coreId()))){throw new IOException("Completed tree evidence unavailable.");}
                }
            }
        }catch(IOException|RuntimeException failure){this.readable=false;}
    }
    boolean readable(){return this.readable;}
    List<Entry> all() {
        if (this.entries == null) this.entries = List.copyOf(this.tasks.values());
        return this.entries;
    }

    boolean hasUnsettledRoot(VillagerResidentView view, Set<UUID> settled) {
        if (this.admissionByActor == null) {
            var grouped = new HashMap<ActorId,List<Entry>>();
            for (var entry : all()) {
                if (entry.state() != State.CLOSED_UNSUBMITTED && entry.state() != State.NO_MUTATION) {
                    grouped.computeIfAbsent(entry.intent().actor(), ignored -> new ArrayList<>()).add(entry);
                }
            }
            this.admissionByActor = grouped;
        }
        for (var entry : this.admissionByActor.getOrDefault(view.actorId(), List.of())) {
            if (!settled.contains(entry.intent().task()) && entry.intent().sameOwnerBody(view)) return true;
        }
        return false;
    }
    Optional<Entry> get(UUID task){return Optional.ofNullable(this.tasks.get(task));}
    /** Whether the collection of this felling's drops is durably closed. */
    boolean collectionClosed(UUID task) { return this.collectionClosed.contains(task); }
    /**
     * Closes the collection of a felling's drops for good: its job ended, or Core's drop window passed.
     * Live 2026-11-29 on the test server: with no such state every start asked Core again for each drop of every
     * saved felling (485 pickups refused {@code item_not_found} in four seconds, and more each day).
     * The row, its state and its evidence stay as they are. An ordinary write is enough: a mark lost
     * to a crash costs one more start that finds the receipt older than the window and closes it again.
     *
     * @return whether the record is closed now; false when the journal is unreadable or the write failed
     */
    boolean closeCollection(UUID task) {
        if (!this.readable || !this.tasks.containsKey(task)) return false;
        if (this.collectionClosed.contains(task)) return true;
        try {
            database.write(c -> {
                try (var s = c.prepareStatement("UPDATE tree_felling_tasks SET collection_closed=1 WHERE task_id=?")) {
                    s.setString(1, task.toString());
                    if (s.executeUpdate() != 1) throw new SQLException("Tree owner intent disappeared.");
                }
            });
            this.collectionClosed.add(task);
            return true;
        } catch (IOException unavailable) {
            return false;
        }
    }
    Optional<UUID> knownCoreId(UUID task){return Optional.ofNullable(this.unsavedCoreIds.get(task)).or(()->get(task).flatMap(Entry::coreId));}
    int unsavedEvidence(){return this.unsavedCoreIds.size()+this.unsavedObservations.size();}
    boolean conflicts(VillagerTreeFellingIntent intent){return !this.readable||this.tasks.values().stream().anyMatch(e->!e.intent().task().equals(intent.task())
        &&e.state().reservesRoot()&&e.intent().conflicts(intent));}
    Optional<Prepared> prepare(VillagerTreeFellingIntent intent,Instant now) {
        if(!this.readable){return Optional.empty();}
        var old=this.tasks.get(intent.task());if(old!=null){return old.intent().equals(intent)?Optional.of(new Prepared(old,false)):Optional.empty();}
        if(!intent.authorization().expiresAt().isAfter(now)||conflicts(intent)){return Optional.empty();}
        var entry=new Entry(intent,State.PREPARED,Optional.empty());
        try {
            byte[] payload=VillagerTreeFellingCodec.encode(intent);
            database.writeDurable(c->{try(var s=c.prepareStatement("INSERT INTO tree_felling_tasks(task_id,world_id,world_key,identity_id,actor_id,body_id,village_key,payload,state,core_id) VALUES(?,?,?,?,?,?,?,?,?,?)")){
                s.setString(1,intent.task().toString());s.setString(2,intent.topology().world().toString());s.setString(3,intent.topology().worldKey());
                s.setString(4,intent.identity().toString());s.setString(5,intent.actor().value().toString());s.setString(6,intent.body().toString());s.setString(7,intent.village());
                s.setBytes(8,payload);s.setString(9,entry.state().name());s.setString(10,"");s.executeUpdate();
            }});recordCommitted(entry);this.fresh.add(intent.task());return Optional.of(new Prepared(entry,true));
        }catch(IOException unavailable){return Optional.empty();}
    }
    /** Durably consume the only first-call eligibility BEFORE the future adapter invokes Core. */
    Optional<VillagerTreeFellingIntent> claim(UUID task,VillagerResidentView view,Instant now) {
        var entry=this.tasks.get(task);
        if(!this.readable||entry==null||entry.state()!=State.PREPARED||!this.fresh.contains(task)||!entry.intent().current(view,now)){return Optional.empty();}
        if(!save(entry.state(State.DISPATCHING,Optional.empty()))){return Optional.empty();}
        this.fresh.remove(task);return Optional.of(entry.intent());
    }
    /** Exact id returned by that one call; failed persistence retains it explicitly in RAM for metadata-only retry. */
    boolean accepted(UUID task,UUID coreId) {
        var entry=this.tasks.get(task);var known=knownCoreId(task);
        if(!this.readable||entry==null||known.filter(id->!id.equals(coreId)).isPresent()
            ||!Set.of(State.DISPATCHING,State.SUBMITTED,State.REVIEW_REQUIRED).contains(entry.state())){return false;}
        var next=entry.state(entry.state()==State.REVIEW_REQUIRED?State.REVIEW_REQUIRED:State.SUBMITTED,Optional.of(coreId));
        if(save(next)){this.unsavedCoreIds.remove(task);return true;}
        this.unsavedCoreIds.put(task,coreId);return false;
    }
    /** Closes a task from a receipt verified against {@code verified.parent()} earlier in the same
     * server-thread step. A replaced entry or an uncertain row falls back to {@link #completed(UUID)}. */
    boolean completed(VillagerTreeFellingEvidence.Verified verified) {
        final Entry parent = verified.parent();
        final UUID task = parent.intent().task();
        if (this.tasks.get(task) != parent || this.uncertainRows.contains(task)) return completed(task);
        final var known = knownCoreId(task);
        if (!this.readable || known.filter(parent.expectedId().value()::equals).isEmpty()
                || !verified.receipt().requestId().equals(parent.expectedId())
                || !VillagerTreeFellingEvidence.completed(verified.receipt())) return false;
        return save(parent.state(State.COMPLETED, known));
    }
    /** Independently rereads and fully revalidates the journal before closing. */
    boolean completed(UUID task) {
        var original=get(task);if(original.isEmpty()||!new VillagerTreeFellingEvidence(this).confirmed(original.orElseThrow().intent(),knownCoreId(task).orElse(new UUID(0,0)))){return false;}
        return save(original.orElseThrow().state(State.COMPLETED,knownCoreId(task)));
    }
    private static Optional<State> terminalState(TreeFellingReceipt receipt) {
        if (VillagerTreeFellingEvidence.completed(receipt)) return Optional.of(State.COMPLETED);
        if (receipt.mutationEvidenceComplete() && receipt.cells().isEmpty()
            && (receipt.state() == TreeFellingState.FAILED || receipt.state() == TreeFellingState.CANCELLED)) {
            return Optional.of(State.NO_MUTATION);
        }
        return Optional.empty();
    }

    /** Settles a verified native terminal without discarding its original request or observations. */
    void settle(VillagerTreeFellingEvidence.Verified verified) {
        terminalState(verified.receipt()).ifPresent(state -> {
            if (state == State.COMPLETED) {
                completed(verified);
                return;
            }
            var task = verified.parent().intent().task();
            var current = this.tasks.get(task);
            if (!this.readable || current != verified.parent() || this.uncertainRows.contains(task)
                || this.unsavedCoreIds.containsKey(task) || current.state() == state
                || current.coreId().filter(current.expectedId().value()::equals).isEmpty()) return;
            save(current.state(state, current.coreId()));
        });
    }

    boolean review(UUID task) {
        this.fresh.remove(task);
        final var entry = this.tasks.get(task);
        if (!this.readable || entry == null || entry.state() == State.CLOSED_UNSUBMITTED) return false;
        if (entry.state() == State.REVIEW_REQUIRED && !this.unsavedCoreIds.containsKey(task)
            && !this.uncertainRows.contains(task)) return true;
        if (!save(entry.state(State.REVIEW_REQUIRED, knownCoreId(task)))) return false;
        this.unsavedCoreIds.remove(task);
        return true;
    }
    /** Commits the caller’s fresh refusal and confirmed native absence against the original write. */
    boolean closeRefusedSubmission(Entry submitted) {
        UUID task = submitted.intent().task();
        if (!this.readable || this.tasks.get(task) != submitted || submitted.state() != State.SUBMITTED
            || this.uncertainRows.contains(task) || this.unsavedCoreIds.containsKey(task)
            || submitted.coreId().filter(submitted.expectedId().value()::equals).isEmpty()) return false;
        return save(submitted.state(State.CLOSED_UNSUBMITTED, Optional.empty()));
    }
    /** Only this process's unclaimed preparation can be closed without native evidence. */
    boolean abortBeforeDispatch(UUID task) {
        var entry=this.tasks.get(task);
        if(!this.fresh.contains(task)||entry==null||entry.state()!=State.PREPARED){return false;}
        if(!save(entry.state(State.CLOSED_UNSUBMITTED,Optional.empty()))){return false;}
        this.fresh.remove(task);return true;
    }
    /** Exact provider payload is retained UNCLASSIFIED. Partial/opaque evidence never closes or authorizes replanting. */
    boolean observe(UUID task,UUID coreId,String codec,byte[] payload) {
        if(knownCoreId(task).filter(coreId::equals).isEmpty()){return false;}
        var observation=new Observation(new ObservationKey(task,coreId,codec,digest(codec,payload)),payload);
        if(persist(observation)){this.unsavedObservations.remove(observation.key());return true;}
        this.unsavedObservations.put(observation.key(),observation);return false;
    }
    void retryMetadataOnly() {
        for(var pending:Map.copyOf(this.unsavedCoreIds).entrySet()){accepted(pending.getKey(),pending.getValue());}
        for(var pending:List.copyOf(this.unsavedObservations.values())){if(persist(pending)){this.unsavedObservations.remove(pending.key());}}
    }
    Optional<List<Observation>> observations(UUID task) {
        return observations(task, key -> null);
    }
    Optional<List<Observation>> observations(UUID task, Function<ObservationKey, Observation> verified) {
        if(!this.readable||!this.tasks.containsKey(task)){return Optional.empty();}
        try {
            return Optional.of(database.read(c->{final List<Observation> observations=new ArrayList<>();
                try(var s=c.prepareStatement("SELECT core_id,codec,payload_hash,payload,world_id,identity_id FROM tree_felling_evidence WHERE task_id=? ORDER BY observation_id")) {
                    s.setString(1,task.toString());try(var r=s.executeQuery()){while(r.next()){
                        var original=this.tasks.get(task).intent();var id=UUID.fromString(r.getString(1));
                        if(!original.topology().world().toString().equals(r.getString(5))||!original.identity().toString().equals(r.getString(6))
                            ||knownCoreId(task).filter(id::equals).isEmpty()){throw new IOException("Tree evidence metadata mismatch.");}
                        var key = new ObservationKey(task, id, r.getString(2), r.getString(3));
                        byte[] bytes = r.getBytes(4);
                        var previous = verified.apply(key);
                        observations.add(previous != null && previous.matches(key, bytes)
                            ? previous : new Observation(key, bytes));
                    }}
                }return List.copyOf(observations);
            }));
        }catch(IOException|RuntimeException corrupt){this.readable=false;return Optional.empty();}
    }
    private boolean persist(Observation observation) {
        var key = observation.key();
        var old=this.tasks.get(key.task());if(!this.readable||old==null||old.state()==State.CLOSED_UNSUBMITTED
            ||knownCoreId(key.task()).filter(key.coreId()::equals).isEmpty()){return false;}
        var next=old.state(State.REVIEW_REQUIRED,Optional.of(key.coreId()));
        try {
            database.writeDurable(c->{
                try(var s=c.prepareStatement("INSERT OR IGNORE INTO tree_felling_evidence(task_id,world_id,identity_id,core_id,codec,payload_hash,payload) VALUES(?,?,?,?,?,?,?)")) {
                    s.setString(1,key.task().toString());s.setString(2,old.intent().topology().world().toString());s.setString(3,old.intent().identity().toString());
                    s.setString(4,key.coreId().toString());s.setString(5,key.codec());s.setString(6,key.hash());s.setBytes(7,observation.payload());s.executeUpdate();
                }
                try(var s=c.prepareStatement("SELECT payload FROM tree_felling_evidence WHERE task_id=? AND core_id=? AND codec=? AND payload_hash=?")) {
                    s.setString(1,key.task().toString());s.setString(2,key.coreId().toString());s.setString(3,key.codec());s.setString(4,key.hash());
                    try(var r=s.executeQuery()){if(!r.next()||!Arrays.equals(r.getBytes(1),observation.payload())){throw new IOException("Existing tree receipt bytes differ from their hash.");}}
                }
                update(c,next);
            });
            recordCommitted(next);
            this.unsavedCoreIds.remove(key.task());
            return true;
        } catch (IOException unavailable) {
            this.uncertainRows.add(key.task());
            return false;
        }
    }
    private boolean save(Entry entry) {
        if (!this.readable) return false;
        try {
            database.writeDurable(c -> update(c, entry));
            recordCommitted(entry);
            return true;
        } catch (IOException unavailable) {
            this.uncertainRows.add(entry.intent().task());
            return false;
        }
    }
    private void recordCommitted(Entry entry) {
        final UUID task = entry.intent().task();
        this.tasks.put(task, entry);
        this.entries = null;
        this.admissionByActor = null;
        this.uncertainRows.remove(task);
    }
    private static void update(Connection c,Entry entry)throws SQLException {
        try(var s=c.prepareStatement("UPDATE tree_felling_tasks SET state=?,core_id=? WHERE task_id=?")) {
            s.setString(1,entry.state().name());s.setString(2,entry.coreId().map(UUID::toString).orElse(""));s.setString(3,entry.intent().task().toString());
            if(s.executeUpdate()!=1){throw new SQLException("Tree owner intent disappeared.");}
        }
    }
    private static String digest(String codec,byte[] payload) {
        try{var hash=MessageDigest.getInstance("SHA-256");hash.update(codec.getBytes(StandardCharsets.UTF_8));hash.update((byte)0);return HexFormat.of().formatHex(hash.digest(payload));}
        catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
}
