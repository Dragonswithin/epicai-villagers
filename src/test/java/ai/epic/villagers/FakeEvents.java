package ai.epic.villagers;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ReflexEpisodeKind;
import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.core.api.event.CoreEventKind;
import ai.epic.core.api.event.CoreEventListener;
import ai.epic.core.api.event.EventCursor;
import ai.epic.core.api.event.EventJournalRetention;
import ai.epic.core.api.event.EventRetention;
import ai.epic.core.api.event.EventService;
import ai.epic.core.api.event.EventSubscription;
import ai.epic.core.api.navigation.NavigationState;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Event-service double that delivers published events synchronously, part of
 * {@link VillagerCoreApiFixture}.
 *
 * <p>{@link #publish} builds the next sequenced {@link CoreEvent} and hands it to every open
 * subscription whose kinds include it, as Core does on the server thread; the other fakes call
 * it when their requests end. Each event carries the typed {@link CoreEventDetail} that
 * {@code docs/API.md} of EpicAI-Core documents for its code (API 2.34): lifecycle transitions
 * and a death's damage type (a lost body's {@code actor_body_missing} too, API 2.103), navigation ends, reflex episode changes, bed wakes, and the ends of
 * directed requests by family; a test passes the detail itself for an event whose detail says
 * more than its code (a player interaction). Unlike Core, a throwing listener propagates to the
 * test so a handler bug fails loudly. Nothing is retained: the recent-event read is empty,
 * retention reports no retained events, and the durable journal is unsupported.</p>
 */
public final class FakeEvents implements EventService {
    public final List<CoreEvent> published = new ArrayList<>();
    private final List<Subscription> subscriptions = new ArrayList<>();
    private final UUID bootId = UUID.randomUUID();
    private long sequence;

    /**
     * Publishes one event, with the detail Core reads from its code, to the matching
     * subscriptions.
     *
     * @param kind event family
     * @param actorId related actor, or null
     * @param reference stable reference, or null
     * @param code event code
     */
    public void publish(final CoreEventKind kind, final ActorId actorId, final String reference, final String code) {
        this.publish(kind, actorId, reference, code, detail(kind, code).orElse(null));
    }

    /**
     * Publishes one event with an explicit detail.
     *
     * @param kind event family
     * @param actorId related actor, or null
     * @param reference stable reference, or null
     * @param code event code
     * @param detail typed detail, or null for none
     */
    public void publish(
        final CoreEventKind kind,
        final ActorId actorId,
        final String reference,
        final String code,
        final CoreEventDetail detail
    ) {
        final CoreEvent event = new CoreEvent(
            this.sequence++, kind, Optional.ofNullable(actorId), Optional.ofNullable(reference), code,
            this.sequence, Instant.now(), Optional.ofNullable(detail), this.bootId
        );
        this.published.add(event);
        for (Subscription subscription : List.copyOf(this.subscriptions)) {
            if (subscription.open && subscription.kinds.contains(kind)) {
                subscription.listener.onCoreEvent(event);
            }
        }
    }

    /** The documented typed reading of one code. */
    private static Optional<CoreEventDetail> detail(final CoreEventKind kind, final String code) {
        return switch (kind) {
            case ACTOR_LIFECYCLE -> code.startsWith("actor_died_")
                ? Optional.of(new CoreEventDetail.ActorLifecycle(
                    CoreEventDetail.ActorTransition.DIED, Optional.of(code.substring("actor_died_".length()))))
                : "actor_body_missing".equals(code)
                ? Optional.of(new CoreEventDetail.ActorLifecycle(CoreEventDetail.ActorTransition.BODY_MISSING, Optional.empty()))
                : Optional.empty();
            case NAVIGATION -> switch (code) {
                case "navigation_arrived" -> Optional.of(new CoreEventDetail.NavigationEnded(NavigationState.ARRIVED, Optional.empty(),
                    Optional.empty(), Optional.empty(), Optional.empty()));
                case "navigation_cancelled" -> Optional.of(new CoreEventDetail.NavigationEnded(NavigationState.CANCELLED, Optional.empty(),
                    Optional.empty(), Optional.empty(), Optional.empty()));
                // A typed reason only for a world not yet read, as Core gives it; every other failure carries none here.
                case "navigation_failed_incomplete_world_data" -> Optional.of(new CoreEventDetail.NavigationEnded(NavigationState.FAILED,
                    Optional.of(ai.epic.core.api.navigation.NavigationFailureReason.INCOMPLETE_WORLD_DATA), Optional.empty(), Optional.empty(),
                    Optional.empty()));
                default -> code.startsWith("navigation_failed_")
                    ? Optional.of(new CoreEventDetail.NavigationEnded(NavigationState.FAILED, Optional.empty(),
                        Optional.empty(), Optional.empty(), Optional.empty()))
                    : Optional.empty();
            };
            case STATE -> reflex(code);
            case CONTROL -> code.startsWith("bed_woken_by_")
                ? Optional.of(new CoreEventDetail.BedWoken(code.substring("bed_woken_by_".length())))
                : code.startsWith("bed_entry_") ? ended(CoreEventDetail.RequestFamily.BED_ENTRY, "bed_entry_", code)
                : ended(CoreEventDetail.RequestFamily.ENTITY_INTERACTION, "entity_interaction_", code);
            case WORLD_ACTION -> ended(CoreEventDetail.RequestFamily.WORLD_ACTION, "world_action_", code);
            case INVENTORY -> code.startsWith("pickup_") ? ended(CoreEventDetail.RequestFamily.PICKUP, "pickup_", code)
                : code.startsWith("craft_") ? ended(CoreEventDetail.RequestFamily.CRAFT, "craft_", code)
                : ended(CoreEventDetail.RequestFamily.CONTAINER_TRANSFER, "container_transfer_", code);
            case EXCHANGE -> ended(CoreEventDetail.RequestFamily.EXCHANGE, "exchange_", code);
            default -> Optional.empty();
        };
    }

    private static Optional<CoreEventDetail> reflex(final String code) {
        for (ReflexEpisodeKind kind : ReflexEpisodeKind.values()) {
            if (code.equals("reflex_started_" + kind.eventWord())) {
                return Optional.of(new CoreEventDetail.ReflexEpisodeChanged(kind, true, Optional.empty()));
            }
            final String ended = "reflex_ended_" + kind.eventWord() + "_";
            if (code.startsWith(ended)) {
                return Optional.of(new CoreEventDetail.ReflexEpisodeChanged(
                    kind, false, Optional.of(code.substring(ended.length()))));
            }
        }
        return Optional.empty();
    }

    private static Optional<CoreEventDetail> ended(
        final CoreEventDetail.RequestFamily family,
        final String prefix,
        final String code
    ) {
        if (code.equals(prefix + "completed")) {
            return Optional.of(new CoreEventDetail.RequestEnded(family, true, Optional.empty()));
        }
        return code.startsWith(prefix + "failed_")
            ? Optional.of(new CoreEventDetail.RequestEnded(
                family, false, Optional.of(code.substring((prefix + "failed_").length()))))
            : Optional.empty();
    }

    /** @return the number of open subscriptions */
    public int openSubscriptions() {
        return (int) this.subscriptions.stream().filter(subscription -> subscription.open).count();
    }

    @Override
    public ApiResult<EventSubscription> subscribe(final PluginKey submitter, final Set<CoreEventKind> kinds, final CoreEventListener listener) {
        final Subscription subscription = new Subscription(Set.copyOf(kinds), listener);
        this.subscriptions.add(subscription);
        return ApiResult.success(subscription);
    }

    @Override
    public ApiResult<List<CoreEvent>> recent(final long afterExclusive, final int maxResults) {
        return ApiResult.success(List.of());
    }

    @Override
    public ApiResult<EventRetention> retention() {
        return ApiResult.success(new EventRetention(this.bootId, 0L, this.sequence, 0));
    }

    @Override
    public ApiResult<List<CoreEvent>> replay(final Optional<EventCursor> afterExclusive, final int maxResults) {
        return ApiResult.failure(ApiOutcome.UNSUPPORTED, "journal_unsupported", "fixture");
    }

    @Override
    public ApiResult<EventJournalRetention> journalRetention() {
        return ApiResult.failure(ApiOutcome.UNSUPPORTED, "journal_unsupported", "fixture");
    }

    private static final class Subscription implements EventSubscription {
        private final UUID id = UUID.randomUUID();
        private final Set<CoreEventKind> kinds;
        private final CoreEventListener listener;
        private boolean open = true;

        private Subscription(final Set<CoreEventKind> kinds, final CoreEventListener listener) {
            this.kinds = kinds;
            this.listener = listener;
        }

        @Override
        public UUID id() {
            return this.id;
        }

        @Override
        public void close() {
            this.open = false;
        }
    }
}
