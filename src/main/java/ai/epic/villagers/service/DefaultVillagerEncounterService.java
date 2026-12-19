package ai.epic.villagers.service;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerDeal;
import ai.epic.villagers.api.VillagerEncounter;
import ai.epic.villagers.api.VillagerEncounterEvent;
import ai.epic.villagers.api.VillagerEncounterEventKind;
import ai.epic.villagers.api.VillagerEncounterId;
import ai.epic.villagers.api.VillagerEncounterJoin;
import ai.epic.villagers.api.VillagerEngagementService;
import ai.epic.villagers.api.VillagerEncounterListener;
import ai.epic.villagers.api.VillagerEncounterService;
import ai.epic.villagers.api.VillagerEventSubscription;
import ai.epic.villagers.runtime.VillagerResidentEncounters;
import ai.epic.villagers.runtime.VillagerEncounterGuests;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Public encounter service (Villagers API 2.9): checks the thread and, for {@link #extend}, the holder
 * and range, then reads or extends encounters in the runtime host's {@link VillagerResidentEncounters},
 * which it resolves on each call because the service is registered before the host exists. It is
 * also the host's {@link VillagerResidentEncounters.Sink}: each start, extension, end and deal becomes a
 * {@link VillagerEncounterEvent}, kept in a bounded replay history and delivered to every listener on
 * the server thread. From the deal events it keeps each character's last
 * {@link VillagerEncounterService#DEAL_HISTORY} final deals for {@link #deals}, newest first (API 2.13). A listener exception is logged at WARNING with its subscription id and never
 * reaches the host's pass. Subscriptions may be opened and closed from any thread.
 */
public final class DefaultVillagerEncounterService implements VillagerEncounterService, VillagerResidentEncounters.Sink {
    private final Supplier<Optional<VillagerResidentEncounters>> encounters;
    private final LongSupplier serverTick;
    private final Supplier<Instant> clock;
    private final BooleanSupplier serverThread;
    private final Logger logger;
    private final Map<UUID, VillagerEncounterListener> listeners = new ConcurrentHashMap<>();
    private final ArrayDeque<VillagerEncounterEvent> history = new ArrayDeque<>();
    private final Map<UUID, ArrayDeque<VillagerDeal>> deals = new java.util.HashMap<>();
    private long sequence;

    /**
     * Creates the service.
     *
     * @param encounters the running host's encounters, empty while it is not running
     * @param serverTick current server tick
     * @param clock wall clock
     * @param serverThread reports whether the caller is on the server thread
     * @param logger plugin logger for listener failures
     */
    public DefaultVillagerEncounterService(
        final Supplier<Optional<VillagerResidentEncounters>> encounters,
        final LongSupplier serverTick,
        final Supplier<Instant> clock,
        final BooleanSupplier serverThread,
        final Logger logger
    ) {
        this.encounters = Objects.requireNonNull(encounters, "encounters");
        this.serverTick = Objects.requireNonNull(serverTick, "serverTick");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.serverThread = Objects.requireNonNull(serverThread, "serverThread");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    @Override
    public ApiResult<List<VillagerEncounter>> current() {
        if (!this.serverThread.getAsBoolean()) {
            return offThread();
        }
        return this.encounters.get().map(found -> ApiResult.success(found.current())).orElseGet(DefaultVillagerEncounterService::notRunning);
    }

    @Override
    public ApiResult<VillagerEncounter> get(final VillagerEncounterId encounterId) {
        if (!this.serverThread.getAsBoolean()) {
            return offThread();
        }
        if (encounterId == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "encounter_required", "An encounter is required.");
        }
        return this.encounters.get()
            .map(found -> found.get(encounterId).map(ApiResult::success).orElseGet(DefaultVillagerEncounterService::notFound))
            .orElseGet(DefaultVillagerEncounterService::notRunning);
    }

    @Override
    public ApiResult<VillagerEncounter> extend(final PluginKey holder, final VillagerEncounterId encounterId, final int ticks) {
        if (!this.serverThread.getAsBoolean()) {
            return offThread();
        }
        if (holder == null || encounterId == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "encounter_arguments_required", "Holder and encounter are required.");
        }
        if (!HOLDER.equals(holder)) {
            return ApiResult.failure(ApiOutcome.UNAUTHORIZED, "holder_not_allowed", "Only " + HOLDER.value() + " may extend encounters.");
        }
        if (ticks < 1 || ticks > MAX_ENCOUNTER_TICKS) {
            return ApiResult.failure(ApiOutcome.INVALID, "extension_out_of_range", "Extend by 1 to " + MAX_ENCOUNTER_TICKS + " ticks.");
        }
        return this.encounters.get()
            .map(found -> found.extend(encounterId, ticks, this.serverTick.getAsLong())
                .map(ApiResult::success).orElseGet(DefaultVillagerEncounterService::notFound))
            .orElseGet(DefaultVillagerEncounterService::notRunning);
    }

    @Override
    public ApiResult<VillagerEncounterJoin> join(final PluginKey holder, final VillagerEncounterId id, final ActorId clicked,
                                                 final UUID player, final int maxTicks) {
        return this.withGuests(holder, player, id != null && clicked != null && validTicks(maxTicks),
            guests -> guests.join(id, clicked, player, maxTicks, this.serverTick.getAsLong()));
    }

    @Override
    public ApiResult<VillagerEncounterJoin> joinStatus(final PluginKey holder, final UUID token, final UUID player) {
        return this.withGuests(holder, player, token != null, guests -> guests.status(token, player, 0, this.serverTick.getAsLong()));
    }

    @Override
    public ApiResult<VillagerEncounterJoin> renewJoin(final PluginKey holder, final UUID token, final UUID player, final int maxTicks) {
        return this.withGuests(holder, player, token != null && validTicks(maxTicks),
            guests -> guests.status(token, player, maxTicks, this.serverTick.getAsLong()));
    }

    @Override
    public ApiResult<VillagerEncounterJoin> leaveJoin(final PluginKey holder, final UUID token, final UUID player) {
        return this.withGuests(holder, player, token != null, guests -> guests.leave(token, player, this.serverTick.getAsLong()));
    }

    private static boolean validTicks(final int ticks) {
        return ticks >= 1 && ticks <= VillagerEngagementService.MAX_ENGAGEMENT_TICKS;
    }

    private ApiResult<VillagerEncounterJoin> withGuests(final PluginKey holder, final UUID player, final boolean valid,
        final java.util.function.Function<VillagerEncounterGuests, ApiResult<VillagerEncounterJoin>> action) {
        if (!this.serverThread.getAsBoolean()) {
            return offThread();
        }
        if (!HOLDER.equals(holder)) {
            return ApiResult.failure(ApiOutcome.UNAUTHORIZED, "holder_not_allowed", "Only the dialogue holder may manage player joins.");
        }
        if (player == null || !valid) {
            return ApiResult.failure(ApiOutcome.INVALID, "invalid_encounter_join", "The original actors, player token, and a valid lease are required.");
        }
        return this.encounters.get().map(VillagerResidentEncounters::guests).map(action).orElseGet(DefaultVillagerEncounterService::notRunning);
    }

    @Override
    public ApiResult<List<VillagerDeal>> deals(final UUID identityId) {
        if (!this.serverThread.getAsBoolean()) {
            return offThread();
        }
        if (identityId == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "identity_required", "A character is required.");
        }
        return ApiResult.success(List.copyOf(this.deals.getOrDefault(identityId, new ArrayDeque<>())));
    }

    @Override
    public VillagerEventSubscription subscribe(final VillagerEncounterListener listener) {
        Objects.requireNonNull(listener, "listener");
        final UUID id = UUID.randomUUID();
        this.listeners.put(id, listener);
        return new VillagerEventSubscription() {
            @Override
            public UUID id() {
                return id;
            }

            @Override
            public void close() {
                DefaultVillagerEncounterService.this.listeners.remove(id);
            }
        };
    }

    @Override
    public List<VillagerEncounterEvent> recent(final long afterSequenceExclusive, final int maxResults) {
        if (maxResults < 1) {
            throw new IllegalArgumentException("maxResults must be at least 1.");
        }
        return this.history.stream().filter(event -> event.sequence() > afterSequenceExclusive).limit(maxResults).toList();
    }

    @Override
    public void encounter(final VillagerEncounterEventKind kind, final VillagerEncounter encounter, final Optional<String> endReason) {
        final VillagerEncounterEvent event = new VillagerEncounterEvent(
            ++this.sequence, kind, encounter, endReason, this.serverTick.getAsLong(), this.clock.get()
        );
        this.history.addLast(event);
        encounter.deal().filter(deal -> kind == VillagerEncounterEventKind.DEAL && deal.outcome().isFinal()).ifPresent(deal -> {
            for (UUID identityId : List.of(deal.seller().identityId(), deal.buyer().identityId())) {
                final ArrayDeque<VillagerDeal> kept = this.deals.computeIfAbsent(identityId, ignored -> new ArrayDeque<>());
                kept.removeIf(old -> old.dealId().equals(deal.dealId()));
                kept.addFirst(deal);
                while (kept.size() > DEAL_HISTORY) {
                    kept.removeLast();
                }
            }
        });
        while (this.history.size() > RECENT_EVENT_CAPACITY) {
            this.history.removeFirst();
        }
        for (Map.Entry<UUID, VillagerEncounterListener> entry : this.listeners.entrySet()) {
            try {
                entry.getValue().onEncounterEvent(event);
            } catch (RuntimeException | LinkageError failure) {
                this.logger.log(Level.WARNING, "Villagers encounter listener " + entry.getKey() + " failed on " + kind + ".", failure);
            }
        }
    }

    /** Drops every listener; retained history stays readable. */
    public void close() {
        this.listeners.clear();
    }

    private static <T> ApiResult<T> notFound() {
        return ApiResult.failure(ApiOutcome.NOT_FOUND, "encounter_not_found", "That encounter is not under way.");
    }

    private static <T> ApiResult<T> notRunning() {
        return ApiResult.failure(ApiOutcome.UNAVAILABLE, "villagers_runtime_not_started", "The Villagers runtime is not running.");
    }

    private static <T> ApiResult<T> offThread() {
        return ApiResult.failure(ApiOutcome.UNAVAILABLE, "server_thread_required", "Villagers encounters must be used on the server thread.");
    }
}
