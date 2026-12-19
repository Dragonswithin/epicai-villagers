package ai.epic.villagers.core;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.event.CoreEventListener;
import ai.epic.core.api.event.EventService;
import ai.epic.core.api.event.EventSubscription;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Owns Villagers' single subscription to Core's event stream and routes each event to the
 * handlers registered for its kind.
 *
 * <p>Core delivers events on the server thread in sequence order and permanently drops a
 * listener that throws, so every handler runs inside its own guard: a failing handler is
 * logged once and the event still reaches the others. Handlers are registered with
 * {@link #on} before {@link #open}, which subscribes for exactly the kinds that have a handler;
 * {@link #close} ends the subscription and may be called repeatedly. Handlers must not block
 * and must tolerate events for actors and requests Villagers does not own, because Core
 * publishes every plugin's events to every subscriber.</p>
 */
public final class VillagerCoreEventRouter {
    private final EventService events;
    private final Logger logger;
    private final Map<CoreEventKind, List<NamedHandler>> handlers =
        new EnumMap<>(CoreEventKind.class);
    private final Set<String> failedHandlers = new HashSet<>();
    private EventSubscription subscription;

    /**
     * Creates an unopened router.
     *
     * @param events Core event service
     * @param logger plugin logger for handler failures
     */
    public VillagerCoreEventRouter(final EventService events, final Logger logger) {
        this.events = Objects.requireNonNull(events, "events");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Registers a handler for one event kind.
     *
     * @param kind Core event family
     * @param name stable handler name used in failure logs
     * @param handler server-thread, non-blocking handler
     * @return this router
     * @throws IllegalStateException when the router is already open
     */
    public VillagerCoreEventRouter on(
        final CoreEventKind kind,
        final String name,
        final CoreEventListener handler
    ) {
        if (this.subscription != null) {
            throw new IllegalStateException("Handlers must be registered before the router opens.");
        }
        this.handlers.computeIfAbsent(Objects.requireNonNull(kind, "kind"), ignored -> new ArrayList<>())
            .add(new NamedHandler(Objects.requireNonNull(name, "name"), Objects.requireNonNull(handler, "handler")));
        return this;
    }

    /**
     * Subscribes to Core for every kind with a handler.
     *
     * @return the accepted subscription, or Core's typed refusal
     */
    public ApiResult<EventSubscription> open() {
        if (this.subscription != null) {
            return ApiResult.success(this.subscription);
        }
        if (this.handlers.isEmpty()) {
            throw new IllegalStateException("The event router has no handlers to subscribe.");
        }
        final ApiResult<EventSubscription> result = this.events.subscribe(
            VillagerOwnership.PLUGIN_KEY, Set.copyOf(this.handlers.keySet()), this::dispatch
        );
        result.value().ifPresent(opened -> this.subscription = opened);
        return result;
    }

    /** Ends the subscription; later events are not delivered. */
    public void close() {
        if (this.subscription != null) {
            this.subscription.close();
            this.subscription = null;
        }
    }

    /**
     * Delivers one event to every handler of its kind, isolating handler failures.
     *
     * @param event Core event
     */
    void dispatch(final CoreEvent event) {
        for (NamedHandler handler : this.handlers.getOrDefault(event.kind(), List.of())) {
            try {
                handler.listener().onCoreEvent(event);
            } catch (RuntimeException | LinkageError failure) {
                if (this.failedHandlers.add(handler.name())) {
                    this.logger.log(
                        Level.SEVERE,
                        "EpicAI Villagers event handler `" + handler.name() + "` failed on Core event "
                            + event.kind() + " " + event.code() + "; later failures are not logged.",
                        failure
                    );
                }
            }
        }
    }

    private record NamedHandler(String name, CoreEventListener listener) {
    }
}
