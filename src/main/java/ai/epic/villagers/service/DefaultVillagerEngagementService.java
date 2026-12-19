package ai.epic.villagers.service;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.villagers.api.VillagerEngagementId;
import ai.epic.villagers.api.VillagerEngagementRequest;
import ai.epic.villagers.api.VillagerEngagementService;
import ai.epic.villagers.api.VillagerEngagementState;
import ai.epic.villagers.api.VillagerEngagementStatus;
import ai.epic.villagers.population.VillagerResidentDirectory;
import ai.epic.villagers.runtime.VillagerEngagementRegistry;
import ai.epic.villagers.runtime.VillagerHoldPreemption;
import ai.epic.villagers.runtime.VillagerRequestRegistry;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Function;

/**
 * Public engagement service: validates thread, residency, and ownership, then records holds in
 * the {@link VillagerEngagementRegistry} the runtime host honours.
 *
 * <p>The service itself never cancels a route; the host preempts visits and patrols for every
 * active hold on its next pass, at most ten ticks later, and lets holds expire. Residency is
 * checked against the {@link VillagerResidentDirectory}, so a hold can only target a resident
 * the last reconciliation saw. A resident with another plugin's live resident request
 * ({@link VillagerRequestRegistry}, Villagers API 2.3) is refused; the same holder's hold is
 * accepted and resumes once its request ends. A new hold is refused {@code resident_busy} only for
 * a resident a raid duty holds (a guard post, a ladder or a doorway; {@code VillagerHoldPreemption});
 * any other task is ended or finished by the host, and the hold's status reports what is pending
 * until it is effective (Villagers API 2.7; 2.6 refused every busy resident, five of eight live).
 * A new hold's pending code is read at once, so a hold on a resident nothing keeps is effective
 * from the start instead of {@code stopping} until the host's next pass.</p>
 */
public final class DefaultVillagerEngagementService implements VillagerEngagementService {
    private final VillagerEngagementRegistry registry;
    private final VillagerResidentDirectory directory;
    private final VillagerRequestRegistry requests;
    private final Function<ActorId, Optional<String>> pending;
    private final LongSupplier serverTick;
    private final BooleanSupplier serverThread;

    /**
     * Creates the service.
     *
     * @param registry hold state shared with the runtime host
     * @param directory live binding index naming current residents
     * @param requests live resident requests, which another plugin's hold may not override
     * @param pending what would keep a resident from stopping for a new hold now
     *     ({@code VillagerHoldPreemption#pendingFor}); {@code on_duty} refuses the hold
     * @param serverTick current server tick
     * @param serverThread reports whether the caller is on the server thread
     */
    public DefaultVillagerEngagementService(
        final VillagerEngagementRegistry registry,
        final VillagerResidentDirectory directory,
        final VillagerRequestRegistry requests,
        final Function<ActorId, Optional<String>> pending,
        final LongSupplier serverTick,
        final BooleanSupplier serverThread
    ) {
        this.registry = java.util.Objects.requireNonNull(registry, "registry");
        this.directory = java.util.Objects.requireNonNull(directory, "directory");
        this.requests = java.util.Objects.requireNonNull(requests, "requests");
        this.pending = java.util.Objects.requireNonNull(pending, "pending");
        this.serverTick = java.util.Objects.requireNonNull(serverTick, "serverTick");
        this.serverThread = java.util.Objects.requireNonNull(serverThread, "serverThread");
    }

    @Override
    public ApiResult<VillagerEngagementId> engage(final VillagerEngagementRequest request) {
        if (!this.serverThread.getAsBoolean()) {
            return offThread();
        }
        if (request == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "request_required", "A request is required.");
        }
        if (this.directory.residentForActor(request.actorId()).isEmpty()) {
            return ApiResult.failure(
                ApiOutcome.NOT_FOUND,
                "resident_not_observed",
                "The actor is not a Villagers resident observed by the last reconciliation."
            );
        }
        if (this.requests.liveFor(request.actorId())
            .filter(live -> !live.status().holder().equals(request.holder())).isPresent()) {
            return ApiResult.failure(
                ApiOutcome.CONFLICT,
                "resident_requested",
                "Another plugin has a live request on this resident."
            );
        }
        final boolean renewal = this.registry.renews(request);
        final Optional<String> left = renewal ? Optional.empty() : this.registry.leftReason(request.actorId(), this.serverTick.getAsLong());
        if (left.isPresent()) {
            return ApiResult.failure(
                ApiOutcome.CONFLICT,
                left.orElseThrow(),
                "The resident has just left a talk (" + left.orElseThrow() + "); ask again in a minute."
            );
        }
        final Optional<String> pending = renewal ? Optional.empty() : this.pending.apply(request.actorId());
        if (pending.filter(code -> code.equals("threat_flight") || code.equals("village_alarmed")).isPresent()) {
            return ApiResult.failure(ApiOutcome.CONFLICT, pending.get(), "The resident is responding to danger.");
        }
        if (pending.filter(VillagerHoldPreemption.ON_DUTY::equals).isPresent()) {
            return ApiResult.failure(
                ApiOutcome.CONFLICT,
                "resident_busy",
                "A raid duty holds this resident; ask again once the village is safe."
            );
        }
        final Optional<VillagerEngagementStatus> status =
            this.registry.engage(request, this.serverTick.getAsLong());
        if (status.isEmpty()) {
            return ApiResult.failure(
                ApiOutcome.CONFLICT,
                "resident_engaged",
                "Another plugin already holds this resident."
            );
        }
        if (!renewal) {
            // What will keep the resident is known now, so a hold nothing keeps is effective at once.
            this.registry.pending(request.actorId(), pending);
        }
        final VillagerEngagementId id = status.orElseThrow().engagementId();
        return renewal ? ApiResult.success(id) : ApiResult.accepted(id);
    }

    @Override
    public ApiResult<VillagerEngagementStatus> release(
        final PluginKey holder,
        final VillagerEngagementId engagementId
    ) {
        if (!this.serverThread.getAsBoolean()) {
            return offThread();
        }
        if (holder == null || engagementId == null) {
            return ApiResult.failure(
                ApiOutcome.INVALID, "release_arguments_required", "Holder and id are required."
            );
        }
        final VillagerEngagementStatus current = this.registry.status(engagementId).orElse(null);
        if (current == null) {
            return ApiResult.failure(
                ApiOutcome.NOT_FOUND, "engagement_not_found", "No such engagement is known."
            );
        }
        if (!current.holder().equals(holder)) {
            return ApiResult.failure(
                ApiOutcome.UNAUTHORIZED, "engagement_not_held", "Another plugin holds this engagement."
            );
        }
        if (!current.active()) {
            return ApiResult.success(current);
        }
        return ApiResult.success(
            this.registry.end(engagementId, VillagerEngagementState.RELEASED).orElseThrow()
        );
    }

    @Override
    public int talkLimitTicks() {
        return (int) this.registry.talkTicks();
    }

    @Override
    public ApiResult<VillagerEngagementStatus> status(final VillagerEngagementId engagementId) {
        if (!this.serverThread.getAsBoolean()) {
            return offThread();
        }
        if (engagementId == null) {
            return ApiResult.failure(ApiOutcome.INVALID, "engagement_id_required", "An id is required.");
        }
        return this.registry.status(engagementId)
            .map(ApiResult::success)
            .orElseGet(() -> ApiResult.failure(
                ApiOutcome.NOT_FOUND, "engagement_not_found", "No such engagement is known."
            ));
    }

    private static <T> ApiResult<T> offThread() {
        return ApiResult.failure(
            ApiOutcome.UNAVAILABLE,
            "server_thread_required",
            "Villagers engagements must be managed on the server thread."
        );
    }
}
