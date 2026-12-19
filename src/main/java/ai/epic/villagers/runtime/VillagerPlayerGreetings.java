package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.event.CoreEvent;
import ai.epic.core.api.event.CoreEventDetail;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerEngagementRequest;
import ai.epic.villagers.api.VillagerEngagementStatus;
import ai.epic.villagers.role.VillagerDispositionEffects;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Has a resident stop and face a player who right-clicks it, as a vanilla villager looks at the
 * player who opens its trades.
 *
 * <p>Core publishes a player's main-hand use of an actor's body as an {@code INTERACTION} event
 * with a {@code CoreEventDetail.PlayerInteraction} of action {@code USE} (API 2.35); attacks are
 * ignored here. {@link #onEvent} remembers the newest use per resident (at most
 * {@link #MAX_PENDING}), and {@link #tick} turns each into a short conversation hold that
 * Villagers itself holds ({@link VillagerOwnership#PLUGIN_KEY}, reason {@link #REASON}) for the
 * configured number of ticks with the player as focus, so the host stops the resident's route and
 * {@link VillagerEngagementFacing} turns it toward the player; a second use renews the greeting.
 * A resident that is not observed, not in its active phase, on guard duty, inside a reflex
 * episode, held by another plugin, or waiting at a goal for a player ({@link VillagerGoalWaits})
 * is not greeted, and {@link VillagerEngagementRegistry} lets
 * any plugin's hold replace a greeting. A hold length of zero turns greetings off; each resident's
 * sociability disposition scales its greeting ({@link VillagerDispositionEffects#greetingTicks}),
 * down to none at 0.0. TRUST further scales only proven unfamiliar players' initial greeting;
 * incomplete recognition and actual-met players keep that usual duration. Server-thread only.</p>
 */
public final class VillagerPlayerGreetings {
    /** Reason code of a greeting hold. */
    public static final String REASON = "greeting";
    /** Default greeting length in ticks. */
    public static final int DEFAULT_HOLD_TICKS = 100;
    /** Longest configurable greeting in ticks. */
    public static final int MAX_HOLD_TICKS = 600;
    static final int MAX_PENDING = 64;

    private final Predicate<ActorId> residents;
    private final int holdTicks;
    private final java.util.function.ToDoubleFunction<ActorId> sociability;
    private final java.util.function.ToDoubleFunction<ActorId> trust;
    private java.util.function.Function<UUID,ai.epic.villagers.api.VillagerRelations> relations=identity->ai.epic.villagers.api.VillagerRelations.NONE;
    private java.util.function.BiFunction<ActorId,UUID,Optional<VillagerPlayerRecognition.Fact>> recognition=(actor,player)->Optional.empty();
    private record Use(UUID player,Optional<VillagerPlayerRecognition.Fact> beforeContact) { }
    private final LinkedHashMap<ActorId, Use> pending = new LinkedHashMap<>(16, 0.75F, false) {
        @Override
        protected boolean removeEldestEntry(final Map.Entry<ActorId, Use> eldest) {
            return this.size() > MAX_PENDING;
        }
    };

    /**
     * Creates the greetings.
     *
     * @param residents accepts the actors that are Villagers residents
     * @param holdTicks greeting length, 0 to turn greetings off, at most {@link #MAX_HOLD_TICKS}
     * @param sociability each resident's {@code SOCIABILITY} disposition (Villagers API 2.5), 0.5 when none is set
     * @param trust each resident's {@code TRUST} disposition, neutral when none is set
     */
    public VillagerPlayerGreetings(
        final Predicate<ActorId> residents,
        final int holdTicks,
        final java.util.function.ToDoubleFunction<ActorId> sociability,
        final java.util.function.ToDoubleFunction<ActorId> trust
    ) {
        this.residents = Objects.requireNonNull(residents, "residents");
        this.sociability = Objects.requireNonNull(sociability, "sociability");
        this.trust = Objects.requireNonNull(trust,"trust");
        if (holdTicks < 0 || holdTicks > MAX_HOLD_TICKS) {
            throw new IllegalArgumentException("Greeting length must be 0 to " + MAX_HOLD_TICKS + " ticks.");
        }
        this.holdTicks = holdTicks;
    }

    /** Installs owner-stored whole relations; no consumer callback or memory read occurs per greeting. */
    public void relations(final java.util.function.Function<UUID,ai.epic.villagers.api.VillagerRelations> relations) {
        this.relations=Objects.requireNonNull(relations,"relations");
    }
    void recognition(final java.util.function.BiFunction<ActorId,UUID,Optional<VillagerPlayerRecognition.Fact>> recognition) {
        this.recognition=Objects.requireNonNull(recognition,"recognition");
    }

    /**
     * Remembers a player's use of a resident.
     *
     * @param event Core event; anything but a player's use of a resident is ignored
     */
    public void onEvent(final CoreEvent event) {
        if (this.holdTicks == 0 || event.actorId().isEmpty()
            || !(event.detail().orElse(null) instanceof CoreEventDetail.PlayerInteraction interaction)
            || interaction.action() != CoreEventDetail.InteractionAction.USE
            || !this.residents.test(event.actorId().orElseThrow())) {
            return;
        }
        final ActorId actorId = event.actorId().orElseThrow();
        this.pending.remove(actorId);
        this.pending.put(actorId, new Use(interaction.playerId(),this.recognition.apply(actorId,interaction.playerId())));
    }

    /**
     * Starts or renews a greeting for each remembered use.
     *
     * @param currentTick server tick
     * @param capture latest resident capture
     * @param engagements conversation holds
     * @param reflexing residents inside a reflex episode
     * @return greetings started or renewed
     */
    public int tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final VillagerEngagementRegistry engagements,
        final Set<ActorId> reflexing
    ) {
        if (this.pending.isEmpty() || !capture.complete()) {
            return 0;
        }
        int greeted = 0;
        for (Map.Entry<ActorId, Use> use : this.pending.entrySet()) {
            final VillagerResidentView view = capture.byActor(use.getKey()).orElse(null);
            if (view == null || view.phase() != VillagerDailyPhase.ACTIVE || view.onDuty()
                || reflexing.contains(use.getKey())) {
                continue;
            }
            final Optional<VillagerEngagementStatus> held = engagements.activeFor(use.getKey());
            int ticks = VillagerDispositionEffects.greetingTicks(
                this.holdTicks, this.sociability.applyAsDouble(use.getKey()), MAX_HOLD_TICKS);
            final var met=this.relations.apply(view.resident().identityId()).metPlayers();
            final var own=use.getValue().beforeContact().filter(fact->fact.identity().equals(view.resident().identityId()));
            final boolean stillCovered=this.recognition.apply(use.getKey(),use.getValue().player())
                .filter(fact->fact.identity().equals(view.resident().identityId()) && fact.complete()).isPresent();
            if(met.isPresent() && !met.orElseThrow().contains(use.getValue().player())
                && stillCovered && own.filter(fact->fact.complete() && !fact.known()).isPresent()) {
                ticks=VillagerDispositionEffects.unfamiliarGreetingTicks(ticks,this.trust.applyAsDouble(use.getKey()),MAX_HOLD_TICKS);
            }
            if (ticks == 0 || held.isPresent() && (!held.orElseThrow().holder().equals(VillagerOwnership.PLUGIN_KEY)
                || held.orElseThrow().reasonCode().equals(VillagerGoalWaits.REASON))) {
                continue;
            }
            if (engagements.engage(new VillagerEngagementRequest(
                VillagerOwnership.PLUGIN_KEY, use.getKey(), REASON, ticks, Optional.of(use.getValue().player())
            ), currentTick).isPresent()) {
                greeted++;
            }
        }
        this.pending.clear();
        return greeted;
    }

    /** Forgets remembered uses. */
    public void clear() {
        this.pending.clear();
    }
}
