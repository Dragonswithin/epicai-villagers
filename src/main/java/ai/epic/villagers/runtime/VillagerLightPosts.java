package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.world.GroundColumn;
import ai.epic.core.api.world.GroundColumnFact;
import ai.epic.core.api.world.GroundFluid;
import ai.epic.core.api.world.GroundRead;
import ai.epic.core.api.world.GroundReadId;
import ai.epic.core.api.world.GroundReadRequest;
import ai.epic.core.api.world.GroundReadState;
import ai.epic.core.api.world.WorldSurveyService;
import ai.epic.villagers.subject.VillagerOwnership;
import ai.epic.villagers.wall.VillagerLightPostLayout;
import ai.epic.villagers.wall.VillagerWallCells;
import ai.epic.villagers.wall.VillagerWallPlan;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * Knows where each walled village's light posts stand, from Core's ground read of the candidate
 * columns ({@link VillagerLightPostLayout}; API 2.94 and 2.100: live in loaded chunks, from the region
 * file otherwise, nothing loaded).
 *
 * <p>Once a village has a wall plan ({@link VillagerWallPlans}), its candidate post columns inside
 * the wall's nearest column to the center are read in one request, one village at a time; the posts
 * that may stand become cells after the wall's ({@link #cells}), which {@link VillagerWallBuilding}
 * builds once the wall is done. A refused or failed read is tried again after {@link #RETRY_TICKS}.
 * Posts are kept in memory and read again after a restart. Each finished read is logged with its
 * post count. Server-thread only.</p>
 */
public final class VillagerLightPosts {
    static final long RETRY_TICKS = 1_200L;

    private final WorldSurveyService survey;
    private final Function<String, Optional<VillagerWallPlan>> plans;
    private final Logger logger;
    private final Map<String, List<VillagerWallCells.Cell>> posts = new HashMap<>();
    private final Map<String, Long> nextTryTick = new HashMap<>();
    private String reading;
    private GroundReadId pending;
    private VillagerWallPlan readingPlan;

    /**
     * Creates the owner.
     *
     * @param survey Core's world survey, for ground reads
     * @param plans a village's wall plan
     * @param logger plugin logger
     */
    public VillagerLightPosts(
        final WorldSurveyService survey,
        final Function<String, Optional<VillagerWallPlan>> plans,
        final Logger logger
    ) {
        this.survey = Objects.requireNonNull(survey, "survey");
        this.plans = Objects.requireNonNull(plans, "plans");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Advances the running read, or reads the posts of a walled village that has none yet.
     *
     * @param currentTick server tick
     * @param capture the latest capture
     */
    public void tick(final long currentTick, final VillagerResidentCapture capture) {
        if (!capture.complete()) {
            return;
        }
        if (this.reading != null) {
            this.advance();
            return;
        }
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final String key = village.key();
            final Optional<VillagerWallPlan> plan = this.plans.apply(key);
            if (plan.isEmpty() || this.posts.containsKey(key) || currentTick < this.nextTryTick.getOrDefault(key, Long.MIN_VALUE)) {
                continue;
            }
            this.nextTryTick.put(key, currentTick + RETRY_TICKS);
            final int cx = village.center().getBlockX();
            final int cz = village.center().getBlockZ();
            final double radius = plan.orElseThrow().columns().stream()
                .mapToDouble(column -> Math.hypot(column.x() - cx, column.z() - cz)).min().orElse(0.0D);
            final List<GroundColumn> columns = VillagerLightPostLayout.candidates(cx, cz, radius).stream()
                .limit(GroundReadRequest.MAXIMUM_COLUMNS)
                .map(cell -> new GroundColumn(cell[0], cell[1]))
                .toList();
            if (columns.isEmpty()) {
                this.posts.put(key, List.of());
                continue;
            }
            final ApiResult<GroundReadId> submitted = this.survey.readGround(
                new GroundReadRequest(VillagerOwnership.PLUGIN_KEY, village.world().getUID(), columns)
            );
            if (submitted.value().isEmpty()) {
                this.logger.info("Village " + key + " light post read refused: " + submitted.code() + "; retrying later.");
                return;
            }
            this.reading = key;
            this.readingPlan = plan.orElseThrow();
            this.pending = submitted.value().orElseThrow();
            return;
        }
    }

    /**
     * Reports a village's light post cells.
     *
     * @param villageKey village cluster key
     * @return the cells, bottom up post by post, empty before its read finishes
     */
    public List<VillagerWallCells.Cell> cells(final String villageKey) {
        return this.posts.getOrDefault(villageKey, List.of());
    }

    /** Forgets every village's posts and the running read. */
    public void stop() {
        this.posts.clear();
        this.nextTryTick.clear();
        this.reading = null;
        this.pending = null;
        this.readingPlan = null;
    }

    private void advance() {
        final ApiResult<GroundRead> read = this.survey.groundRead(this.pending);
        if (read.value().isEmpty() || read.value().orElseThrow().state() == GroundReadState.FAILED) {
            this.logger.info("Village " + this.reading + " light post read ended without a result: "
                + read.value().map(GroundRead::detail).orElse(read.code()) + "; retrying later.");
            this.reading = null;
            return;
        }
        if (read.value().orElseThrow().state() == GroundReadState.READING) {
            return;
        }
        final List<VillagerLightPostLayout.Ground> grounds = read.value().orElseThrow().columns().stream()
            .filter(fact -> fact.groundY().isPresent())
            .map(VillagerLightPosts::ground)
            .toList();
        final List<VillagerWallCells.Cell> cells = VillagerLightPostLayout.posts(
            grounds, this.readingPlan.palette(), this.readingPlan.columns().size()
        );
        this.posts.put(this.reading, cells);
        this.logger.info("Village " + this.reading + " light posts: " + cells.size() / (VillagerLightPostLayout.FENCES + 1)
            + " of " + grounds.size() + " grid columns stand on open ground.");
        this.reading = null;
    }

    private static VillagerLightPostLayout.Ground ground(final GroundColumnFact fact) {
        return new VillagerLightPostLayout.Ground(fact.x(), fact.z(), fact.groundY().getAsInt(), fact.groundBlock().orElse(""),
            fact.fluid() == GroundFluid.NONE, fact.trunk().isPresent());
    }
}
