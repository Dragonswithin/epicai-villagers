package ai.epic.villagers.service;

import ai.epic.core.api.*;
import ai.epic.villagers.api.*;
import ai.epic.villagers.storage.VillagerDatabase;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.*;
import java.util.logging.*;

/**
 * Captures village events, witnesses and killer profiles on the server thread. Each host maintenance
 * pass adopts a completed journal write before submitting the next bounded batch to
 * {@link VillagerVillageJournalWriter}. Replay and listener callbacks see only the adopted history.
 * A missing capture or full queue records a durable gap after the preceding events. Shutdown drains
 * all accepted work before releasing the writer. Minds owns long-lived memory.
 */
final class VillagerVillagePublication implements AutoCloseable {
    private final VillagerResidentProfiles profiles;
    private final LongSupplier tick;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final BooleanSupplier serverThread;
    private final VillagerVillageJournalWriter writer;
    private final UUID source;
    private final List<LongFunction<VillagerVillageEvent>> waiting = new ArrayList<>();
    private CompletableFuture<VillagerVillageJournalWriter.Result> writing;
    private VillagerPublicationJournal.Page history;
    private boolean lost, closed;
    private final Map<UUID,VillagerVillageListener> listeners=new ConcurrentHashMap<>();
    private Function<String,Optional<List<VillagerEventWitness>>> membership=key->Optional.empty();
    private boolean warned;
    private boolean firstDelivery = true;

    VillagerVillagePublication(VillagerResidentProfiles profiles,LongSupplier tick,Supplier<Instant> clock,
        Logger logger,VillagerDatabase database,BooleanSupplier serverThread) {
        this.profiles=profiles;this.tick=tick;this.clock=clock;this.logger=logger;this.serverThread=serverThread;
        VillagerVillageJournalWriter opened = null;
        try {
            opened = new VillagerVillageJournalWriter(database);
            this.history = opened.initial();
        } catch (IOException failure) {
            this.failed(failure);
        }
        this.writer = opened;
        this.source = this.history == null ? null : this.history.source();
    }
    void membership(Function<String,Optional<List<VillagerEventWitness>>> membership){this.membership=membership;}

    void maintenance() {
        if (this.writer == null || this.closed) return;
        if (this.writing != null) {
            if (!this.writing.isDone()) return;
            var result = this.writing.join();
            this.writing = null;
            this.history = result.history();
            if (result.failure() != null) this.failed(result.failure());
            else this.warned = false;
            for (var event : result.deliveries()) this.notifyListeners(event);
        }
        if (!this.waiting.isEmpty() || this.lost || this.history == null) this.submit();
    }

    private void submit() {
        this.writing = this.writer.submit(List.copyOf(this.waiting), this.lost);
        this.waiting.clear();
        this.lost = false;
    }
    VillagerEventSubscription subscribe(VillagerVillageListener listener) {
        Objects.requireNonNull(listener);final UUID id=UUID.randomUUID();this.listeners.put(id,listener);
        return new VillagerEventSubscription(){public UUID id(){return id;}public void close(){listeners.remove(id);}};
    }
    ApiResult<VillagerVillageReplay> replay(Optional<VillagerEventCursor> after,int max) {
        if(!this.serverThread.getAsBoolean()){return ApiResult.failure(ApiOutcome.UNAVAILABLE,"server_thread_required","Village replay must be captured on the server thread.");}
        if(after==null || max<1 || max>VillagerEventService.VILLAGE_REPLAY_EVENT_CAPACITY){return ApiResult.failure(ApiOutcome.INVALID,"village_replay_arguments_invalid","A bounded page and optional cursor are required.");}
        if(this.history==null || this.closed){return unavailable();}
        if(after.filter(c->c.sourceId().equals(this.source)&&c.sequence()>this.history.head()).isPresent()) {
            return ApiResult.failure(ApiOutcome.INVALID,"village_cursor_invalid","Village cursor is ahead of confirmed publication evidence.");
        }
        try {
            var page=this.history;
            boolean sourceChanged = after.filter(cursor -> !cursor.sourceId().equals(page.source())).isPresent();
            long from = sourceChanged ? 0 : after.map(VillagerEventCursor::sequence).orElse(0L);
            var rows = page.entries().stream().filter(entry -> entry.sequence() > from).limit(max).toList();
            long next = rows.size() == max ? rows.getLast().sequence() : page.head();
            var gaps=EnumSet.noneOf(VillagerVillageReplay.Gap.class);var events=new ArrayList<VillagerVillageEvent>();
            if(sourceChanged){gaps.add(VillagerVillageReplay.Gap.SOURCE_REPLACED);}
            long previous=from;
            for(var entry:rows) {
                if(entry.sequence()!=previous+1){gaps.add(VillagerVillageReplay.Gap.RETENTION_OR_WORLD_RESET);}previous=entry.sequence();
                if(entry.isGap()) {
                    gaps.add(switch(entry.gap()){
                        case "journal_started_prior_history_unknown"->VillagerVillageReplay.Gap.PRIOR_HISTORY_UNKNOWN;
                        case "previous_writer_session_unconfirmed"->VillagerVillageReplay.Gap.WRITER_SESSION_UNCONFIRMED;
                        case "append_or_commit_outcome_unconfirmed"->VillagerVillageReplay.Gap.APPEND_UNCONFIRMED;
                        case "world_history_replaced"->VillagerVillageReplay.Gap.RETENTION_OR_WORLD_RESET;
                        default->throw new IOException("Unknown village publication gap marker.");});
                }else {
                    var event=VillagerVillageEventCodec.decode(entry.payload());
                    if(event.sequence()!=entry.sequence()||!event.sourceId().equals(page.source())||!event.eventId().equals(entry.event())
                        ||!event.worldId().equals(entry.world())||!event.villageKey().equals(entry.subject())
                        ||!world(event.villageKey()).equals(entry.world())){throw new IOException("Village publication association mismatch.");}
                    events.add(event);
                }
            }
            if(previous<next){gaps.add(VillagerVillageReplay.Gap.RETENTION_OR_WORLD_RESET);}
            return ApiResult.success(new VillagerVillageReplay(page.source(),events,new VillagerEventCursor(page.source(),next),page.oldest(),page.head(),gaps));
        }catch(IOException|RuntimeException failure){failed(failure instanceof IOException io?io:new IOException("Village publication is corrupt/unreadable.",failure));return unavailable();}
    }
    void publish(VillagerVillageEventKind kind,String village,boolean raid,Optional<VillagerVillagePlace> place,
        Optional<String> name,Optional<VillagerVisit> visit,Optional<VillagerKill> kill) {
        if(this.writer==null || this.closed || !this.serverThread.getAsBoolean()) return;
        if(this.lost || this.waiting.size() >= VillagerPublicationJournal.CAPACITY) {
            this.lost = true;
            return;
        }
        try {
            Optional<List<VillagerEventWitness>> members;
            try {
                members = this.membership.apply(village).filter(known -> known.size() <= VillagerEventService.MAX_EVENT_MEMBERS
                    && known.stream().map(VillagerEventWitness::characterId).distinct().count() == known.size()).map(List::copyOf);
            } catch(RuntimeException unavailable) { members = Optional.empty(); }
            Optional<VillagerResidentProfile> killer = Optional.empty();
            if(kill.isPresent()) {
                try {killer=this.profiles.all().stream().filter(p->p.identityId().equals(kill.orElseThrow().identityId())&&p.villageKey().equals(village)).findFirst();}
                catch(RuntimeException unavailable){killer=Optional.empty();}
            }
            final var capturedMembers = members;
            final var capturedKiller = killer;
            final long serverTick = this.tick.getAsLong();
            final Instant occurred = this.clock.get();
            final UUID eventId = UUID.randomUUID();
            final UUID world = world(village);
            final UUID sourceId = this.source;
            this.waiting.add(sequence -> new VillagerVillageEvent(sequence, sourceId, eventId, world, kind, village,
                raid, place, serverTick, occurred, name, visit, kill, capturedMembers, capturedKiller));
        } catch(RuntimeException failure) {
            this.lost = true;
            this.failed(new IOException("Village publication could not be captured",failure));
        }
    }

    private void notifyListeners(VillagerVillageEvent event) {
        if (this.firstDelivery) {
            this.firstDelivery = false;
            this.logger.info("First confirmed village delivery: kind=" + event.kind() + " sequence=" + event.sequence()
                + " capturedTick=" + event.serverTick() + " deliveredTick=" + this.tick.getAsLong());
        }
        for(var listener:this.listeners.entrySet()) {
            try{listener.getValue().onVillageEvent(event);}catch(RuntimeException|LinkageError failure){this.logger.log(Level.WARNING,"Villagers village listener "+listener.getKey()+" failed on "+event.kind(),failure);}
        }
    }
    private static UUID world(String village){return UUID.fromString(village.substring(0,village.indexOf(':')));}
    private <T> ApiResult<T> unavailable(){return ApiResult.failure(ApiOutcome.UNAVAILABLE,"village_replay_unavailable","Village publication evidence is unconfirmed; do not clear or advance a cursor.");}
    private void failed(IOException failure) {
        if (!this.warned) {
            this.warned = true;
            this.logger.log(Level.WARNING, "Village publication journal unavailable", failure);
        }
    }

    @Override public void close() {
        if (this.closed) return;
        this.closed = true;
        this.listeners.clear();
        if (this.writer == null) return;
        if (this.writing != null) this.history = this.writing.join().history();
        if (!this.waiting.isEmpty() || this.lost || this.history == null) {
            this.submit();
            var result = this.writing.join();
            if (result.failure() != null) this.failed(result.failure());
        }
        try { this.writer.close(); } catch (IOException failure) { this.failed(failure); }
    }
}
