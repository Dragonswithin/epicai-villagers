package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.capability.CapabilityAvailability;
import ai.epic.core.api.capability.CapabilityService;
import ai.epic.core.api.control.ControlService;
import ai.epic.core.api.control.LookRequest;
import ai.epic.villagers.api.VillagerEngagementStatus;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Turns a resident under a conversation hold toward the entity its holder named, through
 * Core's directed look.
 *
 * <p>Each pass, every active hold with a focus entity gets one {@code control().look} at that
 * entity; Core keeps the body and head on it, following it as it moves, until Villagers
 * releases the look or the actor's next navigation request takes the facing. Core refuses a
 * look ({@code CONFLICT navigation_active}) while a route still owns the facing, which is the
 * case for a pass or two after the host preempts the resident's visit or patrol, so a refused
 * look is simply tried again on the next pass. When the hold ends, or names another entity,
 * the look is released. A resident with an open reflex episode is left to Core: its look is
 * released and started again once the episode is over. A held resident carrying out a resident
 * request ({@link VillagerRequestRunner}) is yielded: its look is forgotten without a release,
 * because the request's own route or look takes the facing, and it is looked at again once the
 * request ends and the hold is still active. Requires the actor to advertise {@code LOOK}.
 * Server-thread only.</p>
 */
public final class VillagerEngagementFacing {
    private final ControlService control;
    private final CapabilityService capabilities;
    private final Map<ActorId, UUID> facing = new HashMap<>();

    /**
     * Creates the coordinator.
     *
     * @param control Core control service
     * @param capabilities Core capability service for {@code LOOK} availability
     */
    public VillagerEngagementFacing(
        final ControlService control,
        final CapabilityService capabilities
    ) {
        this.control = java.util.Objects.requireNonNull(control, "control");
        this.capabilities = java.util.Objects.requireNonNull(capabilities, "capabilities");
    }

    /**
     * Runs one pass.
     *
     * @param engagements active conversation holds by resident
     * @param inEpisode residents Core's reflexes currently have
     * @return looks started this pass
     */
    public int tick(
        final Map<ActorId, VillagerEngagementStatus> engagements,
        final Set<ActorId> inEpisode
    ) {
        return this.tick(engagements, inEpisode, Set.of());
    }

    /**
     * Runs one pass, leaving residents a resident request drives to that request.
     *
     * @param engagements active conversation holds by resident
     * @param inEpisode residents Core's reflexes currently have
     * @param requested residents a resident request drives, whose facing the request owns
     * @return looks started this pass
     */
    public int tick(
        final Map<ActorId, VillagerEngagementStatus> engagements,
        final Set<ActorId> inEpisode,
        final Set<ActorId> requested
    ) {
        this.facing.keySet().removeAll(requested);
        for (Map.Entry<ActorId, UUID> entry : Map.copyOf(this.facing).entrySet()) {
            final VillagerEngagementStatus hold = engagements.get(entry.getKey());
            if (hold == null || inEpisode.contains(entry.getKey())
                || !hold.focusEntityId().equals(Optional.of(entry.getValue()))) {
                this.release(entry.getKey());
            }
        }
        int started = 0;
        for (VillagerEngagementStatus hold : engagements.values()) {
            final ActorId actorId = hold.actorId();
            if (hold.focusEntityId().isEmpty() || this.facing.containsKey(actorId) || requested.contains(actorId)
                || inEpisode.contains(actorId) || !this.lookAvailable(actorId)) {
                continue;
            }
            final UUID focus = hold.focusEntityId().orElseThrow();
            final ApiResult<ActorId> result = this.control.look(
                LookRequest.atEntity(VillagerOwnership.PLUGIN_KEY, actorId, focus)
            );
            if (result.succeeded() || result.outcome() == ApiOutcome.ACCEPTED) {
                this.facing.put(actorId, focus);
                started++;
            }
        }
        return started;
    }

    /** @return residents currently looking at their holder's focus */
    public Set<ActorId> facingActorIds() {
        return Set.copyOf(this.facing.keySet());
    }

    /** Releases every look this coordinator started. */
    public void stop() {
        Set.copyOf(this.facing.keySet()).forEach(this::release);
    }

    private void release(final ActorId actorId) {
        // NOT_FOUND look_not_active means a route or reflex already took the facing back.
        this.control.releaseLook(VillagerOwnership.PLUGIN_KEY, actorId);
        this.facing.remove(actorId);
    }

    private boolean lookAvailable(final ActorId actorId) {
        return this.capabilities.availability(actorId, ActorCapability.LOOK).value()
            .map(CapabilityAvailability::available)
            .orElse(false);
    }
}
