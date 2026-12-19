package ai.epic.villagers.runtime;

import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Terminal outcomes of the world actions, pickups, container transfers, crafts, entity
 * interactions and exchanges Villagers submitted, learned from Core's {@code WORLD_ACTION},
 * {@code INVENTORY}, {@code CONTROL} and {@code EXCHANGE} events.
 *
 * <p>Core publishes one event when each of these requests ends, with the request id as stable
 * reference and a typed {@code CoreEventDetail.RequestEnded} (API 2.34) naming its
 * {@link #FAMILIES family}, whether it completed, and the failure detail; the code
 * ({@code world_action_completed}, {@code pickup_failed_<detail>}, ...) is kept for logs. A caller
 * watches the request id through {@link #watch(UUID)} (its UUID) when Core accepts the request, reads
 * {@link #outcome} until it is present, and {@link #forget}s it after acting. An end for an id
 * nobody watches is kept among the last {@link #RECENT_UNWATCHED}, because Core may end a
 * request before its submitter has watched it, and {@link #watch(UUID)} adopts it. A ground repair may
 * sample its world clock when the terminal event arrives even while village duties sleep. Server-thread
 * only.</p>
 */
public final class VillagerWorkOutcomes {
    /** The request families Villagers submits and follows here; bed entries have their own owner. */
    static final Set<CoreEventDetail.RequestFamily> FAMILIES = Set.of(
        CoreEventDetail.RequestFamily.WORLD_ACTION, CoreEventDetail.RequestFamily.PICKUP,
        CoreEventDetail.RequestFamily.CONTAINER_TRANSFER, CoreEventDetail.RequestFamily.ENTITY_INTERACTION,
        CoreEventDetail.RequestFamily.EXCHANGE, CoreEventDetail.RequestFamily.CRAFT
    );

    /** Unwatched request ends remembered for a watch that follows its own submission. */
    static final int RECENT_UNWATCHED = 64;

    private final Map<UUID, Optional<Outcome>> watched = new HashMap<>();
    private final Map<UUID, Runnable> onTerminal = new HashMap<>();
    private final LinkedHashMap<UUID, Outcome> recentUnwatched = new LinkedHashMap<>(16, 0.75F, false) {
        @Override
        protected boolean removeEldestEntry(final Map.Entry<UUID, Outcome> eldest) {
            return this.size() > RECENT_UNWATCHED;
        }
    };

    /**
     * Starts waiting for a request's end.
     *
     * @param requestId the accepted request's UUID
     */
    public void watch(final UUID requestId) {
        Objects.requireNonNull(requestId, "requestId");
        this.watched.putIfAbsent(requestId, Optional.ofNullable(this.recentUnwatched.remove(requestId)));
    }

    /**
     * Watches a request and samples the submitting world's game clock on terminal event delivery.
     * The optional observer runs once, on the server thread, and must not perform I/O.
     * @param requestId accepted request
     * @param sampleClock nonblocking observation, also run if submit ended synchronously before watch
     */
    void watch(final UUID requestId, final Runnable sampleClock) {
        this.watch(requestId);
        if (this.watched.get(requestId).isPresent()) sampleClock.run();
        else this.onTerminal.put(requestId, sampleClock);
    }

    /**
     * Reports how a request ended.
     *
     * @param requestId watched request UUID
     * @return the outcome, or empty while the request runs; an unwatched id reads failed
     *     {@code not_watched}
     */
    public Optional<Outcome> outcome(final UUID requestId) {
        final Optional<Outcome> recorded = this.watched.get(requestId);
        return recorded == null ? Optional.of(new Outcome(false, "not_watched")) : recorded;
    }

    /**
     * Stops tracking a request.
     *
     * @param requestId request UUID, possibly null
     */
    public void forget(final UUID requestId) {
        if (requestId != null) {
            this.watched.remove(requestId);
            this.onTerminal.remove(requestId);
        }
    }

    /** Forgets every tracked request. */
    public void clear() {
        this.watched.clear();
        this.onTerminal.clear();
        this.recentUnwatched.clear();
    }

    /**
     * Records the end of a request of one of the {@link #FAMILIES}.
     *
     * @param event Core event; anything else is ignored
     */
    public void onEvent(final CoreEvent event) {
        if (event.stableReference().isEmpty()
            || !(event.detail().orElse(null) instanceof CoreEventDetail.RequestEnded ended)
            || !FAMILIES.contains(ended.family())) {
            return;
        }
        final UUID requestId;
        try {
            requestId = UUID.fromString(event.stableReference().orElseThrow());
        } catch (IllegalArgumentException malformed) {
            return;
        }
        final Outcome outcome = new Outcome(ended.completed(), event.code());
        if (this.watched.containsKey(requestId)) {
            this.watched.put(requestId, Optional.of(outcome));
            final Runnable observer = this.onTerminal.remove(requestId);
            if (observer != null) observer.run();
        } else {
            this.recentUnwatched.put(requestId, outcome);
        }
    }

    /**
     * How one request ended.
     *
     * @param completed whether Core committed it
     * @param code Core's event code, or {@code not_watched}
     */
    public record Outcome(boolean completed, String code) {
        /** Validates the code. */
        public Outcome {
            Objects.requireNonNull(code, "code");
        }
    }
}
