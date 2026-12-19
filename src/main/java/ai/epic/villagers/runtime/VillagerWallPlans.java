package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.world.GroundColumn;
import ai.epic.core.api.world.GroundColumnFact;
import ai.epic.core.api.world.GroundFluid;
import ai.epic.core.api.world.GroundRead;
import ai.epic.core.api.world.GroundReadId;
import ai.epic.core.api.world.GroundReadRequest;
import ai.epic.core.api.world.GroundReadSource;
import ai.epic.core.api.world.GroundReadState;
import ai.epic.core.api.world.WorldSurveyService;
import ai.epic.villagers.subject.VillagerOwnership;
import ai.epic.villagers.wall.VillagerWallLayout;
import ai.epic.villagers.wall.VillagerWallPalette;
import ai.epic.villagers.wall.VillagerWallPlan;
import ai.epic.villagers.wall.VillagerWallPlanStore;
import ai.epic.villagers.wall.VillagerWallPlanner;
import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Plans each village's wall once and keeps the plan (villages build walls for
 * defence, around their defended area, in their own kind of blocks, in a shape chosen at random).
 *
 * <p>For each village in the capture that has no plan yet, the outline is laid out around the
 * village's defended area, widened so every recorded piece of the village (houses, roads, outbuildings) lies
 * {@link #ROOM_BLOCKS} inside it ({@link #enclosing}; the wall goes "around the full village including all
 * the roads and out buildings leaving plently of room"); a kept plan with a column on one of them is planned again
 * ({@link #crosses}) ({@link VillagerDefendedArea}; {@link VillagerWallLayout}, seeded by the
 * village key, so the shape survives a restart), its palette is taken from the biome at the center
 * ({@link VillagerWallPalette#of}, through {@code biomes}), and it is fitted to the ground by
 * {@link VillagerWallPlanner} from Core's ground read ({@code survey().readGround}, API 2.94: live
 * in loaded chunks, from the region file otherwise, nothing loaded or generated). The planner names
 * the columns it still needs, and each round reads them (at most
 * {@link GroundReadRequest#MAXIMUM_COLUMNS} a request; a stage read in parts counts once) until it can plan or
 * {@link #MAXIMUM_ROUNDS} pass; one read runs at a time across villages. A read that fails, or a plan that gives up, is
 * tried again after {@link #RETRY_TICKS}. A finished plan is saved to {@link VillagerWallPlanStore}
 * and logged with what it takes to build. Building it is a later step. Server-thread only.</p>
 */
public final class VillagerWallPlans {
    static final long RETRY_TICKS = 1_200L;
    /** The ring and center, then up to two rounds (shore rays, the bent ring) for each bend pass. */
    static final int MAXIMUM_ROUNDS = 3 + 2 * 4;

    private final VillagerWallPlanStore store;
    private final WorldSurveyService survey;
    private final Function<VillagerResidentCapture.Village, String> biomes;
    private final Logger logger;
    private final Map<String, VillagerWallPlan> plans = new LinkedHashMap<>();
    private final Map<String, Long> nextTryTick = new HashMap<>();
    private Planning planning;
    private boolean recordsReadable;
    /**
     * Blocks of room left between the village's outermost recorded piece and its wall ("The wall was to go
     * around the full village including all the roads and out buildings leaving plently of room inside the town wall").
     */
    static final int ROOM_BLOCKS = 8;
    /** Each village's recorded pieces (houses, roads, outbuildings) as {@code {minX, minZ, maxX, maxZ}}; none until set. */
    private Function<String, List<int[]>> footprints = village -> List.of();
    /** Villages whose kept plan was checked against their footprints this run. */
    private final java.util.Set<String> checked = new java.util.HashSet<>();

    /**
     * Creates the owner and reads the stored plans.
     *
     * @param store the plan file
     * @param survey Core's world survey, for ground reads
     * @param biomes the namespaced biome key at a village's center
     * @param logger plugin logger
     */
    public VillagerWallPlans(
        final VillagerWallPlanStore store,
        final WorldSurveyService survey,
        final Function<VillagerResidentCapture.Village, String> biomes,
        final Logger logger
    ) {
        this.store = Objects.requireNonNull(store, "store");
        this.survey = Objects.requireNonNull(survey, "survey");
        this.biomes = Objects.requireNonNull(biomes, "biomes");
        this.logger = Objects.requireNonNull(logger, "logger");
        try {
            this.plans.putAll(store.load());
            this.recordsReadable=true;
        } catch (IOException failure) {
            logger.warning("Village wall plans not kept (" + failure.getMessage() + "); villages plan their walls again.");
        }
    }
    boolean recordsReadable(){return this.recordsReadable;}

    /**
     * Sets each village's recorded pieces, which its wall goes around with {@link #ROOM_BLOCKS} to spare; a kept plan with a
     * column on one of them is planned again.
     *
     * @param footprints by village key, each piece's {@code {minX, minZ, maxX, maxZ}}
     */
    void footprints(final Function<String, List<int[]>> footprints) {
        this.footprints = Objects.requireNonNull(footprints, "footprints");
    }

    /**
     * The radius a wall's circle needs: the defended radius, or more, so every recorded piece lies at least
     * {@link #ROOM_BLOCKS} inside it. Square, rectangle and triangle are drawn around that circle, so they hold it too.
     */
    static double enclosing(final double centerX, final double centerZ, final double defended, final List<int[]> pieces) {
        double radius = defended;
        for (int[] box : pieces) {
            for (int[] corner : new int[][] {{box[0], box[1]}, {box[0], box[3] + 1}, {box[2] + 1, box[1]}, {box[2] + 1, box[3] + 1}}) {
                radius = Math.max(radius, Math.hypot(corner[0] - centerX, corner[1] - centerZ) + ROOM_BLOCKS);
            }
        }
        return radius;
    }

    /** Whether a plan has a built or gate column on one of a village's recorded pieces. */
    static boolean crosses(final VillagerWallPlan plan, final List<int[]> pieces) {
        return plan.columns().stream().filter(column -> column.kind() != VillagerWallPlan.Kind.SKIPPED)
            .anyMatch(column -> pieces.stream().anyMatch(box -> column.x() >= box[0] && column.x() <= box[2]
                && column.z() >= box[1] && column.z() <= box[3]));
    }

    /**
     * Advances the running plan's ground read, or starts planning a village that has no plan.
     *
     * @param currentTick server tick
     * @param capture the latest capture
     */
    public void tick(final long currentTick, final VillagerResidentCapture capture) {
        if (!capture.complete()) {
            return;
        }
        if (this.planning != null) {
            this.advance(currentTick);
            return;
        }
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final String key = village.key();
            final VillagerWallPlan kept = this.plans.get(key);
            if (kept != null && this.checked.add(key)) {
                final List<int[]> pieces = this.footprints.apply(key);
                if (!pieces.isEmpty() && crosses(kept, pieces)) {
                    // Live on the test server Firholt's wall line crossed a house roof at 650,69,-1037 ("If the wall
                    // is running into a house the wall is in the wrong place"). What is built of it stands.
                    this.plans.remove(key);
                    this.logger.info("Village " + key + "'s wall plan runs through its own houses or roads; it is planned again around "
                        + "the whole village with " + ROOM_BLOCKS + " blocks to spare. What was built of the old line stands.");
                }
            }
            if (this.plans.containsKey(key) || currentTick < this.nextTryTick.getOrDefault(key, Long.MIN_VALUE)) {
                continue;
            }
            this.nextTryTick.put(key, currentTick + RETRY_TICKS);
            final VillagerDefendedArea area = village.defendedArea();
            this.planning = new Planning(
                key, village.world().getUID(),
                VillagerWallLayout.layOut(key.hashCode(), village.center().getX(), village.center().getZ(),
                    enclosing(village.center().getX(), village.center().getZ(), area.radiusBlocks(), this.footprints.apply(key))),
                VillagerWallPalette.of(this.biomes.apply(village)),
                village.center().getBlockX(), village.center().getBlockZ()
            );
            this.plan(currentTick);
            return;
        }
    }

    private void advance(final long currentTick) {
        final Planning current = this.planning;
        final ApiResult<GroundRead> read = this.survey.groundRead(current.pending);
        if (read.value().isEmpty() || read.value().orElseThrow().state() == GroundReadState.FAILED) {
            this.logger.info("Village " + current.key + " wall ground read ended without a result: "
                + read.value().map(GroundRead::detail).orElse(read.code()) + "; retrying later.");
            this.planning = null;
            return;
        }
        if (read.value().orElseThrow().state() == GroundReadState.READING) {
            return;
        }
        for (GroundColumnFact fact : read.value().orElseThrow().columns()) {
            current.known.put(new VillagerWallPlanner.Cell(fact.x(), fact.z()), ground(fact));
        }
        this.plan(currentTick);
    }

    /** Plans from what is known; reads what is missing, or keeps the finished plan. */
    private void plan(final long currentTick) {
        final Planning current = this.planning;
        final VillagerWallPlanner.Result result = VillagerWallPlanner.plan(
            current.outline, current.palette, current.centerX, current.centerZ,
            (x, z) -> current.known.getOrDefault(new VillagerWallPlanner.Cell(x, z),
                new VillagerWallPlanner.Ground(VillagerWallPlanner.Surface.UNKNOWN, 0, 0))
        );
        if (result.plan().isPresent()) {
            this.planning = null;
            this.plans.put(current.key, result.plan().orElseThrow());
            try {
                this.store.save(current.key, result.plan().orElseThrow());
            } catch (IOException failure) {
                this.logger.log(Level.WARNING, "Could not save the wall plan of village " + current.key + ".", failure);
            }
            this.logger.info("Village " + current.key + " wall planned: " + summary(result.plan().orElseThrow()) + ".");
            return;
        }
        if (result.missing().isEmpty() || current.rounds >= MAXIMUM_ROUNDS) {
            this.logger.info("Village " + current.key + " wall could not be planned"
                + (result.missing().isEmpty() ? ": its center has no ground" : " in " + MAXIMUM_ROUNDS + " reads") + "; retrying later.");
            this.planning = null;
            return;
        }
        final List<GroundColumn> columns = result.missing().stream()
            .limit(GroundReadRequest.MAXIMUM_COLUMNS)
            .map(cell -> new GroundColumn(cell.x(), cell.z()))
            .toList();
        final ApiResult<GroundReadId> submitted = this.survey.readGround(
            new GroundReadRequest(VillagerOwnership.PLUGIN_KEY, current.worldId, columns)
        );
        if (submitted.value().isEmpty()) {
            this.logger.info("Village " + current.key + " wall ground read refused: " + submitted.code() + "; retrying later.");
            this.planning = null;
            return;
        }
        current.pending = submitted.value().orElseThrow();
        // A stage too large for one read is read in parts, and only the read that ends a stage counts: a wall around the whole
        // village has more columns than one read holds, and live on the test server Firholt's ran out of rounds.
        if (result.missing().size() <= GroundReadRequest.MAXIMUM_COLUMNS) {
            current.rounds++;
        }
    }

    /**
     * One column fact as the planner's ground: never-generated or lava as unbuildable, water with its
     * surface, and ice as water too deep to fill.
     */
    static VillagerWallPlanner.Ground ground(final GroundColumnFact fact) {
        if (fact.source() == GroundReadSource.UNREAD || fact.groundY().isEmpty() || fact.fluid() == GroundFluid.LAVA) {
            return new VillagerWallPlanner.Ground(VillagerWallPlanner.Surface.UNREAD, 0, 0);
        }
        final int groundY = fact.groundY().getAsInt();
        if (fact.groundBlock().filter("minecraft:ice"::equals).isPresent()) {
            // Ice melts near light and leaves the wall standing in water, which walled a forester onto
            // an island (live 2026-10-28); read it as water of unknown depth, so the wall bends round it.
            return new VillagerWallPlanner.Ground(VillagerWallPlanner.Surface.WATER,
                groundY - VillagerWallPlanner.MAXIMUM_FILL_BLOCKS - 1, groundY);
        }
        return fact.fluid() == GroundFluid.WATER
            ? new VillagerWallPlanner.Ground(VillagerWallPlanner.Surface.WATER, groundY, fact.fluidTopY().getAsInt())
            : new VillagerWallPlanner.Ground(VillagerWallPlanner.Surface.LAND, groundY, groundY);
    }

    /**
     * Reports a village's wall plan.
     *
     * @param villageKey village cluster key
     * @return its plan, or empty before one was made
     */
    public Optional<VillagerWallPlan> plan(final String villageKey) {
        return Optional.ofNullable(this.plans.get(villageKey));
    }

    /** @return every village's plan by village key */
    public Map<String, VillagerWallPlan> plans() {
        return Map.copyOf(this.plans);
    }

    /** Forgets the retry times and the plan under way; the finished plans stay. */
    public void stop() {
        this.nextTryTick.clear();
        this.planning = null;
    }

    /**
     * Describes a plan for a log or a command.
     *
     * @param plan a plan
     * @return its shape, size, gates, lights, skipped columns and blocks
     */
    public static String summary(final VillagerWallPlan plan) {
        return plan.shape().name().toLowerCase(java.util.Locale.ROOT) + ", " + plan.columns().size() + " columns, "
            + plan.gates() + " gates, " + plan.lights() + " lights, " + plan.skipped() + " skipped below cliffs; needs "
            + plan.baseBlocks() + " " + plan.palette().base() + ", " + plan.topBlocks() + " " + plan.palette().top() + ", "
            + plan.gates() + " " + plan.palette().gate() + ", " + plan.lights() + " " + plan.palette().light();
    }

    /** One village's wall being planned: its outline, palette, what is known, and the read in Core. */
    private static final class Planning {
        private final String key;
        private final UUID worldId;
        private final VillagerWallLayout.Outline outline;
        private final VillagerWallPalette palette;
        private final int centerX;
        private final int centerZ;
        private final Map<VillagerWallPlanner.Cell, VillagerWallPlanner.Ground> known = new HashMap<>();
        private GroundReadId pending;
        private int rounds;

        private Planning(
            final String key,
            final UUID worldId,
            final VillagerWallLayout.Outline outline,
            final VillagerWallPalette palette,
            final int centerX,
            final int centerZ
        ) {
            this.key = key;
            this.worldId = worldId;
            this.outline = outline;
            this.palette = palette;
            this.centerX = centerX;
            this.centerZ = centerZ;
        }
    }
}
