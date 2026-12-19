package ai.epic.villagers;

import static ai.epic.villagers.VillagerCoreApiFixture.failure;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.state.ActorPose;
import ai.epic.core.api.state.ActorVitalsSnapshot;
import ai.epic.core.api.state.HungerSnapshot;
import ai.epic.core.api.state.MovementMedium;
import ai.epic.core.api.state.PhysicalStateSnapshot;
import ai.epic.core.api.state.StateService;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * State double serving a grounded, healthy body in the pose a test sets, part of
 * {@link VillagerCoreApiFixture}.
 *
 * <p>An actor without a pose in {@link #poses} reads {@code STANDING} (a lying body is
 * {@code SLEEPING}, as Core reports a mannequin in bed), and one without a food level in
 * {@link #food} reads full at 20 with no saturation; an actor in {@link #hungerUnreadable} has no
 * hunger read. Explicit capsule vitals in {@link #storedVitals} take precedence over the fixture's live body.</p>
 */
public final class FakeState implements StateService {
    public final Map<ActorId, ActorPose> poses = new HashMap<>();
    public final Map<ActorId, Integer> food = new HashMap<>();
    public final Map<ActorId, Double> health = new HashMap<>();
    public final Set<ActorId> hungerUnreadable = new HashSet<>();
    /** Ticks a body still burns, by actor; 0 when absent. */
    public final Map<ActorId, Integer> fire = new HashMap<>();
    /** A body's air in ticks, by actor; 300, a full breath, when absent. */
    public final Map<ActorId, Integer> air = new HashMap<>();
    /** A body's status effects, by actor; none when absent. */
    public final Map<ActorId, List<ai.epic.core.api.state.StatusEffectSnapshot>> effects = new HashMap<>();

    /** Captured Core vitals for an explicitly simulated test actor. */
    public final Map<ActorId, ActorVitalsSnapshot> storedVitals = new HashMap<>();

    @Override
    public ApiResult<ActorVitalsSnapshot> vitals(final ActorId actorId) {
        final var stored = this.storedVitals.get(actorId);
        if (stored != null) return ApiResult.success(stored);
        final var hunger = this.hunger(actorId);
        if (hunger.value().isEmpty()) return failure(hunger.outcome(), hunger.code(), hunger.message());
        final var h = hunger.value().orElseThrow();
        final var p = this.physical(actorId).value().orElseThrow();
        return ApiResult.success(new ActorVitalsSnapshot(actorId, false, p.health(), p.maximumHealth(), p.absorptionHealth(),
            h.foodLevel(), h.saturation(), h.exhaustion(), p.fireTicks(), p.airTicks(), p.effects()));
    }

    @Override
    public ApiResult<PhysicalStateSnapshot> physical(final ActorId actorId) {
        return ApiResult.success(new PhysicalStateSnapshot(
            actorId, VillagerCoreApiFixture.position(0.5D, 64.0D, 0.5D), 0.0D, 0.0D, 0.0D, true, false,
            this.poses.getOrDefault(actorId, ActorPose.STANDING), MovementMedium.AIR, this.health.getOrDefault(actorId, 20.0D), 20.0D, 0.0D,
            this.air.getOrDefault(actorId, 300), 300, false, false, this.fire.getOrDefault(actorId, 0), this.fire.getOrDefault(actorId, 0) > 0,
            0, 140, false, true, false, false, 0.0F,
            Optional.empty(), Optional.empty(), this.effects.getOrDefault(actorId, List.of()), 1L, Instant.now()
        ));
    }

    /** This existing double has no atomic geometry/contact evidence; do not fabricate it. */
    @Override
    public ApiResult<ai.epic.core.api.state.BodyEvidenceSnapshot> bodyEvidence(final ActorId actorId) {
        return failure(ApiOutcome.UNSUPPORTED, "body_evidence_unsupported", "fixture");
    }

    @Override
    public ApiResult<HungerSnapshot> hunger(final ActorId actorId) {
        if (this.hungerUnreadable.contains(actorId)) {
            return failure(ApiOutcome.UNSUPPORTED, "hunger_unsupported", "fixture");
        }
        return ApiResult.success(new HungerSnapshot(
            actorId, this.food.getOrDefault(actorId, 20), 0.0F, 0.0F, true, 1L, Instant.now()
        ));
    }
}
