package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.trade.ExchangeRequestId;
import ai.epic.villagers.api.VillagerEventSubscription;
import ai.epic.villagers.api.VillagerRequestId;
import ai.epic.villagers.api.VillagerRequestListener;
import ai.epic.villagers.api.VillagerRequestState;
import ai.epic.villagers.api.VillagerRequestStatus;
import ai.epic.villagers.api.VillagerResidentRequest;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Owns the state of every resident request (Villagers API 2.3): the live request of each resident,
 * the recently ended ones, and the listeners told of each end.
 *
 * <p>Pure state with no Core or Bukkit calls. {@link VillagerResidentRequests} records accepted
 * requests here after its policy checks; {@link VillagerRequestRunner} moves them through
 * {@code RUNNING} and ends them; the public {@code DefaultVillagerRequestService} reads statuses and
 * subscribes listeners here; the runtime host reads {@link #activeActorIds()} so every other owner
 * leaves a requested resident alone, as it does for a conversation hold. One live request per
 * resident; recording a second one for the same resident is refused, so its caller ends the first
 * one. Ended requests are kept for {@link #ENDED_HISTORY} lookups. A listener runs synchronously
 * inside {@link #end}; its exception, or a linkage error from a consumer's classes, is logged and the other
 * listeners still run. Server-thread
 * only, except {@link #subscribe} and closing a subscription, which may happen from any thread.</p>
 */
public final class VillagerRequestRegistry {
    /** Ended requests kept for status reads. */
    static final int ENDED_HISTORY = 128;

    private final Logger logger;
    private final Map<VillagerRequestId,VillagerPlayerItemAuthority.Intent> authorities = new HashMap<>();
    private final Map<ActorId, VillagerRequestId> liveByActor = new HashMap<>();
    private final Map<VillagerRequestId, Entry> live = new LinkedHashMap<>();
    private final LinkedHashMap<VillagerRequestId, VillagerRequestStatus> ended =
        new LinkedHashMap<>(16, 0.75F, false) {
            @Override
            protected boolean removeEldestEntry(final Map.Entry<VillagerRequestId, VillagerRequestStatus> eldest) {
                return this.size() > ENDED_HISTORY;
            }
        };
    private final List<Registration> listeners = new CopyOnWriteArrayList<>();

    /**
     * Creates the registry.
     *
     * @param logger where a failing listener is reported
     */
    public VillagerRequestRegistry(final Logger logger) {
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Records an accepted request as the resident's live one.
     *
     * @param request the validated request
     * @param currentTick server tick of acceptance
     * @return the {@code ACCEPTED} status
     * @throws IllegalStateException when the resident already has a live request
     */
    public VillagerRequestStatus accept(final VillagerResidentRequest request, final long currentTick) {
        return this.accept(request,currentTick,VillagerRequestId.random(),null);
    }

    VillagerRequestStatus accept(final VillagerResidentRequest request,final long currentTick,
        final VillagerRequestId id,final VillagerPlayerItemAuthority.Intent authority) {
        if(this.live.containsKey(id)||this.ended.containsKey(id)){throw new IllegalStateException("Original request already retained.");}
        if (this.liveByActor.containsKey(request.actorId())) {
            throw new IllegalStateException("The resident already has a live request; end it first.");
        }
        final VillagerRequestStatus status = new VillagerRequestStatus(
            id, request.holder(), request.actorId(), request.identityId(),
            request.playerId(), request.action().kind(), VillagerRequestState.ACCEPTED, "accepted",
            Optional.empty(), currentTick, currentTick + request.maxTicks(), OptionalLong.empty()
        );
        if(authority!=null){this.authorities.put(id,authority);}
        this.live.put(status.requestId(), new Entry(request, status));
        this.liveByActor.put(request.actorId(), status.requestId());
        return status;
    }

    Optional<VillagerPlayerItemAuthority.Intent> authority(VillagerRequestId id){return Optional.ofNullable(this.authorities.get(id));}

    /**
     * Records what a live request is doing now.
     *
     * @param requestId live request
     * @param code what the resident is doing, such as {@code following}
     * @param exchangeId Core's exchange for an item request once submitted, or empty to keep the
     *     one recorded
     * @return the {@code RUNNING} status, or empty when the request is not live
     */
    public Optional<VillagerRequestStatus> progress(
        final VillagerRequestId requestId,
        final String code,
        final Optional<ExchangeRequestId> exchangeId
    ) {
        final Entry entry = this.live.get(requestId);
        if (entry == null) {
            return Optional.empty();
        }
        final VillagerRequestStatus current = entry.status();
        final VillagerRequestStatus running = new VillagerRequestStatus(
            current.requestId(), current.holder(), current.actorId(), current.identityId(), current.playerId(),
            current.kind(), VillagerRequestState.RUNNING, code, exchangeId.or(current::exchangeId),
            current.submittedTick(), current.expiresTick(), OptionalLong.empty()
        );
        this.live.put(requestId, new Entry(entry.request(), running));
        return Optional.of(running);
    }

    /**
     * Ends a live request and tells every listener.
     *
     * @param requestId live request
     * @param state terminal state
     * @param code why it ended
     * @param currentTick server tick of the end
     * @return the terminal status, or empty when the request is not live
     */
    public Optional<VillagerRequestStatus> end(
        final VillagerRequestId requestId,
        final VillagerRequestState state,
        final String code,
        final long currentTick
    ) {
        if (!state.terminal()) {
            throw new IllegalArgumentException("A request ends in a terminal state.");
        }
        final Entry entry = this.live.remove(requestId);
        if (entry == null) {
            return Optional.empty();
        }
        this.liveByActor.remove(entry.request().actorId());
        final VillagerRequestStatus current = entry.status();
        final VillagerRequestStatus terminal = new VillagerRequestStatus(
            current.requestId(), current.holder(), current.actorId(), current.identityId(), current.playerId(),
            current.kind(), state, code, current.exchangeId(), current.submittedTick(), current.expiresTick(),
            OptionalLong.of(currentTick)
        );
        this.ended.put(requestId, terminal);
        for (Registration registration : this.listeners) {
            try {
                registration.listener().onRequestEnded(terminal);
            } catch (RuntimeException | LinkageError failure) {
                // A LinkageError is a listener of a plugin unloaded while the server runs; it must not end the pass.
                this.logger.log(Level.WARNING, "A Villagers request listener failed.", failure);
            }
        }
        this.authorities.remove(requestId);
        return Optional.of(terminal);
    }

    /**
     * Reads a request, live or recently ended.
     *
     * @param requestId request identity
     * @return the status, or empty when unknown or aged out
     */
    public Optional<VillagerRequestStatus> status(final VillagerRequestId requestId) {
        final Entry entry = this.live.get(requestId);
        return entry != null ? Optional.of(entry.status()) : Optional.ofNullable(this.ended.get(requestId));
    }

    /**
     * Reads a live request with the request it was accepted for.
     *
     * @param requestId request identity
     * @return the live entry, or empty
     */
    public Optional<Entry> live(final VillagerRequestId requestId) {
        return Optional.ofNullable(this.live.get(requestId));
    }

    /**
     * Reads a resident's live request.
     *
     * @param actorId the resident
     * @return the live entry, or empty
     */
    public Optional<Entry> liveFor(final ActorId actorId) {
        return Optional.ofNullable(this.liveByActor.get(actorId)).map(this.live::get);
    }

    /** @return every live request, oldest first */
    public List<Entry> liveEntries() {
        return List.copyOf(this.live.values());
    }

    /** @return residents with a live request */
    public Set<ActorId> activeActorIds() {
        return Set.copyOf(this.liveByActor.keySet());
    }

    /**
     * Subscribes to every request's end.
     *
     * @param listener callback
     * @return the subscription
     */
    public VillagerEventSubscription subscribe(final VillagerRequestListener listener) {
        final Registration registration = new Registration(UUID.randomUUID(), Objects.requireNonNull(listener, "listener"));
        this.listeners.add(registration);
        return new VillagerEventSubscription() {
            @Override
            public UUID id() {
                return registration.id();
            }

            @Override
            public void close() {
                VillagerRequestRegistry.this.listeners.remove(registration);
            }
        };
    }

    /**
     * One live request.
     *
     * @param request what was asked
     * @param status where it stands
     */
    public record Entry(VillagerResidentRequest request, VillagerRequestStatus status) {
        /** Validates both components. */
        public Entry {
            Objects.requireNonNull(request, "request");
            Objects.requireNonNull(status, "status");
        }
    }

    private record Registration(UUID id, VillagerRequestListener listener) {
    }
}
