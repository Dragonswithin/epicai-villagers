package ai.epic.villagers;

import static ai.epic.villagers.VillagerCoreApiFixture.failure;
import static ai.epic.villagers.VillagerCoreApiFixture.snapshot;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.PluginKey;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.actor.ActorIdPolicy;
import ai.epic.core.api.actor.ActorLifecycleState;
import ai.epic.core.api.actor.ActorSnapshot;
import ai.epic.core.api.actor.ActorSpawnFailure;
import ai.epic.core.api.actor.ActorSpawnRequestId;
import ai.epic.core.api.actor.ActorSpawnState;
import ai.epic.core.api.actor.ActorSpawnStatus;
import ai.epic.core.api.actor.OwnerKey;
import ai.epic.core.api.inventory.Loadout;
import ai.epic.core.api.mannequin.AdoptMannequinRequest;
import ai.epic.core.api.mannequin.EnsureMannequinRequest;
import ai.epic.core.api.mannequin.MannequinPresentation;
import ai.epic.core.api.mannequin.MannequinRegistration;
import ai.epic.core.api.mannequin.MannequinService;
import ai.epic.core.api.mannequin.OverheadLabel;
import ai.epic.core.api.mannequin.LabelUpdate;
import ai.epic.core.api.mannequin.LabelPublicationSnapshot;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Mannequin provisioning double with explicit spawn completion, part of
 * {@link VillagerCoreApiFixture}.
 *
 * <p>{@link #submitEnsure} queues a request that a test completes with {@link #complete} (which
 * registers a bound actor in the shared {@link FakeActors}) or fails with {@link #fail}.
 * Presentations, loadouts, and overhead labels are recorded per owner key and read back as
 * Core's read methods do; the actor-id forms (Core API 2.56) resolve the registered actor's owner
 * key first; a catalog skin key outside {@link #installedSkins} is refused
 * {@code skin_not_installed}. Cancellation records the request and reads it back
 * {@code CANCELLED} with Core's cancellation failure detail. One-off ensure and adoption are unsupported.</p>
 */
public final class FakeMannequins implements MannequinService {
    public final Map<ActorSpawnRequestId, EnsureMannequinRequest> requests = new LinkedHashMap<>();
    public final Map<ActorSpawnRequestId, ActorSpawnStatus> statuses = new HashMap<>();
    public final List<EnsureMannequinRequest> submissions = new ArrayList<>();
    public final Map<OwnerKey, MannequinPresentation> presentations = new HashMap<>();
    public int loadoutRefusals;
    public final Map<OwnerKey, Loadout> loadouts = new HashMap<>();
    public final Map<OwnerKey, OverheadLabel> labels = new HashMap<>();
    public ApiResult<LabelPublicationSnapshot> labelClearRefusal;
    public ApiResult<LabelPublicationSnapshot> labelReadRefusal;
    public final List<OwnerKey> labelClearAttempts=new ArrayList<>();
    public java.util.function.Consumer<OwnerKey> onLabelRead=owner->{ };
    public java.util.function.Consumer<LabelUpdate> onLabelWrite=update->{ };
    public java.util.function.Supplier<Instant> labelClock=Instant::now;
    public java.util.function.Function<LabelPublicationSnapshot,ApiResult<LabelPublicationSnapshot>> labelReply=ApiResult::success;
    public final List<LabelUpdate> labelUpdates=new ArrayList<>();
    private final Map<OwnerKey,LabelPublicationSnapshot> publications=new HashMap<>();
    public final Set<String> installedSkins = new HashSet<>(Set.of("default"));
    /** Spawn requests a caller cancelled, in order. */
    public final List<ActorSpawnRequestId> cancelled = new ArrayList<>();
    private final FakeActors actors;

    FakeMannequins(final FakeActors actors) {
        this.actors = actors;
    }

    /** Completes a queued request by registering a bound actor at its anchor. */
    public ActorId complete(final ActorSpawnRequestId requestId) {
        final EnsureMannequinRequest request = this.requests.get(requestId);
        final ActorId actorId = request.idPolicy() == ActorIdPolicy.DERIVED_FROM_OWNER_KEY
            ? ActorId.derived(request.submitter(), request.ownerKey())
            : ActorId.random();
        this.actors.register(snapshot(
            actorId, request.ownerKey(), request.anchoredSpawn(), true, UUID.randomUUID(),
            ActorLifecycleState.ACTIVE, request.chunkResidencyPolicy()
        ));
        this.actors.conducts.put(actorId, request.conduct());
        this.presentations.put(request.ownerKey(), request.presentation());
        final ActorSpawnStatus previous = this.statuses.get(requestId);
        this.statuses.put(requestId, new ActorSpawnStatus(
            requestId, request.submitter(), request.ownerKey(), ActorSpawnState.COMPLETED,
            Optional.of(actorId), Optional.empty(), previous.queuedAt(), Instant.now()
        ));
        return actorId;
    }

    /** Fails a queued request. */
    public void fail(final ActorSpawnRequestId requestId, final String code) {
        final EnsureMannequinRequest request = this.requests.get(requestId);
        final ActorSpawnStatus previous = this.statuses.get(requestId);
        this.statuses.put(requestId, new ActorSpawnStatus(
            requestId, request.submitter(), request.ownerKey(), ActorSpawnState.FAILED,
            Optional.empty(),
            Optional.of(new ActorSpawnFailure(ApiOutcome.FAILED, code, "fixture failure")),
            previous.queuedAt(), Instant.now()
        ));
    }

    @Override
    public ApiResult<MannequinRegistration> ensure(final EnsureMannequinRequest request) {
        return failure(ApiOutcome.UNSUPPORTED, "ensure_unsupported", "fixture");
    }

    @Override
    public ApiResult<ActorSpawnRequestId> submitEnsure(final EnsureMannequinRequest request) {
        this.submissions.add(request);
        if (!request.submitter().value().equals(request.ownerKey().namespace())) {
            return failure(ApiOutcome.UNAUTHORIZED, "actor_unauthorized", "not the owner");
        }
        if (!this.skinInstalled(request.presentation())) {
            return failure(ApiOutcome.INVALID, "skin_not_installed", "requested skin catalog key is not installed");
        }
        final ActorSpawnRequestId requestId = ActorSpawnRequestId.random();
        this.requests.put(requestId, request);
        this.statuses.put(requestId, new ActorSpawnStatus(
            requestId, request.submitter(), request.ownerKey(), ActorSpawnState.QUEUED,
            Optional.empty(), Optional.empty(), Instant.now(), Instant.now()
        ));
        return ApiResult.accepted(requestId);
    }

    @Override
    public ApiResult<ActorSpawnStatus> spawnStatus(final ActorSpawnRequestId requestId) {
        final ActorSpawnStatus status = this.statuses.get(requestId);
        return status == null
            ? failure(ApiOutcome.NOT_FOUND, "spawn_request_not_found", "expired")
            : ApiResult.success(status);
    }

    @Override
    public ApiResult<ActorSpawnStatus> cancelSpawn(final PluginKey submitter, final ActorSpawnRequestId requestId) {
        this.cancelled.add(requestId);
        final EnsureMannequinRequest request = this.requests.get(requestId);
        final ActorSpawnStatus previous = this.statuses.get(requestId);
        if (request == null || previous == null) {
            return failure(ApiOutcome.NOT_FOUND, "spawn_request_not_found", "fixture");
        }
        final ActorSpawnStatus cancelled = new ActorSpawnStatus(
            requestId, request.submitter(), request.ownerKey(), ActorSpawnState.CANCELLED,
            Optional.empty(), Optional.of(new ActorSpawnFailure(ApiOutcome.CANCELLED, "spawn_request_cancelled",
                "actor spawn request was cancelled before admission")), previous.queuedAt(), Instant.now()
        );
        this.statuses.put(requestId, cancelled);
        return ApiResult.success(cancelled);
    }

    @Override
    public ApiResult<MannequinRegistration> adopt(final AdoptMannequinRequest request) {
        return failure(ApiOutcome.UNSUPPORTED, "adopt_unsupported", "fixture");
    }

    @Override
    public ApiResult<MannequinPresentation> presentation(final OwnerKey ownerKey) {
        if (!this.actors.byOwnerKey(ownerKey).succeeded()) {
            return failure(ApiOutcome.NOT_FOUND, "actor_not_found", "actor is not registered");
        }
        final MannequinPresentation presentation = this.presentations.get(ownerKey);
        return presentation == null
            ? failure(ApiOutcome.UNAVAILABLE, "mannequin_not_bound", "no live body to read")
            : ApiResult.success(presentation);
    }

    @Override
    public ApiResult<List<String>> installedSkins() {
        return ApiResult.success(List.copyOf(this.installedSkins));
    }

    @Override
    public ApiResult<ActorId> updatePresentation(final PluginKey submitter, final OwnerKey ownerKey, final MannequinPresentation presentation) {
        if (!this.skinInstalled(presentation)) {
            return failure(ApiOutcome.INVALID, "skin_not_installed", "requested skin catalog key is not installed");
        }
        final ApiResult<ActorSnapshot> bound = this.actors.byOwnerKey(ownerKey);
        if (!bound.succeeded()) {
            return failure(ApiOutcome.NOT_FOUND, "actor_not_found", "actor is not registered");
        }
        this.presentations.put(ownerKey, presentation);
        return ApiResult.success(bound.value().orElseThrow().actorId());
    }

    @Override
    public ApiResult<ActorId> ensureLoadout(final PluginKey submitter, final OwnerKey ownerKey, final Loadout loadout) {
        final ApiResult<ActorSnapshot> bound = this.actors.byOwnerKey(ownerKey);
        if (!bound.succeeded()) {
            return failure(ApiOutcome.NOT_FOUND, "actor_not_found", "actor is not registered");
        }
        if (this.loadoutRefusals > 0) {
            this.loadoutRefusals--;
            return failure(ApiOutcome.CONFLICT, "inventory_unavailable", "test loadout temporarily refused");
        }
        this.loadouts.put(ownerKey, loadout);
        return ApiResult.success(bound.value().orElseThrow().actorId());
    }

    @Override
    public ApiResult<LabelPublicationSnapshot> setLabel(final PluginKey submitter, final LabelUpdate update) {
        this.labelUpdates.add(update);
        this.onLabelWrite.accept(update);
        final var body=this.actors.snapshot(update.actorId()).value().orElse(null);
        if(body==null || !body.bindingAvailable() || body.position().isEmpty()) { return unknownActor(); }
        final UUID entity=UUID.fromString(body.providerKey().value());
        if(!update.matchesBinding(entity,body.position().orElseThrow().worldId())) {
            return failure(ApiOutcome.CONFLICT,"label_binding_changed","fixture");
        }
        final var current=this.current(body);
        if(update.label().isEmpty()) {
            this.labelClearAttempts.add(body.ownerKey());
            if(this.labelClearRefusal!=null){return this.labelClearRefusal;}
        }
        if(update.expectedRevision().isPresent() && (!update.expectedRevision().orElseThrow().equals(current.revision())
            || !current.writer().equals(Optional.of(submitter)))) {
            return failure(ApiOutcome.CONFLICT,"label_revision_conflict","fixture");
        }
        update.label().ifPresentOrElse(value->this.labels.put(body.ownerKey(),value),()->this.labels.remove(body.ownerKey()));
        final var next=new LabelPublicationSnapshot(body.actorId(),entity,body.position().orElseThrow().worldId(),UUID.randomUUID(),
            update.label().map(ignored->submitter),update.label(),1L);
        this.publications.put(body.ownerKey(),next);
        return this.labelReply.apply(next);
    }

    @Override
    public ApiResult<LabelPublicationSnapshot> label(final OwnerKey ownerKey) {
        this.onLabelRead.accept(ownerKey);
        final var body=this.actors.byOwnerKey(ownerKey).value().orElse(null);
        if(body==null || body.position().isEmpty()) { return unknownActor(); }
        return this.labelReadRefusal!=null?this.labelReadRefusal:ApiResult.success(this.current(body));
    }

    private LabelPublicationSnapshot current(final ActorSnapshot body) {
        final UUID entity=UUID.fromString(body.providerKey().value());
        final UUID world=body.position().orElseThrow().worldId();
        Optional<OverheadLabel> value=Optional.ofNullable(this.labels.get(body.ownerKey()));
        if(value.flatMap(OverheadLabel::expiresAt).filter(deadline->!this.labelClock.get().isBefore(deadline)).isPresent()) {
            this.labels.remove(body.ownerKey()); value=Optional.empty();
        }
        var current=this.publications.get(body.ownerKey());
        if(current==null || !current.label().equals(value) || !current.bodyId().equals(entity) || !current.worldId().equals(world)) {
            current=new LabelPublicationSnapshot(body.actorId(),entity,world,UUID.randomUUID(),
                value.map(ignored->new PluginKey("epicai-villagers")),value,1L);
            this.publications.put(body.ownerKey(),current);
        }
        return current;
    }

    private boolean skinInstalled(final MannequinPresentation presentation) {
        return presentation.skinKey().map(this.installedSkins::contains).orElse(true);
    }

    @Override
    public ApiResult<MannequinPresentation> presentation(final ActorId actorId) {
        return this.ownerOf(actorId).map(this::presentation).orElseGet(FakeMannequins::unknownActor);
    }

    @Override
    public ApiResult<ActorId> updatePresentation(
        final PluginKey submitter,
        final ActorId actorId,
        final MannequinPresentation presentation
    ) {
        return this.ownerOf(actorId)
            .map(owner -> this.updatePresentation(submitter, owner, presentation))
            .orElseGet(FakeMannequins::unknownActor);
    }

    @Override
    public ApiResult<ActorId> ensureLoadout(final PluginKey submitter, final ActorId actorId, final Loadout loadout) {
        return this.ownerOf(actorId)
            .map(owner -> this.ensureLoadout(submitter, owner, loadout))
            .orElseGet(FakeMannequins::unknownActor);
    }

    @Override
    public ApiResult<LabelPublicationSnapshot> label(final ActorId actorId) {
        return this.ownerOf(actorId).map(this::label).orElseGet(FakeMannequins::unknownActor);
    }

    /** The owner key a registered actor was ensured under. */
    private Optional<OwnerKey> ownerOf(final ActorId actorId) {
        return Optional.ofNullable(this.actors.snapshots.get(actorId)).map(ActorSnapshot::ownerKey);
    }

    private static <T> ApiResult<T> unknownActor() {
        return failure(ApiOutcome.NOT_FOUND, "actor_not_found", "actor is not registered");
    }
}
