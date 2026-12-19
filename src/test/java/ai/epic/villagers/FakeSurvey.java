package ai.epic.villagers;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.world.BuildingSurvey;
import ai.epic.core.api.world.BuildingSurveyId;
import ai.epic.core.api.world.BuildingSurveyRequest;
import ai.epic.core.api.world.BuildingSurveyState;
import ai.epic.core.api.world.GroundColumnFact;
import ai.epic.core.api.world.GroundFluid;
import ai.epic.core.api.world.GroundRead;
import ai.epic.core.api.world.GroundReadId;
import ai.epic.core.api.world.GroundReadRequest;
import ai.epic.core.api.world.GroundReadSource;
import ai.epic.core.api.world.GroundReadState;
import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.core.api.world.WorldSurveyService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Building survey double, part of {@link VillagerCoreApiFixture}: it records each request in
 * {@link #requests}, accepts it as Core does ({@code ACCEPTED} carrying the id), and reports a
 * survey as still running until a test finishes it with
 * {@link #complete} or {@link #fail}; while {@link #refuseNext} is set the next request is refused
 * {@code CONFLICT}. Ground reads are recorded in {@link #groundRequests} and answered at once from
 * {@link #ground}, flat live ground at y 64 unless a test replaces it. Temporary area reads record the exact owner, geometry and request ID. Block-key reads (Core API 3.3) are recorded in
 * {@link #blockRequests} and answered complete from {@link #blockKeys} at the first poll, air read from disk
 * unless a test replaces it. With {@link #readSlots} set, ground and block-key reads share that many running reads, as
 * Core's per-plugin limit, and one past it is refused {@code UNAVAILABLE ground_reads_saturated}, as Core does; while {@link #reading} is set, running
 * reads answer {@code READING} and keep their slots; while {@link #evicted} is set, a polled block-key read is not found.
 * Block-history reads (Core API 3.52) are recorded in {@link #historyRequests} and answered complete from
 * {@link #history}, no removal unless a test replaces it.
 */
public final class FakeSurvey implements WorldSurveyService {
    /** Exact lease identity and geometry for retain/release parity. */
    public record Area(ai.epic.core.api.PluginKey owner, UUID id, ai.epic.core.api.WorldPosition center, int radius) {}
    public final List<Area> retains = new ArrayList<>();
    public final List<Area> releases = new ArrayList<>();
    public java.util.function.Function<Area, ApiResult<Boolean>> area = ignored -> ApiResult.success(false);

    @Override
    public ApiResult<Boolean> retainExistingArea(final ai.epic.core.api.PluginKey owner, final UUID requestId,
                                                final ai.epic.core.api.WorldPosition center, final int radiusBlocks) {
        final Area requested = new Area(owner, requestId, center, radiusBlocks);
        this.retains.add(requested);
        return this.area.apply(requested);
    }

    @Override
    public ApiResult<Boolean> releaseExistingArea(final ai.epic.core.api.PluginKey owner, final UUID requestId,
                                                 final ai.epic.core.api.WorldPosition center, final int radiusBlocks) {
        this.releases.add(new Area(owner, requestId, center, radiusBlocks));
        return ApiResult.success(true);
    }

    public final List<BuildingSurveyRequest> requests = new ArrayList<>();
    public final Map<BuildingSurveyId, BuildingSurvey> surveys = new HashMap<>();
    public boolean refuseNext;
    public final List<GroundReadRequest> groundRequests = new ArrayList<>();
    public java.util.function.BiFunction<Integer, Integer, GroundColumnFact> ground = (x, z) -> new GroundColumnFact(
        x, z, GroundReadSource.LIVE, java.util.OptionalInt.of(64), java.util.Optional.of("minecraft:grass_block"),
        GroundFluid.NONE, java.util.OptionalInt.empty(), java.util.Optional.empty()
    );
    private final Map<GroundReadId, GroundReadRequest> groundReads = new HashMap<>();

    @Override
    public ApiResult<BuildingSurveyId> surveyBuildings(final BuildingSurveyRequest request) {
        if (this.refuseNext) {
            this.refuseNext = false;
            return ApiResult.failure(ApiOutcome.CONFLICT, "survey_limit", "two surveys are already running");
        }
        this.requests.add(request);
        final BuildingSurveyId id = new BuildingSurveyId(UUID.randomUUID());
        this.surveys.put(id, new BuildingSurvey(id, BuildingSurveyState.SURVEYING, "surveying", List.of(), 0, Instant.EPOCH));
        return ApiResult.accepted(id);
    }

    @Override
    public ApiResult<BuildingSurvey> buildingSurvey(final BuildingSurveyId id) {
        final BuildingSurvey survey = this.surveys.get(id);
        return survey == null
            ? ApiResult.failure(ApiOutcome.NOT_FOUND, "survey_not_found", "no such survey")
            : ApiResult.success(survey);
    }

    /** @return the newest survey's id */
    public BuildingSurveyId last() {
        return this.surveys.keySet().stream()
            .filter(id -> this.surveys.get(id).state() == BuildingSurveyState.SURVEYING)
            .findFirst()
            .orElseThrow();
    }

    /**
     * Finishes a survey.
     *
     * @param id the survey
     * @param buildings what it found
     * @param unknownSections sections it could not read
     */
    public void complete(final BuildingSurveyId id, final List<SurveyedBuilding> buildings, final int unknownSections) {
        this.surveys.put(id, new BuildingSurvey(id, BuildingSurveyState.COMPLETE, "complete", buildings, unknownSections, Instant.EPOCH));
    }

    /**
     * Fails a survey.
     *
     * @param id the survey
     */
    public void fail(final BuildingSurveyId id) {
        this.surveys.put(id, new BuildingSurvey(id, BuildingSurveyState.FAILED, "failed", List.of(), 0, Instant.EPOCH));
    }

    /** How many ground and block-key reads may run at once, shared as Core's per-plugin limit; unbounded by default. */
    public int readSlots = Integer.MAX_VALUE;
    /** While set, ground and block-key reads answer {@code READING} and keep their slots, as a slow disk read does. */
    public boolean reading;
    /** While set, a block-key read polled is no longer known ({@code NOT_FOUND}), as when Core evicted it unpolled. */
    public boolean evicted;
    private final java.util.Set<Object> readsRunning = new java.util.HashSet<>();

    @Override
    public ApiResult<GroundReadId> readGround(final GroundReadRequest request) {
        if (this.readsRunning.size() >= this.readSlots) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "ground_reads_saturated", "fixture");
        }
        this.groundRequests.add(request);
        final GroundReadId id = new GroundReadId(UUID.randomUUID());
        this.readsRunning.add(id);
        this.groundReads.put(id, request);
        return ApiResult.accepted(id);
    }

    @Override
    public ApiResult<GroundRead> groundRead(final GroundReadId id) {
        final GroundReadRequest request = this.groundReads.get(id);
        if (request == null) {
            return ApiResult.failure(ApiOutcome.NOT_FOUND, "ground_read_not_found", "fixture");
        }
        if (this.reading) {
            return ApiResult.success(new GroundRead(id, GroundReadState.READING, "reading", List.of(), Instant.EPOCH));
        }
        this.readsRunning.remove(id);
        return ApiResult.success(new GroundRead(id, GroundReadState.COMPLETE, "read",
            request.columns().stream().map(column -> this.ground.apply(column.x(), column.z())).toList(), Instant.EPOCH));
    }

    /** Block-activity reads asked for, in order (Core API 2.108). */
    public final List<ai.epic.core.api.world.BlockActivityRequest> activityRequests = new ArrayList<>();
    /** The refusal code the next activity read answers with, or null to accept it. */
    public String activityRefusal;
    /** What a block-activity read answers: the state and the players found; READING until set otherwise. */
    public ai.epic.core.api.world.BlockActivityState activityState = ai.epic.core.api.world.BlockActivityState.COMPLETE;
    public List<ai.epic.core.api.world.PlayerBlockActivity> activityPlayers = List.of();

    @Override
    public ApiResult<ai.epic.core.api.world.BlockActivityId> readBlockActivity(final ai.epic.core.api.world.BlockActivityRequest request) {
        if (this.activityRefusal != null) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, this.activityRefusal, "fixture");
        }
        this.activityRequests.add(request);
        return ApiResult.accepted(new ai.epic.core.api.world.BlockActivityId(UUID.randomUUID()));
    }

    @Override
    public ApiResult<ai.epic.core.api.world.BlockActivityRead> blockActivity(final ai.epic.core.api.world.BlockActivityId id) {
        return ApiResult.success(new ai.epic.core.api.world.BlockActivityRead(
            id, this.activityState, "fixture", this.activityPlayers, false, Instant.EPOCH));
    }

    /** Block-key reads asked for, in order (Core API 3.3). */
    public final List<ai.epic.core.api.world.BlockKeyReadRequest> blockRequests = new ArrayList<>();
    /** What a block-key read finds at a cell. */
    public java.util.function.Function<ai.epic.core.api.world.BlockCoordinate, ai.epic.core.api.world.BlockKeyFact> blockKeys =
        cell -> new ai.epic.core.api.world.BlockKeyFact(cell, GroundReadSource.DISK, java.util.Optional.of("minecraft:air"));
    private final Map<ai.epic.core.api.world.BlockKeyReadId, ai.epic.core.api.world.BlockKeyReadRequest> blockReads = new HashMap<>();

    @Override
    public ApiResult<ai.epic.core.api.world.BlockKeyReadId> readBlocks(final ai.epic.core.api.world.BlockKeyReadRequest request) {
        if (this.readsRunning.size() >= this.readSlots) {
            return ApiResult.failure(ApiOutcome.UNAVAILABLE, "ground_reads_saturated", "fixture");
        }
        this.blockRequests.add(request);
        final ai.epic.core.api.world.BlockKeyReadId id = new ai.epic.core.api.world.BlockKeyReadId(UUID.randomUUID());
        this.readsRunning.add(id);
        this.blockReads.put(id, request);
        return ApiResult.accepted(id);
    }

    @Override
    public ApiResult<ai.epic.core.api.world.BlockKeyRead> blockKeyRead(final ai.epic.core.api.world.BlockKeyReadId id) {
        final ai.epic.core.api.world.BlockKeyReadRequest request = this.evicted ? this.blockReads.remove(id) : this.blockReads.get(id);
        if (this.evicted) {
            this.readsRunning.remove(id);
        }
        if (request == null || this.evicted) {
            return ApiResult.failure(ApiOutcome.NOT_FOUND, "block_read_not_found", "fixture");
        }
        if (this.reading) {
            return ApiResult.success(new ai.epic.core.api.world.BlockKeyRead(id, GroundReadState.READING, "reading", List.of(),
                Instant.EPOCH));
        }
        this.readsRunning.remove(id);
        return ApiResult.success(new ai.epic.core.api.world.BlockKeyRead(id, GroundReadState.COMPLETE, "read",
            request.cells().stream().map(this.blockKeys).toList(), Instant.EPOCH));
    }

    /** Block-history reads asked for, in order (Core API 3.52). */
    public final List<ai.epic.core.api.world.BlockHistoryRequest> historyRequests = new ArrayList<>();
    /** What a block-history read finds at a cell: no removal unless a test replaces it. */
    public java.util.function.Function<ai.epic.core.api.world.BlockCoordinate, ai.epic.core.api.world.BlockHistoryFact> history =
        cell -> new ai.epic.core.api.world.BlockHistoryFact(cell, java.util.Optional.empty(), false);
    private final Map<ai.epic.core.api.world.BlockHistoryId, ai.epic.core.api.world.BlockHistoryRequest> historyReads = new HashMap<>();
    /** While set, a block-history read ends FAILED, {@code block_log_failed}, as when a lookup throws. */
    public boolean historyFails;

    @Override
    public ApiResult<ai.epic.core.api.world.BlockHistoryId> readBlockHistory(final ai.epic.core.api.world.BlockHistoryRequest request) {
        this.historyRequests.add(request);
        final ai.epic.core.api.world.BlockHistoryId id = new ai.epic.core.api.world.BlockHistoryId(UUID.randomUUID());
        this.historyReads.put(id, request);
        return ApiResult.accepted(id);
    }

    @Override
    public ApiResult<ai.epic.core.api.world.BlockHistoryRead> blockHistory(final ai.epic.core.api.world.BlockHistoryId id) {
        final ai.epic.core.api.world.BlockHistoryRequest request = this.historyReads.get(id);
        if (request == null) {
            return ApiResult.failure(ApiOutcome.NOT_FOUND, "block_history_not_found", "fixture");
        }
        if (this.historyFails) {
            return ApiResult.success(new ai.epic.core.api.world.BlockHistoryRead(id, ai.epic.core.api.world.BlockActivityState.FAILED,
                "block_log_failed", List.of(), Instant.EPOCH));
        }
        return ApiResult.success(new ai.epic.core.api.world.BlockHistoryRead(id, ai.epic.core.api.world.BlockActivityState.COMPLETE,
            "read", request.cells().stream().map(this.history).toList(), Instant.EPOCH));
    }
}
