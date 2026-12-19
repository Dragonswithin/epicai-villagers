package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.villagers.api.VillagerPolicyReservation;
import ai.epic.villagers.api.VillagerResidentPolicyActivity;
import ai.epic.villagers.population.VillagerResident;
import ai.epic.villagers.population.VillagerResidentDirectory;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * Completed-pass policy observations, invalidated before each new pass and on shutdown.
 * Server-thread only. This owner never submits work or reconstructs targets from body/role.
 */
public final class VillagerPolicyActivities {
    private static final long MAX_AGE_TICKS = 40L;
    private final Function<ActorId, Optional<VillagerResident>> residents;
    private final ActorService actors;
    private final Predicate<String> replacing;
    private final LongSupplier tick;
    private Map<ActorId, Observation> observations;

    /**
     * Creates the read boundary over current roster identity and authoritative Core bindings.
     * @param residents current durable roster lookup, not an old reconciliation index
     * @param actors Core actor read service
     * @param replacing bed slots currently changing incarnation
     * @param tick current server tick
     */
    public VillagerPolicyActivities(
        final Function<ActorId, Optional<VillagerResident>> residents,
        final ActorService actors, final Predicate<String> replacing, final LongSupplier tick
    ) {
        this.residents = Objects.requireNonNull(residents, "residents");
        this.actors = Objects.requireNonNull(actors, "actors");
        this.replacing = Objects.requireNonNull(replacing, "replacing");
        this.tick = Objects.requireNonNull(tick, "tick");
    }

    /** Discards old observations before a pass, including resting, failed or shutdown paths. */
    public void invalidate() {
        this.observations = null;
    }

    /**
     * Publishes only after the entire policy pass succeeded. Unknown targets are not inferred.
     * @param capturedTick completed policy tick
     * @param capture complete resident reconciliation used by that pass
     * @param holders actual recorded policy-owner reservations
     */
    public void capture(final long capturedTick, final VillagerResidentCapture capture,
                        final Map<String, Set<ActorId>> holders) {
        this.invalidate();
        if (!capture.complete() || capture.capturedTick() > capturedTick
            || capturedTick - capture.capturedTick() > MAX_AGE_TICKS) {
            return;
        }
        final Map<ActorId, Observation> complete = new LinkedHashMap<>();
        for (VillagerResidentView view : capture.residents()) {
            final ActorSnapshot body = view.snapshot();
            final var bodyId = VillagerResidentDirectory.providerEntityId(body);
            if (!body.bindingAvailable() || bodyId.isEmpty() || body.position().isEmpty()
                || !body.ownerKey().equals(view.resident().owner().ownerKey())
                || !body.actorId().equals(view.resident().actorId())) {
                continue;
            }
            final List<VillagerPolicyReservation> recorded = holders.entrySet().stream()
                .filter(entry -> entry.getValue().contains(view.actorId()))
                .map(entry -> new VillagerPolicyReservation(entry.getKey(), Optional.empty()))
                .toList();
            complete.put(view.actorId(), new Observation(
                new VillagerResidentPolicyActivity(view.actorId(), view.resident().identityId(),
                    bodyId.orElseThrow(), capturedTick, recorded), body
            ));
        }
        this.observations = Map.copyOf(complete);
    }

    /**
     * Reads recorded policy, checking current identity/body/world without interpreting geometry.
     * @param actor actor identity
     * @return recorded intentions or explicit uncertainty
     */
    public ApiResult<VillagerResidentPolicyActivity> read(final ActorId actor) {
        final VillagerResident resident = this.residents.apply(actor).orElse(null);
        if (resident == null) {
            return ApiResult.failure(ApiOutcome.NOT_FOUND, "resident_not_found", "The actor is not a Villagers resident.");
        }
        if (this.observations == null) {
            return unavailable("resident_policy_unavailable");
        }
        final Observation observed = this.observations.get(actor);
        if (observed == null) {
            return unavailable("resident_not_observed");
        }
        final long now = this.tick.getAsLong();
        final VillagerResidentPolicyActivity policy = observed.policy();
        if (now < policy.capturedTick() || now - policy.capturedTick() > MAX_AGE_TICKS) {
            return unavailable("resident_policy_stale");
        }
        if (this.replacing.test(resident.bedSlotKey()) || !resident.identityId().equals(policy.identityId())
            || !resident.owner().ownerKey().equals(observed.body().ownerKey())) {
            return unavailable("resident_policy_identity_changed");
        }
        final ActorSnapshot current = this.actors.snapshot(actor).value().orElse(null);
        if (current == null || !current.actorId().equals(actor) || !current.bindingAvailable()
            || !current.ownerKey().equals(observed.body().ownerKey())
            || !VillagerResidentDirectory.providerEntityId(current).equals(Optional.of(policy.bodyId()))
            || current.position().isEmpty()
            || !sameWorld(current, observed.body())) {
            return unavailable("resident_policy_body_unconfirmed");
        }
        return ApiResult.success(policy);
    }

    private static boolean sameWorld(final ActorSnapshot current, final ActorSnapshot observed) {
        final var before = observed.position().orElseThrow();
        final var after = current.position().orElseThrow();
        return before.worldId().equals(after.worldId()) && before.worldKey().equals(after.worldKey());
    }

    private static ApiResult<VillagerResidentPolicyActivity> unavailable(final String code) {
        return ApiResult.failure(ApiOutcome.UNAVAILABLE, code,
            "Current character, body and completed policy evidence cannot all be confirmed.");
    }

    private record Observation(VillagerResidentPolicyActivity policy, ActorSnapshot body) { }
}
