package ai.epic.villagers.service;

import ai.epic.villagers.api.VillagerEventService;
import ai.epic.villagers.api.VillagerEventSubscription;
import ai.epic.villagers.api.VillagerResidentEvent;
import ai.epic.villagers.api.VillagerResidentEventKind;
import ai.epic.villagers.api.VillagerResidentListener;
import ai.epic.villagers.api.VillagerVillageEvent;
import ai.epic.villagers.api.VillagerVillageEventKind;
import ai.epic.villagers.api.VillagerVillageListener;
import ai.epic.villagers.api.VillagerVillagePlace;
import ai.epic.villagers.api.VillagerEventCursor;
import ai.epic.villagers.api.VillagerResidentReplay;
import ai.epic.villagers.api.VillagerEventWitness;
import ai.epic.villagers.storage.VillagerDatabase;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.ApiOutcome;
import java.io.IOException;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerResidentObserver;
import ai.epic.villagers.runtime.VillagerVillageEventSink;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Turns roster and death transitions, and since API 3.1 a resident's hunger ({@link #hunger}), into public
 * {@link VillagerResidentEvent}s, and village alarm
 * changes and surveyed features found or gone into {@link VillagerVillageEvent}s (since API 2.4), and owns the listener registrations
 * and the separate bounded confirmed publication streams.
 *
 * <p>Attached to the roster and handed to the replacement coordinator as their
 * {@link VillagerResidentObserver}, so every event is published synchronously on the server
 * thread from inside the mutation that caused it; a death carries Core's damage cause as the
 * event's {@code deathCause}. The plugin hands it to the runtime host as its
 * {@link VillagerVillageEventSink}, called from the host's pass when an alarm rises or ends or the
 * survey finds a feature new or gone, and the village service calls {@link #named} when a consumer
 * names a village (since API 2.14). {@link VillagerVillagePublication} captures those village facts
 * in that pass and returns durable events on later server ticks from {@link #maintenance()}.
 * Subscriptions may be opened and closed from
 * any thread; delivery and {@link #replay} happen on the server thread. A listener exception
 * is logged at WARNING with the subscription id and never reaches the roster. Private gift deeds
 * use their own durable stream and are never delivered to the public village listeners.</p>
 */
public final class VillagerResidentEventPublisher
    implements VillagerEventService, VillagerResidentObserver, VillagerVillageEventSink {

    private final VillagerResidentProfiles profiles;
    private final LongSupplier serverTick;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final Map<UUID, VillagerResidentListener> listeners = new ConcurrentHashMap<>();
    private final VillagerPublicationJournal journal;
    private final java.util.function.BooleanSupplier serverThread;
    private java.util.function.Function<String,Optional<List<VillagerEventWitness>>> membership=key->Optional.empty();
    private boolean journalWarned;
    private final VillagerVillagePublication villages;
    private final VillagerGiftPublication gifts;
    private final VillagerMerchantPublication sales;

    /**
     * Creates the publisher.
     *
     * @param profiles profile projection used to describe residents in events
     * @param serverTick current server tick
     * @param clock wall clock
     * @param logger plugin logger for listener failures
     * @param database durable event evidence, not a consumer memory store
     * @param serverThread whether this is the server thread
     */
    public VillagerResidentEventPublisher(
        final VillagerResidentProfiles profiles,
        final LongSupplier serverTick,
        final Supplier<Instant> clock,
        final Logger logger,
        final VillagerDatabase database,
        final java.util.function.BooleanSupplier serverThread
    ) {
        this.profiles = java.util.Objects.requireNonNull(profiles, "profiles");
        this.serverTick = java.util.Objects.requireNonNull(serverTick, "serverTick");
        this.clock = java.util.Objects.requireNonNull(clock, "clock");
        this.logger = java.util.Objects.requireNonNull(logger, "logger");
        this.serverThread=java.util.Objects.requireNonNull(serverThread,"serverThread");
        VillagerPublicationJournal opened=null;
        try { opened=new VillagerPublicationJournal(database,VillagerPublicationJournal.Stream.RESIDENT); }
        catch(IOException failure) { this.failed(failure); }
        this.journal=opened;
        this.villages=new VillagerVillagePublication(profiles,serverTick,clock,logger,database,serverThread);
        VillagerGiftPublication giftWriter = null;
        try {
            giftWriter = new VillagerGiftPublication(database);
        } catch (IOException failure) {
            logger.warning("Private gift history could not open: " + failure.getMessage());
        }
        this.gifts = giftWriter;
        VillagerMerchantPublication salesman = null;
        try { salesman = new VillagerMerchantPublication(database); }
        catch (IOException failure) { logger.warning("Private merchant history could not open: " + failure.getMessage()); }
        this.sales = salesman;
    }

    /** Connects the private writer to the plugin's physical settlement owner.
     * @param host newly constructed runtime hosting the native gift adapter */
    public void connectPlayerWindows(ai.epic.villagers.runtime.VillagerRuntimeHost host) {
        host.installWindowJournals(Optional.ofNullable(gifts).map(writer -> writer::delivered),
            Optional.ofNullable(gifts).map(writer -> writer::delivered),
            Optional.ofNullable(sales).map(writer -> writer::delivered));
    }

    /** Composition-owned at-event recorded membership; UNKNOWN is explicit, never reconstructed on replay. */
    public void membership(java.util.function.Function<String,Optional<List<VillagerEventWitness>>> reader) {
        this.membership=java.util.Objects.requireNonNull(reader);this.villages.membership(reader);
    }
    /** Adopts completed village writes on the server thread, submits pending captures, and maintains journal gaps. */
    public void maintenance() {
        this.villages.maintenance();
        if (this.gifts != null) {
            try {
                this.gifts.maintenance();
            } catch (IOException failure) {
                this.logger.warning("Private gift journal is unavailable: " + failure.getMessage());
            }
        }
        if (this.sales != null) {
            try { this.sales.maintenance(); }
            catch (IOException failure) { this.logger.warning("Private sale journal is unavailable: " + failure.getMessage()); }
        }
        if(this.journal!=null) { try { this.journal.recoverGap(); }catch(IOException failure){this.failed(failure);} }
    }

    @Override
    public VillagerEventSubscription subscribe(final VillagerResidentListener listener) {
        java.util.Objects.requireNonNull(listener, "listener");
        final UUID id = UUID.randomUUID();
        this.listeners.put(id, listener);
        return new VillagerEventSubscription() {
            @Override
            public UUID id() {
                return id;
            }

            @Override
            public void close() {
                VillagerResidentEventPublisher.this.listeners.remove(id);
            }
        };
    }

    @Override
    public ApiResult<VillagerResidentReplay> replay(final Optional<VillagerEventCursor> after,final int maxResults) {
        if(!this.serverThread.getAsBoolean()) { return ApiResult.failure(ApiOutcome.UNAVAILABLE,"server_thread_required","Resident replay must be captured on the server thread."); }
        if(after==null || maxResults<1 || maxResults>REPLAY_EVENT_CAPACITY) { return ApiResult.failure(ApiOutcome.INVALID,"resident_replay_arguments_invalid","A bounded page and optional cursor are required."); }
        if(this.journal==null) { return this.unavailable(); }
        if(after.filter(cursor->cursor.sourceId().equals(this.journal.source()) && cursor.sequence()>this.journal.head()).isPresent()) {
            return ApiResult.failure(ApiOutcome.INVALID,"resident_cursor_invalid","Resident cursor is ahead of confirmed history.");
        }
        try {
            final var page=this.journal.replay(after.map(VillagerEventCursor::sourceId),after.map(VillagerEventCursor::sequence).orElse(0L),maxResults);
            final java.util.Set<VillagerResidentReplay.Gap> gaps=java.util.EnumSet.noneOf(VillagerResidentReplay.Gap.class);
            final var events=new ArrayList<VillagerResidentEvent>();
            if(page.sourceChanged()) { gaps.add(VillagerResidentReplay.Gap.SOURCE_REPLACED); }
            long previous=page.sourceChanged()?0:after.map(VillagerEventCursor::sequence).orElse(0L);
            for(var entry:page.entries()) {
                if(entry.sequence()!=previous+1) { gaps.add(VillagerResidentReplay.Gap.RETENTION_OR_WORLD_RESET); }
                previous=entry.sequence();
                if(entry.isGap()) {
                    gaps.add(switch(entry.gap()) {
                        case "journal_started_prior_history_unknown" -> VillagerResidentReplay.Gap.PRIOR_HISTORY_UNKNOWN;
                        case "previous_writer_session_unconfirmed" -> VillagerResidentReplay.Gap.WRITER_SESSION_UNCONFIRMED;
                        case "append_or_commit_outcome_unconfirmed" -> VillagerResidentReplay.Gap.APPEND_UNCONFIRMED;
                        case "world_history_replaced" -> VillagerResidentReplay.Gap.RETENTION_OR_WORLD_RESET;
                        default -> throw new IOException("Unknown resident evidence gap marker.");
                    });
                }else {
                    final var event=VillagerResidentEventCodec.decode(entry.payload());
                    if(event.sequence()!=entry.sequence() || !event.eventId().equals(entry.event()) || !event.sourceId().equals(page.source())
                        || !event.resident().identityId().toString().equals(entry.subject()) || !world(event.resident()).equals(entry.world())
                        || !event.worldId().equals(entry.world())) { throw new IOException("Resident journal event association mismatch."); }
                    events.add(event);
                }
            }
            if(previous<page.next()) { gaps.add(VillagerResidentReplay.Gap.RETENTION_OR_WORLD_RESET); }
            return ApiResult.success(new VillagerResidentReplay(page.source(),events,new VillagerEventCursor(page.source(),page.next()),page.oldest(),page.head(),gaps));
        }catch(IOException|RuntimeException failure) { this.failed(failure instanceof IOException io?io:new IOException("Resident journal evidence is corrupt/unreadable.",failure));return this.unavailable(); }
    }
    private <T> ApiResult<T> unavailable() { return ApiResult.failure(ApiOutcome.UNAVAILABLE,"resident_replay_unavailable","Resident history is unconfirmed; do not clear or advance a cursor."); }
    private void failed(IOException failure) {
        if(this.journal!=null) { this.journal.unconfirmed(); }
        if(!this.journalWarned) { this.journalWarned=true;this.logger.warning("Resident event journal unavailable; replay remains UNKNOWN: "+failure.getMessage()); }
    }
    private static UUID world(ai.epic.villagers.api.VillagerResidentProfile profile) {
        return UUID.fromString(profile.bedSlotKey().substring(0,profile.bedSlotKey().indexOf(':')));
    }

    @Override public VillagerEventSubscription subscribeVillages(final VillagerVillageListener listener) {return this.villages.subscribe(listener);}
    @Override public ApiResult<ai.epic.villagers.api.VillagerVillageReplay> replayVillages(Optional<VillagerEventCursor> after,int max) {return this.villages.replay(after,max);}
    @Override public void alarm(String key,boolean raised,boolean raid) {
        this.villages.publish(raised?VillagerVillageEventKind.ALARM_RAISED:VillagerVillageEventKind.ALARM_ENDED,key,raised&&raid,Optional.empty(),Optional.empty(),Optional.empty(),Optional.empty());
    }
    @Override public void feature(String key,VillagerVillagePlace place,boolean added) {
        this.villages.publish(added?VillagerVillageEventKind.FEATURE_ADDED:VillagerVillageEventKind.FEATURE_LOST,key,false,Optional.of(place),Optional.empty(),Optional.empty(),Optional.empty());
    }
    /** Publishes the exact name stored or its explicit clear. */
    public void named(String key,Optional<String> name) {this.villages.publish(VillagerVillageEventKind.NAMED,key,false,Optional.empty(),name,Optional.empty(),Optional.empty());}
    @Override public void visitor(String key,ai.epic.villagers.api.VillagerVisit visit,boolean arrived) {
        this.villages.publish(arrived?VillagerVillageEventKind.VISITOR_ARRIVED:VillagerVillageEventKind.VISITOR_LEFT,key,false,Optional.empty(),Optional.empty(),Optional.of(visit),Optional.empty());
    }
    @Override public void kill(String key,ai.epic.villagers.api.VillagerKill kill) {
        this.villages.publish(VillagerVillageEventKind.HOSTILE_KILLED,key,false,Optional.empty(),Optional.empty(),Optional.empty(),Optional.of(kill));
    }

    @Override
    public ApiResult<ai.epic.villagers.api.VillagerGiftReplay> replayGifts(final ai.epic.core.api.PluginKey holder,
            final Optional<VillagerEventCursor> after, final int maxResults) {
        if (!this.serverThread.getAsBoolean() || this.gifts == null) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "gift_replay_unavailable", "The private gift journal requires its owning server thread.");
        }
        return this.gifts.replay(holder, after, maxResults);
    }

    @Override
    public ApiResult<ai.epic.villagers.api.VillagerAcceptedGiftReplay> replayAcceptedGifts(final ai.epic.core.api.PluginKey holder,
            final Optional<VillagerEventCursor> after, final int maxResults) {
        if (!this.serverThread.getAsBoolean() || this.gifts == null) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "gift_replay_unavailable", "The private gift journal requires its owning server thread.");
        }
        return this.gifts.accepted(holder, after, maxResults);
    }

    @Override
    public ApiResult<ai.epic.villagers.api.VillagerMerchantReplay> replayMerchants(ai.epic.core.api.PluginKey holder,
            Optional<VillagerEventCursor> after, int maxResults) {
        if (!this.serverThread.getAsBoolean() || this.sales == null) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "merchant_replay_unavailable", "Private sale history is unavailable.");
        }
        return this.sales.replay(holder, after, maxResults);
    }

    /** Drops the listeners and closes the durable journal writers. */
    public void close() {
        this.listeners.clear();
        this.villages.close();
        if (this.gifts != null) {
            try {
                this.gifts.close();
            } catch (IOException failure) {
                this.logger.warning("Private gift history could not close: " + failure.getMessage());
            }
        }
        if (this.sales != null) {
            try { this.sales.close(); }
            catch (IOException failure) { this.logger.warning("Private sale history could not close: " + failure.getMessage()); }
        }
        if(this.journal!=null) { try { this.journal.close(); }catch(IOException failure){this.failed(failure);} }
    }

    /** @return the number of open subscriptions */
    public int subscriptionCount() {
        return this.listeners.size();
    }

    @Override
    public void residentRecorded(final VillagerResident resident) {
        this.publish(VillagerResidentEventKind.RECORDED, resident, null, null);
    }

    @Override
    public void residentDied(final VillagerResident resident, final String cause) {
        this.publish(VillagerResidentEventKind.DIED, resident, null, cause);
    }

    @Override
    public void residentReplaced(
        final VillagerResident previous,
        final VillagerResident replacement
    ) {
        this.publish(VillagerResidentEventKind.REPLACED, replacement, previous, null);
    }

    @Override
    public void residentRemoved(final VillagerResident resident) {
        this.publish(VillagerResidentEventKind.REMOVED, resident, null, null);
    }

    /**
     * Publishes a change of a resident's hunger (Villagers API 3.1), from the runtime's meal breaks.
     *
     * @param resident the resident
     * @param kind {@code STARVING}, {@code AT_THE_EDGE} or {@code FED}
     */
    public void hunger(final VillagerResident resident, final VillagerResidentEventKind kind) {
        if (kind != VillagerResidentEventKind.STARVING && kind != VillagerResidentEventKind.AT_THE_EDGE
            && kind != VillagerResidentEventKind.FED) {
            throw new IllegalArgumentException("Not a hunger event: " + kind);
        }
        this.publish(kind, resident, null, null);
    }

    private void publish(
        final VillagerResidentEventKind kind,
        final VillagerResident resident,
        final VillagerResident predecessor,
        final String deathCause
    ) {
        if(this.journal==null) { return; }
        final VillagerResidentEvent event;
        try {
            this.journal.recoverGap();
            final var subject=this.profiles.of(resident);
            Optional<List<VillagerEventWitness>> members;
            try { members=this.membership.apply(subject.villageKey()).filter(known->known.size()<=MAX_EVENT_MEMBERS && known.stream()
                .map(VillagerEventWitness::characterId).distinct().count()==known.size()); }
            catch(RuntimeException unavailable) { members=Optional.empty(); }
            if(kind==VillagerResidentEventKind.DIED || kind==VillagerResidentEventKind.REMOVED) {
                members=members.map(known->known.stream().filter(member->!member.characterId().equals(subject.identityId())).toList());
            }
            event=new VillagerResidentEvent(this.journal.nextSequence(),this.journal.source(),UUID.randomUUID(),world(subject),kind,subject,
                Optional.ofNullable(predecessor).map(this.profiles::of),Optional.ofNullable(deathCause),this.serverTick.getAsLong(),this.clock.get(),members);
            this.journal.append(event.eventId(),world(subject),subject.identityId().toString(),VillagerResidentEventCodec.encode(event));
        }catch(IOException|RuntimeException failure) { this.failed(failure instanceof IOException io?io:new IOException("Resident event could not be captured.",failure));return; }
        for (Map.Entry<UUID, VillagerResidentListener> entry : this.listeners.entrySet()) {
            try {
                entry.getValue().onResidentEvent(event);
            } catch (RuntimeException | LinkageError failure) {
                this.logger.log(
                    Level.WARNING,
                    "Villagers resident listener " + entry.getKey() + " failed on " + kind + ".",
                    failure
                );
            }
        }
    }
}
