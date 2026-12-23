package ai.epic.villagers.population;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorChunkResidencyPolicy;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorIdPolicy;
import ai.epic.core.api.actor.ActorService;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.actor.ActorSpawnRequestId;
import ai.epic.core.api.actor.ActorSpawnStatus;
import ai.epic.core.api.inventory.Loadout;
import ai.epic.core.api.mannequin.EnsureMannequinRequest;
import ai.epic.core.api.mannequin.MannequinBodyState;
import ai.epic.core.api.mannequin.MannequinPresentation;
import ai.epic.core.api.mannequin.MannequinService;
import ai.epic.core.api.mannequin.MannequinSpawnPlacement;
import ai.epic.villagers.behavior.VillagerConductPolicy;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillageBedOwnerKey;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.World;

/**
 * Runs the queued, idempotent Core provisioning transaction for one Villagers resident.
 *
 * <p>Villagers asks Core to ensure one mannequin under the resident's bed-slot owner key through
 * {@link MannequinService#submitEnsure} (fair cold-spawn admission, at most 20 per tick across
 * all plugins) and then polls {@link MannequinService#spawnStatus} on later passes. The request
 * anchors the spawn at the bed head ({@link #begin}) or where {@link #beginAt} is told, for a guest on a checked surface
 * stance and for a parked resident where it stood or at its bed, carries the character presentation and an empty loadout
 * (residents, guards included, start with nothing), selects {@code CORE_TICKETS} body residency so the resident keeps
 * ticking in its village, spawns it with the role's conduct ({@link VillagerConductPolicy}: a
 * guard answers threats by fighting), and derives the actor id from the owner key; the
 * presentation names the character's skin from {@link VillagerSkinCatalog}. Nothing
 * here holds, moves, or releases the actor; Core's ensure is itself idempotent, so a pass that
 * repeats after a crash finds the existing actor. Server-thread only.</p>
 */
public final class VillagerResidentProvisioner {
    /** Core's refusal of an {@code EXACT_STANCE} ensure at a spot where a body cannot stand. */
    public static final String EXACT_STANCE_UNSAFE = "exact_stance_unsafe";

    private final MannequinService mannequins;
    private final ActorService actors;
    private final VillagerResidentPresentation presentation;

    /**
     * Creates the provisioner.
     *
     * @param mannequins Core mannequin service
     * @param actors Core actor service used to verify the completed registration
     * @param presentation character presentation and skin choice
     */
    public VillagerResidentProvisioner(
        final MannequinService mannequins,
        final ActorService actors,
        final VillagerResidentPresentation presentation
    ) {
        this.mannequins = java.util.Objects.requireNonNull(mannequins, "mannequins");
        this.actors = java.util.Objects.requireNonNull(actors, "actors");
        this.presentation = java.util.Objects.requireNonNull(presentation, "presentation");
    }

    /**
     * Submits the ensure request for one resident.
     *
     * @param owner bed-slot owner key
     * @param identityName primary display name
     * @param identityId character identity its skin is chosen for
     * @param world loaded world holding the bed
     * @return {@link Pending} with the accepted request, or a typed {@link Failure}
     */
    public Outcome begin(
        final VillageBedOwnerKey owner,
        final String identityName,
        final UUID identityId,
        final World world
    ) {
        return this.beginAt(owner, identityName, identityId, atBed(owner, world), MannequinSpawnPlacement.SAFE_NEAR_ANCHOR, Optional.empty());
    }

    /**
     * @param owner bed-slot owner key
     * @param world loaded world holding the bed
     * @return where a body made at that bed is anchored, over the bed head
     */
    static WorldPosition atBed(final VillageBedOwnerKey owner, final World world) {
        return VillagerWorldPositions.blockCenter(world, owner.bedX(), owner.bedY() + 1, owner.bedZ());
    }

    /**
     * Submits the ensure request for one resident at a given place: where it stood when it was parked or its bed, with the
     * body it was parked with ({@link VillagerParkedReturns}), or a checked surface stance above a buried synthetic guest slot.
     *
     * @param owner bed-slot owner key
     * @param identityName primary display name
     * @param identityId character identity its skin is chosen for
     * @param place where the body is made
     * @param placement {@code EXACT_STANCE} for that very spot, which Core refuses with
     *     {@link #EXACT_STANCE_UNSAFE} where a body cannot stand; {@code SAFE_NEAR_ANCHOR} for Core's nearest
     *     safe stance near it
     * @param bodyState the health, hunger, fire, air and effects the body is made with (Core API 2.119), the parked body's own; empty for
     *     what Core gives a new body. Never given for a death replacement or the population fill: a new character
     *     starts as a new body does.
     * @return {@link Pending} with the accepted request, or a typed {@link Failure}
     */
    public Outcome beginAt(
        final VillageBedOwnerKey owner,
        final String identityName,
        final UUID identityId,
        final WorldPosition place,
        final MannequinSpawnPlacement placement,
        final Optional<MannequinBodyState> bodyState
    ) {
        final EnsureMannequinRequest request = this.request(owner, identityName, identityId, place, placement);
        return this.submit(bodyState.map(request::withBodyState).orElse(request));
    }

    private Outcome submit(final EnsureMannequinRequest request) {
        final ApiResult<ActorSpawnRequestId> result = this.mannequins.submitEnsure(request);
        if (result.outcome() == ApiOutcome.ACCEPTED || result.succeeded()) {
            return new Pending(result.value().orElseThrow());
        }
        return new Failure(result.code(), result.message());
    }

    /**
     * Cancels this plugin's queued put-back when a subsequently observed death supersedes it.
     *
     * @param requestId the guest's accepted request
     * @return Core's cancellation status or its reason for refusing
     */
    ApiResult<ActorSpawnStatus> cancel(final ActorSpawnRequestId requestId) {
        return this.mannequins.cancelSpawn(VillagerOwnership.PLUGIN_KEY, requestId);
    }

    /**
     * Reads the state of an accepted request.
     *
     * @param requestId accepted spawn request
     * @param owner bed-slot owner key the request was submitted for
     * @return {@link Pending} while queued, {@link Ready} once the actor is registered and bound,
     *     or a typed {@link Failure}
     */
    public Outcome poll(final ActorSpawnRequestId requestId, final VillageBedOwnerKey owner) {
        final ApiResult<ActorSpawnStatus> status = this.mannequins.spawnStatus(requestId);
        if (!status.succeeded()) {
            if (status.outcome() == ApiOutcome.NOT_FOUND) {
                return this.verify(owner, Optional.empty(), "spawn_status_expired");
            }
            return new Failure(status.code(), status.message());
        }
        final ActorSpawnStatus current = status.value().orElseThrow();
        return switch (current.state()) {
            case QUEUED, SPAWNING -> new Pending(requestId);
            case COMPLETED -> this.verify(owner, current.actorId(), "resident_binding_incomplete");
            case CANCELLED, FAILED -> current.failure()
                .map(failure -> (Outcome) new Failure(failure.code(), failure.message()))
                .orElseGet(() -> new Failure("spawn_" + current.state().name().toLowerCase(
                    java.util.Locale.ROOT
                ), "Core ended the spawn request without a failure detail."));
        };
    }

    private Outcome verify(
        final VillageBedOwnerKey owner,
        final Optional<ActorId> expected,
        final String failureCode
    ) {
        final ApiResult<ActorSnapshot> bound = this.actors.byOwnerKey(owner.ownerKey());
        if (!bound.succeeded()) {
            return new Failure(
                failureCode,
                "Core does not expose the provisioned resident: " + bound.code() + "."
            );
        }
        final ActorSnapshot snapshot = bound.value().orElseThrow();
        if (expected.isPresent() && !expected.orElseThrow().equals(snapshot.actorId())) {
            return new Failure(failureCode, "Core registered a different actor for the bed slot.");
        }
        if (!snapshot.bindingAvailable()) {
            return new Failure(failureCode, "The provisioned mannequin is not live after ensure.");
        }
        return new Ready(snapshot.actorId());
    }

    private EnsureMannequinRequest request(
        final VillageBedOwnerKey owner,
        final String identityName,
        final UUID identityId,
        final WorldPosition anchor,
        final MannequinSpawnPlacement placement
    ) {
        final MannequinPresentation presentation = this.presentation.of(owner, identityName, identityId);
        return new EnsureMannequinRequest(
            VillagerOwnership.PLUGIN_KEY,
            owner.ownerKey(),
            anchor,
            presentation,
            Loadout.empty(),
            ActorChunkResidencyPolicy.CORE_TICKETS,
            false,
            placement,
            ActorIdPolicy.DERIVED_FROM_OWNER_KEY,
            VillagerConductPolicy.spawnConduct(owner.professionId()), Optional.empty()
        );
    }

    /** Result of one provisioning step. */
    public sealed interface Outcome permits Pending, Ready, Failure {
    }

    /**
     * The request is accepted or still draining through Core's admission queue.
     *
     * @param requestId stable accepted request identity to poll with
     */
    public record Pending(ActorSpawnRequestId requestId) implements Outcome {
    }

    /**
     * The resident's actor is registered and physically bound.
     *
     * @param actorId stable Core identity
     */
    public record Ready(ActorId actorId) implements Outcome {
    }

    /**
     * The step failed with Core's typed detail.
     *
     * @param code stable failure code
     * @param message bounded operator-readable explanation
     */
    public record Failure(String code, String message) implements Outcome {
    }
}
