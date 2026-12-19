package ai.epic.villagers.api;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorLifecycleState;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Immutable snapshot of what one resident is doing, joined from the latest complete runtime
 * reconciliation and the Villagers coordinators that drive it.
 *
 * <p>Core evidence ({@link #lifecycleState()}, {@link #bodyPresent()}, {@link #entityId()},
 * {@link #position()}) is the snapshot captured in that pass, so it may be up to 40 ticks old;
 * {@link #capturedTick()} says exactly how old. The Villagers-owned part ({@link #phase()},
 * {@link #onDuty()}, {@link #occupation()}) reflects the coordinators at the moment of the
 * call. The snapshot is safe to carry to background memory or inference work.</p>
 *
 * @param actorId Core actor identity
 * @param identityId character identity at capture time
 * @param lifecycleState Core lifecycle state of the actor
 * @param bodyPresent whether Core reported a live body
 * @param entityId Paper entity UUID of the body when the provider exposes it
 * @param position last Core-reported position
 * @param phase where the resident is in its Villagers-owned day
 * @param onDuty whether a guard rhythm is inside its active window, or the guard was called up
 *     from its rest to defend its village (since 1.3)
 * @param occupation current Villagers activity
 * @param visitTarget feature kind being visited when {@link VillagerOccupation#VISITING}
 * @param inBed whether Core reports the resident lying in its own bed now
 * @param engagement the active conversation hold when {@link VillagerOccupation#ENGAGED}
 * @param capturedTick server tick of the reconciliation pass behind the Core evidence
 */
public record VillagerResidentActivity(
    ActorId actorId,
    UUID identityId,
    ActorLifecycleState lifecycleState,
    boolean bodyPresent,
    Optional<UUID> entityId,
    Optional<WorldPosition> position,
    VillagerDailyPhase phase,
    boolean onDuty,
    VillagerOccupation occupation,
    Optional<VillagerVillageFeatureKind> visitTarget,
    boolean inBed,
    Optional<VillagerEngagementStatus> engagement,
    long capturedTick
) {
    /** Validates required components and normalizes absent optionals. */
    public VillagerResidentActivity {
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(identityId, "identityId");
        Objects.requireNonNull(lifecycleState, "lifecycleState");
        entityId = entityId == null ? Optional.empty() : entityId;
        position = position == null ? Optional.empty() : position;
        Objects.requireNonNull(phase, "phase");
        Objects.requireNonNull(occupation, "occupation");
        visitTarget = visitTarget == null ? Optional.empty() : visitTarget;
        engagement = engagement == null ? Optional.empty() : engagement;
        if (occupation == VillagerOccupation.VISITING && visitTarget.isEmpty()) {
            throw new IllegalArgumentException("A visiting resident needs a visit target.");
        }
        if (occupation == VillagerOccupation.ENGAGED && engagement.isEmpty()) {
            throw new IllegalArgumentException("An engaged resident needs its engagement.");
        }
    }
}
