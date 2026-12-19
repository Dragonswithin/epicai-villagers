package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ReflexEpisodeKind;
import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * The reflex episodes Core's survival reflexes currently run on each resident, learned from
 * Core's {@code STATE} events.
 *
 * <p>Core publishes an episode's start when a reflex takes the body and its end when the actor's
 * request may go on, each with its typed {@code CoreEventDetail.ReflexEpisodeChanged} (API 2.34:
 * the {@link ReflexEpisodeKind}, start or end, and the outcome); while any episode is open the
 * request reads {@code QUEUED} and is suspended, not ended. Episodes of different kinds can
 * overlap (a harm escape may open during a fight or a flight's wait), so {@link #onEvent} keeps
 * each resident's open episodes by kind, for actors the resident filter accepts, and an end
 * closes only its own kind. {@link #episode} reports the most recently started episode, as
 * Core's own activity read does. Coordinators use these to stop a visit's clock, report the
 * resident as fleeing or fighting, keep a fighter colliding, and send guards to a threat.
 * Server-thread only.</p>
 */
public final class VillagerReflexEpisodes {
    private final Predicate<ActorId> residents;
    private final Map<ActorId, LinkedHashMap<ReflexEpisodeKind, Episode>> open = new HashMap<>();

    /**
     * Creates the tracker.
     *
     * @param residents accepts the actors whose episodes Villagers follows
     */
    public VillagerReflexEpisodes(final Predicate<ActorId> residents) {
        this.residents = Objects.requireNonNull(residents, "residents");
    }

    private java.util.function.BiConsumer<ActorId, Long> flightStarted = (actor, tick) -> {};

    /** Used by the talk owner to notify the same resident's player while a genuine flight has just begun. */
    void onFlight(java.util.function.BiConsumer<ActorId, Long> action) {
        this.flightStarted = java.util.Objects.requireNonNull(action);
    }

    /**
     * Records a reflex episode start or end.
     *
     * @param event Core event; anything without a reflex episode detail is ignored
     */
    public void onEvent(final CoreEvent event) {
        if (event.actorId().isEmpty()
            || !(event.detail().orElse(null) instanceof CoreEventDetail.ReflexEpisodeChanged change)) {
            return;
        }
        final ActorId actorId = event.actorId().orElseThrow();
        if (change.started()) {
            if (this.residents.test(actorId)) {
                final LinkedHashMap<ReflexEpisodeKind, Episode> episodes =
                    this.open.computeIfAbsent(actorId, ignored -> new LinkedHashMap<>());
                boolean first = !episodes.containsKey(change.kind());
                episodes.remove(change.kind());
                episodes.put(change.kind(), new Episode(change.kind(), event.stableReference(), event.serverTick()));
                if (first && change.kind() == ReflexEpisodeKind.THREAT_FLIGHT) {
                    this.flightStarted.accept(actorId, event.serverTick());
                }
            }
            return;
        }
        final LinkedHashMap<ReflexEpisodeKind, Episode> episodes = this.open.get(actorId);
        if (episodes != null) {
            episodes.remove(change.kind());
            if (episodes.isEmpty()) {
                this.open.remove(actorId);
            }
        }
    }

    /**
     * Looks up a resident's most recently started open episode.
     *
     * @param actorId resident actor
     * @return the episode or empty
     */
    public Optional<Episode> episode(final ActorId actorId) {
        final LinkedHashMap<ReflexEpisodeKind, Episode> episodes = this.open.get(actorId);
        return episodes == null ? Optional.empty() : Optional.of(episodes.lastEntry().getValue());
    }

    /**
     * Reports whether a resident has an open episode of one kind.
     *
     * @param actorId resident actor
     * @param kind episode kind
     * @return true while that episode is open
     */
    public boolean has(final ActorId actorId, final ReflexEpisodeKind kind) {
        final LinkedHashMap<ReflexEpisodeKind, Episode> episodes = this.open.get(actorId);
        return episodes != null && episodes.containsKey(kind);
    }

    /** @return residents with at least one open episode */
    public Set<ActorId> actorIds() {
        return Set.copyOf(this.open.keySet());
    }

    /** @return every resident's open episodes, oldest first */
    public Map<ActorId, List<Episode>> episodes() {
        final Map<ActorId, List<Episode>> copy = new HashMap<>();
        this.open.forEach((actorId, episodes) -> copy.put(actorId, List.copyOf(episodes.values())));
        return Map.copyOf(copy);
    }

    /** Forgets every open episode. */
    public void clear() {
        this.open.clear();
    }

    /**
     * One open reflex episode.
     *
     * @param kind Core's episode kind
     * @param reference the harm or the threat entity's UUID
     * @param startedTick server tick of the start event
     */
    public record Episode(ReflexEpisodeKind kind, Optional<String> reference, long startedTick) {
        /** Validates the kind and normalizes the reference. */
        public Episode {
            Objects.requireNonNull(kind, "kind");
            reference = reference == null ? Optional.empty() : reference;
        }

        /** @return the threat entity this episode answers, when it answers one */
        public Optional<UUID> threatEntity() {
            if (this.kind != ReflexEpisodeKind.THREAT_FLIGHT && this.kind != ReflexEpisodeKind.GUARD_ENGAGEMENT) {
                return Optional.empty();
            }
            try {
                return this.reference.map(UUID::fromString);
            } catch (IllegalArgumentException malformed) {
                return Optional.empty();
            }
        }
    }
}
