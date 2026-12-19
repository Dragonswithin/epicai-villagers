package ai.epic.villagers;

import static ai.epic.villagers.VillagerCoreApiFixture.failure;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.perception.EntitySightSnapshot;
import ai.epic.core.api.perception.EnvironmentSnapshot;
import ai.epic.core.api.perception.HeardSound;
import ai.epic.core.api.perception.LandmarkEvidence;
import ai.epic.core.api.perception.ObservationCoverage;
import ai.epic.core.api.perception.PerceptionService;
import ai.epic.core.api.perception.PerceptionSnapshot;
import ai.epic.core.api.perception.SightLine;
import ai.epic.core.api.perception.VisibleEntityFact;
import ai.epic.core.api.perception.WorldWeather;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Perception double serving per-actor environment facts, part of {@link VillagerCoreApiFixture}.
 *
 * <p>A test sets each actor's weather and whether rain reaches it with {@link #weather}, and the
 * entities its eyes see with {@link #scenes}; an actor without facts reads {@code UNAVAILABLE},
 * as an unbound body does in Core. Environment, full-scene and entity-only reads are recorded separately so a test can
 * check the per-pass budget. Hostiles near a place answer {@link #hostiles} once a test sets it, unsupported until then.
 * Landmark, sight-line, hearing and whereabouts reads are unsupported.</p>
 */
public final class FakePerception implements PerceptionService {
    public final List<ActorId> environmentReads = new ArrayList<>();
    public final List<ActorId> sceneReads = new ArrayList<>();
    public final List<ActorId> entitySightReads = new ArrayList<>();
    public final Map<ActorId, List<VisibleEntityFact>> scenes = new HashMap<>();
    /** Server tick of the current scene; its default twenty-tick freshness also permits expiry tests. */
    public long sceneTick = 1L;
    private final Map<ActorId, EnvironmentSnapshot> environments = new HashMap<>();

    /** Sets the weather an actor reads and whether rain reaches its block. */
    public void weather(final ActorId actorId, final WorldWeather weather, final boolean rainOnActor) {
        this.environments.put(actorId, new EnvironmentSnapshot(
            actorId, VillagerCoreApiFixture.position(0.5D, 64.0D, 0.5D), "minecraft:overworld",
            1_000L, weather, rainOnActor, rainOnActor, 1L, 21L, Instant.now(), EnvironmentSnapshot.UNKNOWN_BIOME
        ));
    }

    @Override
    public ApiResult<PerceptionSnapshot> scene(final ActorId actorId) {
        this.sceneReads.add(actorId);
        final List<VisibleEntityFact> entities = this.scenes.get(actorId);
        return entities == null
            ? failure(ApiOutcome.UNAVAILABLE, "actor_unbound", "no live body")
            : ApiResult.success(new PerceptionSnapshot(
                actorId, List.of(), List.copyOf(entities),
                new ObservationCoverage(32.0D, 4.0D, entities.size(), 0, true),
                Set.of(), this.sceneTick, this.sceneTick + 20L, Instant.now()
            ));
    }

    @Override
    public ApiResult<EntitySightSnapshot> visibleEntities(final ActorId actorId) {
        this.entitySightReads.add(actorId);
        final List<VisibleEntityFact> entities = this.scenes.get(actorId);
        return entities == null
            ? failure(ApiOutcome.UNAVAILABLE, "actor_unbound", "no live body")
            : ApiResult.success(new EntitySightSnapshot(actorId, entities,
                new ObservationCoverage(32.0D, 32.0D, 0, entities.size(), true),
                Set.of(), this.sceneTick, this.sceneTick + 20L, Instant.now()));
    }

    /** @return a seen entity at a fixture-world position with Core's hostile trait */
    public static VisibleEntityFact entity(
        final java.util.UUID entityId,
        final String typeKey,
        final boolean hostile,
        final double x,
        final double z
    ) {
        return new VisibleEntityFact(
            entityId, java.util.Optional.empty(), typeKey, VillagerCoreApiFixture.position(x, 64.0D, z),
            java.util.Optional.empty(), Map.of("living", "true", "hostile", Boolean.toString(hostile)), false
        );
    }

    @Override
    public ApiResult<EnvironmentSnapshot> environment(final ActorId actorId) {
        this.environmentReads.add(actorId);
        final EnvironmentSnapshot environment = this.environments.get(actorId);
        return environment == null
            ? failure(ApiOutcome.UNAVAILABLE, "actor_unbound", "no live body")
            : ApiResult.success(environment);
    }

    @Override
    public ApiResult<List<LandmarkEvidence>> landmarks(final ActorId actorId) {
        return failure(ApiOutcome.UNSUPPORTED, "landmarks_unsupported", "fixture");
    }

    /** The hostiles {@link #hostilesNear} answers with; null answers unsupported. */
    public List<ai.epic.core.api.perception.HostileSighting> hostiles;
    public boolean hostileAreaComplete = true;
    public final List<WorldPosition> hostileCenters = new ArrayList<>();

    @Override
    public ApiResult<ai.epic.core.api.perception.HostilesNearby> hostilesNear(
        final WorldPosition center, final double radiusBlocks, final int maxResults
    ) {
        this.hostileCenters.add(center);
        return this.hostiles == null ? failure(ApiOutcome.UNSUPPORTED, "hostiles_near_unsupported", "fixture")
            : ApiResult.success(new ai.epic.core.api.perception.HostilesNearby(List.copyOf(this.hostiles), this.hostileAreaComplete, false));
    }

    @Override
    public ApiResult<SightLine> sightLine(final ActorId actorId, final WorldPosition target) {
        return failure(ApiOutcome.UNSUPPORTED, "sight_line_unsupported", "fixture");
    }

    @Override
    public ApiResult<List<HeardSound>> heard(final ActorId actorId, final long afterTick, final int maxResults) {
        return failure(ApiOutcome.UNSUPPORTED, "hearing_unsupported", "fixture");
    }

    @Override
    public ApiResult<List<ai.epic.core.api.perception.ActorStay>> whereabouts(final ActorId actorId, final int limit) {
        return failure(ApiOutcome.UNSUPPORTED, "whereabouts_unsupported", "fixture");
    }
}
