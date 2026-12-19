package ai.epic.villagers.runtime;

import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationState;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Terminal outcomes of the navigation requests Villagers submitted, learned from Core's
 * {@code NAVIGATION} events instead of polling each request every pass.
 *
 * <p>A coordinator {@link #watch}es a request id as soon as Core accepts it; Core publishes one
 * event per request when it ends, the request id as stable reference, whose typed
 * {@code CoreEventDetail.NavigationEnded} (API 2.34) names the terminal state, and
 * {@link #onEvent} records it for watched ids. Core can end a request inside {@code submit} (an
 * actor whose body is unavailable fails at once), before the caller could watch it, so the last
 * {@link #RECENT_UNWATCHED} ends of unwatched ids, which also include other plugins' requests
 * and Core's own approaches, are remembered and {@link #watch} adopts a matching one.
 * {@link #outcome} is empty while a watched request is still running and reports an id nobody
 * watches as ended ({@code not_watched}), the same conservative answer a forgotten status read
 * used to give. Each coordinator {@link #forget}s an id once it has acted on its end, which keeps
 * the map bounded by the requests in flight. Server-thread only.</p>
 */
public final class VillagerNavigationOutcomes {
    /** Unwatched request ends remembered for a watch that follows its own submission. */
    static final int RECENT_UNWATCHED = 64;

    private final Map<NavigationRequestId, Optional<Outcome>> watched = new HashMap<>();
    private final LinkedHashMap<NavigationRequestId, Outcome> recentUnwatched =
        new LinkedHashMap<>(16, 0.75F, false) {
            @Override
            protected boolean removeEldestEntry(final Map.Entry<NavigationRequestId, Outcome> eldest) {
                return this.size() > RECENT_UNWATCHED;
            }
        };

    /**
     * Starts waiting for a request's end.
     *
     * @param requestId request Core accepted
     */
    public void watch(final NavigationRequestId requestId) {
        Objects.requireNonNull(requestId, "requestId");
        this.watched.putIfAbsent(requestId, Optional.ofNullable(this.recentUnwatched.remove(requestId)));
    }

    /**
     * Reports how a request ended.
     *
     * @param requestId watched request
     * @return the terminal outcome, or empty while the request is still running
     */
    public Optional<Outcome> outcome(final NavigationRequestId requestId) {
        final Optional<Outcome> recorded = this.watched.get(requestId);
        if (recorded == null) {
            return Optional.of(new Outcome(NavigationState.CANCELLED, "not_watched", Optional.empty()));
        }
        return recorded;
    }

    /**
     * Reports whether a request has ended.
     *
     * @param requestId watched request
     * @return true once Core published its end, or when nobody watches it
     */
    public boolean ended(final NavigationRequestId requestId) {
        return this.outcome(requestId).isPresent();
    }

    /**
     * Stops tracking a request.
     *
     * @param requestId request id
     */
    public void forget(final NavigationRequestId requestId) {
        if (requestId != null) {
            this.watched.remove(requestId);
        }
    }

    /** Forgets every tracked request. */
    public void clear() {
        this.watched.clear();
        this.recentUnwatched.clear();
    }

    /** @return requests currently tracked, ended or not */
    int trackedCount() {
        return this.watched.size();
    }

    /**
     * Records a {@code NAVIGATION} event for a watched request.
     *
     * @param event Core event
     */
    public void onEvent(final CoreEvent event) {
        if (event.stableReference().isEmpty()
            || !(event.detail().orElse(null) instanceof CoreEventDetail.NavigationEnded ended)) {
            return;
        }
        final NavigationRequestId requestId;
        try {
            requestId = new NavigationRequestId(UUID.fromString(event.stableReference().orElseThrow()));
        } catch (IllegalArgumentException malformed) {
            return;
        }
        final Outcome outcome = new Outcome(ended.state(), event.code(), ended.failure());
        if (this.watched.containsKey(requestId)) {
            this.watched.put(requestId, Optional.of(outcome));
        } else {
            this.recentUnwatched.put(requestId, outcome);
        }
    }

    /**
     * How one request ended.
     *
     * @param state {@code ARRIVED}, {@code CANCELLED}, or {@code FAILED}
     * @param code Core's event code, or {@code not_watched}; a log string, which no behaviour may hang on
     * @param failure Core's typed reason for a failed walk, empty for any other end or when Core gave none
     */
    public record Outcome(NavigationState state, String code, Optional<ai.epic.core.api.navigation.NavigationFailureReason> failure) {
        /** Validates the components. */
        public Outcome {
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(code, "code");
            Objects.requireNonNull(failure, "failure");
        }

        /** @return whether the request reached its goal */
        public boolean arrived() {
            return this.state == NavigationState.ARRIVED;
        }
    }
}
