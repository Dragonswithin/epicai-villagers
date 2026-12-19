package ai.epic.villagers.runtime;

import ai.epic.villagers.farm.VillagerFarmSites;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.capability.CapabilityAvailability;
import ai.epic.core.api.capability.CapabilityService;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.state.ActorPose;
import ai.epic.core.api.state.StateService;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Tends village fields: crop farmers harvest ripe crops, gather what falls, till trampled
 * farmland, replant, and store surplus harvest, entirely through Core's directed world actions
 * (with Core's approach), pickups, and container transfers. When bound to Core state,
 * admission also checks the actual physical pose on the server thread before claiming a farmer.
 *
 * <p>Each village's farmland comes from {@link VillagerFarmPlotSurvey} whenever the host surveys
 * the village, joined by the plots farmers built ({@link #adopt}, from {@code VillagerFarmBuilding}),
 * whose cells are planted with the plot's crop ({@link #intended}). A crop farmer ({@code VillagerRolePolicyCatalog.isCropFarmerRole}),
 * or in a village with none its stand-in farmer ({@link #standInFarmer}), that is
 * active, free, and off duty or selected for the harvest gets a session only when Core reports block breaking, item-on-block
 * use, and pickup available for it; the world-action gates are an operator opt-in, off by
 * default, and while they are closed farmers roam like any resident. The coordinator reads the
 * field's unreserved cells, chooses the spot with the most ripe crops and trampled cells within
 * {@link #WORK_REACH_BLOCKS} (or, when there are none and the farmer carries a seed, the most
 * open farmland), reserves the cells around it as the session's patch, and hands the session to
 * {@link VillagerFarmSessionRunner}, after ending the farmer's feature visit ({@code claim}: a farmer
 * roaming the village is not busy, since field work comes first; live 2026-10-27, roams kept
 * farmers from ripe fields). A farmer with no work is looked at again after
 * {@link #IDLE_RETRY_TICKS}, one that just worked after {@link #SESSION_COOLDOWN_TICKS}; a
 * start that met another request still driving the farmer is tried again after
 * {@link #RETRY_TICKS}, Core's refusal logged at most every {@link #EXPLAIN_TICKS}. A cell Core's approach could not reach is left out of planning for
 * {@link #UNREACHABLE_COOLDOWN_TICKS}. At most one session starts per pass; a session ends when its farmer leaves its active phase or goes on
 * duty without standing in, its stage clock stops while Core suspends the farmer for a reflex episode, and the host
 * may {@link #preempt} it for a conversation hold. A world action, pickup, or transfer that is
 * still walking the farmer when its session ends is cancelled in Core (API 2.104); only a farmer
 * whose request the cancel did not stop (Core committing it) stays counted as driven until that
 * request's end event or the stage timeout. While the farmer's village chests are at their
 * food cap ({@code foodFull}, {@link VillagerStorehouseStock}) ripe crops wait in the field and no surplus
 * is stored; tilling and sowing go on so the field stays planted ("Keep sowing, leave
 * ripe"). A farmer that finds no work among the cells it can read is walked out to a field of its village
 * that is not loaded, driven by this coordinator meanwhile, and once there is planned for among that field's
 * cells until none has work, carrying its harvest until its last patch there ({@link VillagerFarFieldOutings}).
 * Server-thread only.</p>
 */
public final class VillagerFarmWorkCoordinator {
    static final double WORK_REACH_BLOCKS = 3.0D;
    static final long SESSION_COOLDOWN_TICKS = 200L;
    static final long IDLE_RETRY_TICKS = 600L;
    static final long EXPLAIN_TICKS = 1_200L;
    static final int MAX_CANDIDATES_PER_PASS = 2;
    static final long RETRY_TICKS = 20L;
    /** How long a cell Core's approach could not reach is left out of planning. */
    static final long UNREACHABLE_COOLDOWN_TICKS = 6_000L;
    private static final List<ActorCapability> FIELD_WORK = List.of(
        ActorCapability.BLOCK_BREAKING, ActorCapability.ITEM_ON_BLOCK_USE, ActorCapability.ITEM_PICKUP
    );

    private final InventoryService inventory;
    private final CapabilityService capabilities;
    private StateService physicalState;
    private final VillagerWorkOutcomes workOutcomes;
    private final VillagerFarmPlotSurvey survey;
    private final VillagerFarmSessionRunner runner;
    /** The farmers walked out to a field that is not loaded, or staying at one until its work is done. */
    private final VillagerFarFieldOutings farFields;
    private final java.util.function.Predicate<VillagerResidentView> foodFull;
    private final java.util.function.Consumer<ActorId> claim;
    private final Map<String, List<VillagerFarmCell>> plots = new HashMap<>();
    /** Each observed village's own height, and how many field cells far above or below it were last left out. */
    private final Map<String, Integer> villageY = new HashMap<>();
    /** Each village's stand-in for its harvest while its farmers are at the edge of starving, by village key. */
    private Map<String, ActorId> harvestStandIns = Map.of();
    private final Map<String, Integer> leftFar = new HashMap<>();
    private java.util.function.BiConsumer<String, int[]> fieldDays = (village, counts) -> { };
    /** Farmland of the plots farmers built, by village, with the crop each cell is for. */
    private final Map<String, Map<VillagerFarmCell, VillagerCropKind>> adopted = new HashMap<>();
    /**
     * Each village's field cells where Core refused a harvest {@code player_placed} this run, by its block log: a player
     * planted what grows there. Memory only, so after a restart the next refused harvest finds them again.
     */
    private final Map<String, Set<VillagerFarmCell>> playerFields = new HashMap<>();
    private final Map<ActorId, VillagerFarmSession> sessions = new LinkedHashMap<>();
    private final Map<ActorId, Drain> draining = new HashMap<>();
    private final Map<ActorId, Long> nextEligibleTick = new HashMap<>();
    private final Map<ActorId, Long> explainedUntil = new HashMap<>();
    /** When each farmer's start that Core keeps refusing may next be logged. */
    private final Map<ActorId, Long> retryExplainedUntil = new HashMap<>();
    private final java.util.logging.Logger logger;
    private final Map<VillagerFarmCell, Long> unreachableUntilTick = new HashMap<>();
    private long lastPassTick = Long.MIN_VALUE;

    /**
     * Creates the coordinator.
     *
     * @param worldActions Core world-action service
     * @param inventory Core inventory service for pickups, hand selection, and deposits
     * @param capabilities Core capability service for the world-action gates
     * @param workOutcomes world-action, pickup, and transfer ends learned from Core events
     * @param survey field discovery and live cell reads
     * @param features shared feature catalog naming the village storage
     * @param clock wall clock for authorization expiry
     */
    public VillagerFarmWorkCoordinator(
        final WorldActionService worldActions,
        final InventoryService inventory,
        final CapabilityService capabilities,
        final VillagerWorkOutcomes workOutcomes,
        final VillagerFarmPlotSurvey survey,
        final VillagerVillageFeatureCatalog features,
        final Supplier<Instant> clock
    ) {
        this(worldActions, inventory, capabilities, workOutcomes, survey, features, clock, farmer -> false, actorId -> { },
            java.util.logging.Logger.getLogger(VillagerFarmWorkCoordinator.class.getName()));
    }

    /**
     * Creates the coordinator with a storage cap on field work.
     *
     * @param worldActions Core world actions
     * @param inventory Core inventory
     * @param capabilities Core capabilities
     * @param workOutcomes request ends
     * @param survey the field survey
     * @param features the villages' features
     * @param clock wall clock for authorization expiry
     * @param foodFull whether a farmer's village chests are at their food cap, so its sessions harvest and store nothing
     * @param claim ends a farmer's feature visit just before its session, or its walk out to a far field, starts, since
     *     field work comes first
     * @param logger plugin logger, for why an awake farmer starts no session
     */
    public VillagerFarmWorkCoordinator(
        final WorldActionService worldActions,
        final InventoryService inventory,
        final CapabilityService capabilities,
        final VillagerWorkOutcomes workOutcomes,
        final VillagerFarmPlotSurvey survey,
        final VillagerVillageFeatureCatalog features,
        final Supplier<Instant> clock,
        final java.util.function.Predicate<VillagerResidentView> foodFull,
        final java.util.function.Consumer<ActorId> claim,
        final java.util.logging.Logger logger
    ) {
        this.logger = java.util.Objects.requireNonNull(logger, "logger");
        this.foodFull = java.util.Objects.requireNonNull(foodFull, "foodFull");
        this.claim = java.util.Objects.requireNonNull(claim, "claim");
        this.inventory = java.util.Objects.requireNonNull(inventory, "inventory");
        this.capabilities = java.util.Objects.requireNonNull(capabilities, "capabilities");
        this.workOutcomes = java.util.Objects.requireNonNull(workOutcomes, "workOutcomes");
        this.survey = java.util.Objects.requireNonNull(survey, "survey");
        this.runner = new VillagerFarmSessionRunner(
            java.util.Objects.requireNonNull(worldActions, "worldActions"),
            inventory,
            workOutcomes,
            survey,
            java.util.Objects.requireNonNull(features, "features"),
            java.util.Objects.requireNonNull(clock, "clock"),
            this.logger,
            this::intended
        );
        this.farFields = new VillagerFarFieldOutings(this.claim, this.logger);
    }

    /**
     * Records a village's field from a fresh survey. A known cell whose chunk is not loaded stays known, as the
     * survey could not look at it. Once the village has a field cell within {@link VillagerFarmSites#MAX_CLIMB} of
     * its own height, the cells farther above or below are left out, so nobody is sent to them (Minds, 2026-11-13:
     * the climb to plots seventy blocks below a hill village starved its farmers); the ground stays as it is, and a
     * village with no field near its height keeps the far ones.
     *
     * @param villageKey village cluster key
     * @param world loaded world
     * @param center village center
     */
    public void observe(final String villageKey, final World world, final Location center) {
        final List<VillagerFarmCell> cells = new java.util.ArrayList<>(this.survey.observe(world, center));
        this.adopted.getOrDefault(villageKey, Map.of()).keySet().stream().filter(cell -> !cells.contains(cell)).forEach(cells::add);
        // A survey reads loaded chunks only: a cell whose chunk is not loaded now was not looked at, so it stays known
        // (live 2026-11-12: a village's cells read 72, 46 and 71 on three dawns as its chunks came and went).
        this.plots.getOrDefault(villageKey, List.of()).stream()
            .filter(cell -> !cells.contains(cell) && !world.isChunkLoaded(cell.x() >> 4, cell.z() >> 4)).forEach(cells::add);
        final int height = center.getBlockY();
        this.villageY.put(villageKey, height);
        final long near = cells.stream().filter(cell -> near(cell, height)).count();
        final int far = near == 0 ? 0 : (int) (cells.size() - near);
        if (far > 0) {
            cells.removeIf(cell -> !near(cell, height));
        }
        if (!Integer.valueOf(far).equals(this.leftFar.put(villageKey, far)) && far > 0) {
            this.logger.info("Village " + villageKey + " leaves " + far + " field cells more than " + VillagerFarmSites.MAX_CLIMB
                + " blocks above or below its height y " + height + ": it has " + near + " nearer, and nobody is sent to the far ones.");
        }
        if (cells.isEmpty()) {
            this.plots.remove(villageKey);
        } else {
            this.plots.put(villageKey, cells);
        }
    }

    /**
     * Takes on the farmland of a plot a farmer built, which may lie beyond the survey's reach, with
     * the crop it is planted with.
     *
     * @param villageKey village cluster key
     * @param cells the plot's farmland
     * @param crop its crop
     */
    public void adopt(final String villageKey, final List<VillagerFarmCell> cells, final VillagerCropKind crop) {
        final Map<VillagerFarmCell, VillagerCropKind> village = this.adopted.computeIfAbsent(villageKey, ignored -> new HashMap<>());
        cells.forEach(cell -> village.put(cell, crop));
        final List<VillagerFarmCell> known = new java.util.ArrayList<>(this.plots.getOrDefault(villageKey, List.of()));
        cells.stream().filter(cell -> !known.contains(cell)).forEach(known::add);
        this.plots.put(villageKey, List.copyOf(known));
    }

    /**
     * Reports the crop a built plot's cell is for.
     *
     * @param cell a field cell
     * @return the plot's crop, empty for any other cell
     */
    public java.util.Optional<VillagerCropKind> intended(final VillagerFarmCell cell) {
        return this.adopted.values().stream().map(village -> village.get(cell)).filter(java.util.Objects::nonNull).findFirst();
    }

    /**
     * Reports the crops a village's fields grow now or its built plots are for.
     *
     * @param villageKey village cluster key
     * @param world the village's world
     * @return those crops
     */
    public Set<VillagerCropKind> crops(final String villageKey, final World world) {
        final Set<VillagerCropKind> crops = new HashSet<>(this.adopted.getOrDefault(villageKey, Map.of()).values());
        this.plots.getOrDefault(villageKey, List.of()).forEach(cell -> this.survey.read(world, cell).crop().ifPresent(crops::add));
        return crops;
    }

    /**
     * Lists a village's field cells.
     *
     * @param villageKey village cluster key
     * @return its farmland and trampled cells, as last recorded
     */
    public List<VillagerFarmCell> fields(final String villageKey) {
        return this.plots.getOrDefault(villageKey, List.of());
    }

    /**
     * Counts a village's field cells that carry no crop: bare soil and open farmland, which a seed would plant.
     *
     * @param villageKey village cluster key
     * @param world the village's world
     * @return how many cells wait for seed
     */
    public int unplanted(final String villageKey, final World world) {
        return (int) this.plots.getOrDefault(villageKey, List.of()).stream().map(cell -> this.survey.read(world, cell))
            .filter(state -> state.tillable() || state.plantable()).count();
    }

    /**
     * @param sessions told at each session's end of its village and its cells harvested, tilled again and planted, in
     *     that order, for {@link VillagerFieldDays}
     */
    public void onSessionEnd(final java.util.function.BiConsumer<String, int[]> sessions) {
        this.fieldDays = java.util.Objects.requireNonNull(sessions, "sessions");
    }

    /**
     * @param villageKey village cluster key
     * @return the farmland cells of every field, plot and garden the field work knows for the village
     */
    public List<VillagerFarmCell> knownFieldCells(final String villageKey) {
        return List.copyOf(this.plots.getOrDefault(villageKey, List.of()));
    }

    /**
     * The field cells that grow while no player is near (Minds, as director, 2026-11-15: the surveyed natural fields are the
     * villages' main food, and never a player's own planting): every known cell but those where Core refused a harvest
     * {@code player_placed} this run, its block log saying a player planted what grows there.
     *
     * @param villageKey village cluster key
     * @return those cells
     */
    public List<VillagerFarmCell> growableFieldCells(final String villageKey) {
        return this.plots.getOrDefault(villageKey, List.of()).stream().filter(cell -> this.villageMayGrow(villageKey, cell)).toList();
    }

    /** Whether the soil of a recognized crop is free of a player-planting refusal this run. */
    boolean villageMayGrow(final String village, final VillagerFarmCell soil) {
        return !this.playerFields.getOrDefault(village, Set.of()).contains(soil);
    }

    /** Marks the soil below a berry bush when its gatherer receives a player-placed refusal from Core. */
    void playerPlant(final String village, final VillagerFarmCell soil) {
        this.playerFields.computeIfAbsent(village, ignored -> new HashSet<>()).add(soil);
    }

    /**
     * Counts a village's known field cells.
     *
     * @param villageKey village cluster key
     * @return farmland and trampled cells found
     */
    public int fieldCells(final String villageKey) {
        return this.plots.getOrDefault(villageKey, List.of()).size();
    }

    /**
     * Counts a village's known field cells that lie within {@link VillagerFarmSites#MAX_CLIMB} of its own height.
     *
     * @param villageKey village cluster key
     * @return those cells; every known cell while the village's height is not known yet
     */
    public int nearFieldCells(final String villageKey) {
        final Integer height = this.villageY.get(villageKey);
        return height == null ? this.fieldCells(villageKey)
            : (int) this.plots.getOrDefault(villageKey, List.of()).stream().filter(cell -> near(cell, height)).count();
    }

    /**
     * How a village's known field cells stand now, for an operator's food report.
     *
     * @param cells its known field cells
     * @param near those within {@link VillagerFarmSites#MAX_CLIMB} of the village's height
     * @param loaded those in loaded chunks, which the other counts are of
     * @param sown loaded cells carrying a crop not yet ripe
     * @param ripe loaded cells to harvest
     * @param open loaded farmland with nothing on it
     * @param trampled loaded cells lying bare where farmland was, trodden or dried out unplanted, which a hoe would turn back
     */
    public record FieldCounts(int cells, int near, int loaded, int sown, int ripe, int open, int trampled) {
    }

    /**
     * Counts how a village's field cells stand, reading loaded chunks only.
     *
     * @param villageKey village cluster key
     * @param world the village's world
     * @return the counts
     */
    public FieldCounts fieldCounts(final String villageKey, final World world) {
        final List<VillagerFarmCell> cells = this.plots.getOrDefault(villageKey, List.of());
        int loaded = 0;
        int sown = 0;
        int ripe = 0;
        int open = 0;
        int trampled = 0;
        for (VillagerFarmCell cell : cells) {
            if (world == null || !world.isChunkLoaded(cell.x() >> 4, cell.z() >> 4)) {
                continue;
            }
            loaded++;
            final VillagerFarmPlotSurvey.FieldState state = this.survey.read(world, cell);
            ripe += state.harvestable() ? 1 : 0;
            sown += state.crop().isPresent() && !state.ripe() ? 1 : 0;
            open += state.plantable() ? 1 : 0;
            trampled += state.tillable() ? 1 : 0;
        }
        return new FieldCounts(cells.size(), this.nearFieldCells(villageKey), loaded, sown, ripe, open, trampled);
    }

    /**
     * @param villageKey village cluster key
     * @return the heights of its known field cells, each height once
     */
    public int[] fieldLevels(final String villageKey) {
        return this.plots.getOrDefault(villageKey, List.of()).stream().mapToInt(VillagerFarmCell::y).distinct().toArray();
    }

    /**
     * Tells the coordinator who stands in for a village's harvest while every resident who farms for it is at the
     * edge of starving, or while nobody farms for it ({@code VillagerEdgeStandIns}). A stand-in starts a session only at a ripe cell,
     * or with seed in its pockets at a cell already tilled and open, within {@link VillagerFarmSites#MAX_CLIMB} of the
     * village's height; the session then runs as a farmer's, replanting what it harvested from the seed it gained, but
     * tills nothing. It is no farmer otherwise: it builds no plot and wishes for no hoe.
     *
     * @param standIns each such village's stand-in, by village key
     */
    void harvestStandIns(final Map<String, ActorId> standIns) {
        this.harvestStandIns = Map.copyOf(standIns);
    }

    private boolean standsIn(final VillagerResidentView view) {
        return view.actorId().equals(this.harvestStandIns.get(view.villageKey())) || view.actorId().equals(this.pileHelpers.get(view.villageKey()));
    }

    /**
     * Ripe cells near its height at or above which a village whose farmers are all taken has a neighbour harvest, or half
     * its cells near its height when that is fewer.
     */
    static final int RIPE_HELP_CELLS = 12;
    /** Each village's neighbour who harvests while its ripe cells pile up and no farmer of it is free. */
    private final Map<String, ActorId> pileHelpers = new java.util.HashMap<>();
    /** Villages whose helper has ended a session with a cell harvested since it was named. */
    private final Set<String> pileHarvested = new HashSet<>();

    /**
     * Names, for each village whose ripe cells near its height number {@link #RIPE_HELP_CELLS} or more (or half its cells
     * near its height, when fewer) while none of its
     * farmers is free to harvest them, one free neighbour to harvest them as a stand-in does (Minds, as director,
     * 2026-11-15, from the one-day watch: the savanna village ended its day with 33 ripe cells and one farmer, always
     * taken; a farmer already at a field session counts as taken). The helper is a civilian a stand-in farmer may be ({@link #eligibleStandIn}), awake and free (its
     * village's stand-in crafter or miner too, while nothing it minds keeps it), the lowest actor id first; it harvests only. Once named it
     * keeps the harvest until it has harvested or no ripe cell is left (live 2026-11-29 on the test server: a helper was named and let
     * go 53 times in two hours, each time within seconds, as its village's farmer came free between two jobs, and none
     * harvested); after that it is let go once a farmer is free or the pile is below the mark. A village at its food cap
     * harvests nothing, so it names no helper and lets its helper go ("Keep sowing, leave ripe"). Said
     * once at its start and its end.
     */
    private void helpWithThePile(final VillagerResidentCapture capture, final Set<ActorId> busy) {
        for (Map.Entry<String, List<VillagerFarmCell>> village : this.plots.entrySet()) {
            final String key = village.getKey();
            final List<VillagerResidentView> residents = capture.residents().stream().filter(view -> view.villageKey().equals(key)).toList();
            // A farmer at a field session already has its hands full: the pile still wants another pair.
            final boolean farmerFree = residents.stream().anyMatch(view -> farms(view, capture) && view.phase() == VillagerDailyPhase.ACTIVE
                && !busy.contains(view.actorId()) && !this.activeActorIds().contains(view.actorId()));
            final Optional<VillagerResidentView> any = residents.stream().filter(view -> view.position() != null).findFirst();
            final long pile = any.isEmpty() ? 0L : village.getValue().stream()
                .filter(cell -> near(cell, this.villageY.getOrDefault(key, cell.y())))
                .filter(cell -> this.survey.read(any.orElseThrow().world(), cell).harvestable()).count();
            final boolean capped = any.filter(view -> view.world() != null && this.foodFull.test(view)).isPresent();
            final long ripe = farmerFree || capped ? 0L : pile;
            final long nearCells = village.getValue().stream().filter(cell -> near(cell, this.villageY.getOrDefault(key, cell.y()))).count();
            final long mark = Math.max(1L, Math.min(RIPE_HELP_CELLS, (nearCells + 1L) / 2L));
            final ActorId before = this.pileHelpers.get(key);
            final boolean keeps = before != null && !capped && pile > 0L && !this.pileHarvested.contains(key);
            final Optional<VillagerResidentView> helper = ripe < mark && !keeps ? Optional.empty() : residents.stream()
                .filter(view -> eligibleStandIn(view.professionId()) && view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty())
                // A stand-in crafter or miner may help while free: what it minds keeps it busy, and busy it is not taken.
                .filter(view -> view.actorId().equals(before) || ripe >= mark && !busy.contains(view.actorId()))
                .min(Comparator.comparing((VillagerResidentView view) -> !view.actorId().equals(before))
                    .thenComparing(view -> view.actorId().toString()));
            if (helper.isPresent() && !helper.orElseThrow().actorId().equals(before)) {
                this.pileHelpers.put(key, helper.orElseThrow().actorId());
                this.pileHarvested.remove(key);
                VillagerActivityLogger.plain(this.logger).info(helper.orElseThrow().resident().identityName() + " helps harvest village " + key
                    + "'s " + ripe + " ripe cells: none of its farmers is free.");
            } else if (helper.isEmpty() && before != null) {
                this.pileHelpers.remove(key);
                this.pileHarvested.remove(key);
                VillagerActivityLogger.plain(this.logger).info("Village " + key + "'s harvest needs no helper now: "
                    + (capped ? "its chests are at their food cap" : keeps ? "its helper can no longer harvest"
                        : farmerFree ? "a farmer is free" : "the ripe cells are fewer than " + mark) + ".");
            }
        }
    }

    /** @param defers whether a farmer's deposit at a session's end is put off for now ({@link VillagerHillErrands#defersDeposit}) */
    void deferDeposits(final VillagerFarmSessionRunner.DeferDeposit defers) {
        this.runner.deferDeposits(defers);
    }

    private static boolean near(final VillagerFarmCell cell, final int villageY) {
        return Math.abs(cell.y() - villageY) <= VillagerFarmSites.MAX_CLIMB;
    }

    /**
     * Forgets the fields of villages no longer observed.
     *
     * @param villageKeys villages in the latest capture
     */
    public void retainVillages(final Set<String> villageKeys) {
        this.plots.keySet().retainAll(villageKeys);
        this.villageY.keySet().retainAll(villageKeys);
        this.leftFar.keySet().retainAll(villageKeys);
    }

    /**
     * Runs one pass.
     *
     * @param currentTick server tick
     * @param capture latest resident capture
     * @param busy actors another coordinator or owner currently drives
     * @param suspended actors whose request Core has suspended for an open reflex episode
     * @param submissionAllowed whether this pass may start a session
     * @return the pass summary
     */
    public FarmSummary tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<ActorId> busy,
        final Set<ActorId> suspended,
        final boolean submissionAllowed
    ) {
        final long elapsed = this.lastPassTick == Long.MIN_VALUE ? 0L : Math.max(0L, currentTick - this.lastPassTick);
        this.lastPassTick = currentTick;
        this.drain(currentTick);
        if (!capture.complete()) {
            return new FarmSummary(this.sessions.size(), 0, 0);
        }
        int completed = 0;
        for (VillagerFarmSession session : List.copyOf(this.sessions.values())) {
            final VillagerResidentView view = capture.byActor(session.actorId).orElse(null);
            if (view == null || view.phase() != VillagerDailyPhase.ACTIVE || (view.onDuty() && !this.standsIn(view))) {
                this.end(session, currentTick);
            } else if (suspended.contains(session.actorId)) {
                session.deadlineTick += elapsed;
            } else {
                this.runner.advance(session, currentTick);
                if (session.stage == VillagerFarmSession.Stage.DONE) {
                    this.end(session, currentTick);
                    completed++;
                }
            }
        }
        this.farFields.settle(currentTick, elapsed, capture, suspended, this.sessions.keySet());
        final int started = submissionAllowed ? this.admit(currentTick, capture, busy) : 0;
        return new FarmSummary(this.sessions.size(), started, completed);
    }

    /** Binds the live Core read used to verify that a candidate has physically left its bed. */
    void physicalState(final StateService state) {
        this.physicalState = java.util.Objects.requireNonNull(state, "state");
    }

    /**
     * Allows the session runner to move a farmer off its field before protected pickup, and a farmer with no work it can
     * read to be walked out to a field that is not loaded ({@link VillagerFarFieldOutings}).
     */
    void bankNavigation(final ai.epic.core.api.navigation.NavigationService navigation) {
        this.runner.bankNavigation(navigation);
        this.farFields.navigation(navigation);
    }

    /**
     * Snapshots the exact original drops waiting for this server-thread harvest owner: those queued in a session, and
     * those set aside for their farmer's next pass ({@link VillagerFarmDropMemory}).
     */
    Set<java.util.UUID> reservedHarvestDrops() {
        final Set<java.util.UUID> reserved = this.runner.drops().held(this.lastPassTick);
        this.sessions.values().stream().flatMap(session -> session.collectQueue.stream())
            .forEach(drop -> reserved.add(drop.stack().entityId()));
        return Set.copyOf(reserved);
    }

    /** Checks whether the live server-thread queue, or a farmer's set-aside originals, still own this exact native drop. */
    boolean reservesHarvestDrop(java.util.UUID id) {
        return this.sessions.values().stream().flatMap(session -> session.collectQueue.stream())
            .anyMatch(drop -> drop.stack().entityId().equals(id)) || this.runner.drops().held(this.lastPassTick).contains(id);
    }

    /** Reads the single irrigation bank route carrying this exact original for the private proof. */
    Optional<ai.epic.core.api.navigation.NavigationRequestId> pendingBankWalk(final ActorId actor, final java.util.UUID item) {
        final var session = this.sessions.get(actor);
        return session != null && session.pending != null
            && session.pendingFamily == VillagerFarmSession.PendingFamily.BANK_WALK && item.equals(session.bankWalkDrop)
            ? Optional.of(new ai.epic.core.api.navigation.NavigationRequestId(session.pending)) : Optional.empty();
    }

    /** Returns a read-only snapshot of a pending harvest pickup to the private native trace. */
    Optional<PendingHarvestPickup> pendingHarvestPickup(ActorId actor) {
        var session = this.sessions.get(actor);
        if (session == null || session.pending == null
                || session.pendingFamily != VillagerFarmSession.PendingFamily.PICKUP) return Optional.empty();
        return Optional.of(new PendingHarvestPickup(new ai.epic.core.api.inventory.PickupRequestId(session.pending),
            session.collectQueue.getFirst().stack().entityId(), Optional.ofNullable(session.pendingPickupBank)));
    }

    /** Exact native request, original entity and selected bank for a running collection. */
    record PendingHarvestPickup(ai.epic.core.api.inventory.PickupRequestId request, java.util.UUID entity,
                         Optional<ai.epic.core.api.WorldPosition> bank) {}

    /**
     * @return farmers whose session a neighbour's trade may cut short now ({@code VillagerNeighbourTrades}):
     *     those at field work proper (harvest, till, plant), not collecting drops or on a chest trip, and
     *     not those Core still walks for an ended session; and those walking out to a far field
     */
    public Set<ActorId> interruptibleActorIds() {
        final Set<ActorId> open = new HashSet<>(this.farFields.walkingActorIds());
        for (VillagerFarmSession session : this.sessions.values()) {
            if (session.stage == VillagerFarmSession.Stage.HARVEST || session.stage == VillagerFarmSession.Stage.TILL || session.stage == VillagerFarmSession.Stage.PLANT) {
                open.add(session.actorId);
            }
        }
        return Set.copyOf(open);
    }

    /**
     * Reports the farmers this coordinator drives: every one with a session, every one Core
     * is still walking for an ended session's pickup or transfer, and every one walking out to a field
     * that is not loaded ({@link VillagerFarFieldOutings}).
     *
     * @return farmers no other coordinator may give a route
     */
    public Set<ActorId> activeActorIds() {
        final Set<ActorId> active = new HashSet<>(this.sessions.keySet());
        active.addAll(this.draining.keySet());
        active.addAll(this.farFields.walkingActorIds());
        return Set.copyOf(active);
    }

    /**
     * @return farmers at a far field between two sessions there, while it has work for them: free for every owner with
     *     work for them, and left there by leisure and the village stroll, which would walk them home
     */
    public Set<ActorId> farFieldActorIds() {
        return this.farFields.stationedActorIds();
    }

    /**
     * @return farmers a Core request that walks them still carries, in a session, after it
     *     ended without a cancel stopping it, or on the walk out to a far field; a resident request on one is refused
     *     {@code resident_busy} until it ends, while a conversation hold ends the session and so
     *     cancels the request
     */
    public Set<ActorId> carriedActorIds() {
        final Set<ActorId> carried = new HashSet<>(this.draining.keySet());
        carried.addAll(this.farFields.walkingActorIds());
        this.sessions.values().stream().filter(this.runner::carries).forEach(session -> carried.add(session.actorId));
        return Set.copyOf(carried);
    }

    /**
     * Ends a farmer's session, and its walk out to a far field or its stay there, because another owner, such as a
     * conversation hold, now has it.
     *
     * @param actorId farmer actor
     * @param currentTick server tick
     * @return true when a session or an outing was ended
     */
    public boolean preempt(final ActorId actorId, final long currentTick) {
        final boolean out = this.farFields.release(actorId);
        final VillagerFarmSession session = this.sessions.get(actorId);
        if (session == null) {
            return out;
        }
        this.end(session, currentTick);
        return true;
    }

    /** Ends every session and forgets fields. */
    public void stop() {
        List.copyOf(this.sessions.values()).forEach(session ->
            this.runner.release(session).ifPresent(this.workOutcomes::forget)
        );
        this.sessions.clear();
        this.draining.values().forEach(drain -> this.workOutcomes.forget(drain.requestId()));
        this.draining.clear();
        this.farFields.stop();
        this.runner.drops().stop();
        this.plots.clear();
        this.nextEligibleTick.clear();
        this.retryExplainedUntil.clear();
        this.unreachableUntilTick.clear();
        this.lastPassTick = Long.MIN_VALUE;
    }

    /**
     * Whether a resident works its village's fields: a crop farmer, or in a village with none its
     * stand-in farmer ({@link #standInFarmer}).
     *
     * @param view a resident
     * @param capture the resident capture
     * @return true when it farms
     */
    static boolean farms(final VillagerResidentView view, final VillagerResidentCapture capture) {
        return VillagerRolePolicyCatalog.isCropFarmerRole(view.professionId()) || standInFarmer(view, capture);
    }

    /**
     * Whether a resident farms for a village with no crop farmer (the stand-in rule,
     * as for crafting and mining; live, the village at 113,-294 had a 27-cell wheat field and no
     * farmer, and its residents starved): of the civilians other than a crafting role or a miner, the
     * one with the lowest actor id that is neither its village's stand-in crafter
     * ({@code VillagerCraftingRules#standInCrafter}) nor stand-in miner ({@code VillagerQuarry#standInMiner}).
     *
     * @param view a resident
     * @param capture the resident capture
     * @return true for the village's stand-in farmer
     */
    static boolean standInFarmer(final VillagerResidentView view, final VillagerResidentCapture capture) {
        if (!eligibleStandIn(view.professionId())) {
            return false;
        }
        final List<VillagerResidentView> village = capture.residents().stream()
            .filter(other -> other.villageKey().equals(view.villageKey()))
            .toList();
        if (village.stream().anyMatch(other -> VillagerRolePolicyCatalog.isCropFarmerRole(other.professionId()))) {
            return false;
        }
        return village.stream()
            .filter(other -> eligibleStandIn(other.professionId()))
            .filter(other -> !VillagerCraftingRules.standInCrafter(other, capture) && !VillagerQuarry.standInMiner(other, capture))
            .map(other -> other.actorId().toString())
            .min(Comparator.naturalOrder())
            .map(first -> first.equals(view.actorId().toString()))
            .orElse(false);
    }

    private static boolean eligibleStandIn(final String professionId) {
        return !VillagerRolePolicyCatalog.isGuardRole(professionId) && !VillagerRolePolicyCatalog.isCropFarmerRole(professionId)
            && !VillagerCraftingRules.CRAFTER_ROLES.contains(professionId) && !"miner".equals(professionId);
    }

    /** Logs, at most every {@link #EXPLAIN_TICKS} per farmer, why an awake farmer off duty starts no session. */
    private void explain(final long currentTick, final VillagerResidentCapture capture, final Set<ActorId> busy) {
        for (VillagerResidentView view : capture.residents()) {
            if (!farms(view, capture) || view.phase() != VillagerDailyPhase.ACTIVE
                || view.onDuty() || this.activeActorIds().contains(view.actorId())
                || currentTick < this.explainedUntil.getOrDefault(view.actorId(), Long.MIN_VALUE)) {
                continue;
            }
            this.explainedUntil.put(view.actorId(), currentTick + EXPLAIN_TICKS);
            final List<VillagerFarmCell> cells = this.plots.getOrDefault(view.villageKey(), List.of());
            final String why;
            if (busy.contains(view.actorId())) {
                why = "another owner drives it";
            } else if (cells.isEmpty()) {
                why = "its village has no surveyed farmland";
            } else if (!this.fieldWorkAvailable(view.actorId())) {
                why = "Core's breaking, item use or pickup is off for it";
            } else {
                final List<VillagerFarmPlotSurvey.FieldState> states = cells.stream().map(cell -> this.survey.read(view.world(), cell)).toList();
                // At the food cap ripe crops wait while tilling and sowing go on, so the cells and the seed are said too.
                why = (this.foodFull.test(view) ? "its village's chests are at their food cap, so its ripe crops wait; " : "")
                    + "of " + cells.size() + " cells " + states.stream().filter(VillagerFarmPlotSurvey.FieldState::harvestable).count()
                    + " are ripe, " + states.stream().filter(VillagerFarmPlotSurvey.FieldState::tillable).count() + " bare dirt to till and "
                    + states.stream().filter(VillagerFarmPlotSurvey.FieldState::plantable).count() + " open, and it carries "
                    + (this.carriesSeed(view.actorId()) ? "seed" : "no seed");
            }
            this.logger.info("Farmer " + view.resident().identityName() + " starts no field work: " + why + ".");
        }
    }

    private int admit(final long currentTick, final VillagerResidentCapture capture, final Set<ActorId> busy) {
        this.explain(currentTick, capture, busy);
        this.helpWithThePile(capture, busy);
        final List<VillagerResidentView> candidates = capture.residents().stream()
            .filter(view -> farms(view, capture) || this.standsIn(view))
            // A guard standing in for a village of guards only works its field on duty too.
            .filter(view -> view.phase() == VillagerDailyPhase.ACTIVE && (!view.onDuty() || this.standsIn(view)))
            .filter(view -> !busy.contains(view.actorId()) && !this.activeActorIds().contains(view.actorId()))
            .filter(view -> currentTick >= this.nextEligibleTick.getOrDefault(view.actorId(), 0L))
            .filter(view -> this.plots.containsKey(view.villageKey()))
            .sorted(Comparator.comparing(view -> view.actorId().toString()))
            .limit(MAX_CANDIDATES_PER_PASS)
            .toList();
        for (VillagerResidentView farmer : candidates) {
            final ActorId actorId = farmer.actorId();
            if (this.physicalState != null && this.physicalState.physical(actorId).value()
                .filter(body -> body.pose() != ActorPose.SLEEPING).isEmpty()) {
                continue;
            }
            final boolean available = this.fieldWorkAvailable(actorId);
            final VillagerFarmSession session = available ? this.plan(farmer, currentTick, !farms(farmer, capture)) : null;
            if (session == null) {
                // No work among the cells it can read: a farmer walks out to a field of its village that is not loaded, and
                // is planned for again once it is there, its idle wait cleared.
                final VillagerFarFieldOutings.Asked asked = available && farms(farmer, capture)
                    ? this.farFields.walk(farmer, this.plots.getOrDefault(farmer.villageKey(), List.of()), currentTick)
                    : VillagerFarFieldOutings.Asked.NONE;
                if (asked == VillagerFarFieldOutings.Asked.WALKING) {
                    this.nextEligibleTick.remove(actorId);
                } else {
                    this.nextEligibleTick.put(actorId, currentTick
                        + (asked == VillagerFarFieldOutings.Asked.RETRY ? RETRY_TICKS : IDLE_RETRY_TICKS));
                }
                continue;
            }
            this.claim.accept(actorId);
            final VillagerFarmSessionRunner.Start start = this.runner.start(session, currentTick);
            if (start == VillagerFarmSessionRunner.Start.STARTED) {
                this.sessions.put(actorId, session);
                this.nextEligibleTick.remove(actorId);
                return 1;
            }
            if (start == VillagerFarmSessionRunner.Start.FAILED) {
                this.logger.info("Farmer " + farmer.resident().identityName() + "'s field work at " + session.spot.x() + ","
                    + session.spot.y() + "," + session.spot.z() + " did not start: "
                    + (session.lastRefusal.isEmpty() ? "nothing to harvest in reach" : "Core refused " + session.lastRefusal) + ".");
                // Nobody stands at a far field waiting to try the same start again.
                this.farFields.leave(actorId, farmer.world(), currentTick);
            }
            if (start == VillagerFarmSessionRunner.Start.RETRY && !session.lastRefusal.isEmpty()
                && currentTick >= this.retryExplainedUntil.getOrDefault(actorId, Long.MIN_VALUE)) {
                // A start Core refuses is retried each pass; say why, once a while (live 2026-10-28: Rina's
                // ripe field went unworked with nothing logged).
                this.retryExplainedUntil.put(actorId, currentTick + EXPLAIN_TICKS);
                this.logger.info("Farmer " + farmer.resident().identityName() + "'s field work at " + session.spot.x() + ","
                    + session.spot.y() + "," + session.spot.z() + " waits: Core refused " + session.lastRefusal + ".");
            }
            this.end(session, currentTick);
            this.nextEligibleTick.put(actorId, currentTick
                + (start == VillagerFarmSessionRunner.Start.RETRY ? RETRY_TICKS : IDLE_RETRY_TICKS));
            return 0;
        }
        return 0;
    }

    /**
     * Chooses the unreserved spot with the most work within reach, or null when there is none. For a harvest
     * stand-in the only work is a ripe cell, or with seed an open tilled cell, within {@link VillagerFarmSites#MAX_CLIMB}
     * of the village's height. While the village's chests are at their food cap a ripe cell is nobody's work and the
     * session harvests nothing: tilling and sowing go on so the field stays planted ("Keep sowing,
     * leave ripe"; live 2026-11-29 on the test server, Stonefield held 300 food against its cap of 128, and for five game days
     * 40 ripe cells stood and 62 open cells stayed unsown). A farmer at a far field is planned for among the cells it
     * walked out to until none of them has work ({@link VillagerFarFieldOutings#station}).
     */
    private VillagerFarmSession plan(final VillagerResidentView farmer, final long currentTick, final boolean harvestOnly) {
        final Set<VillagerFarmCell> reserved = new HashSet<>();
        this.sessions.values().forEach(session -> reserved.addAll(session.reach));
        this.unreachableUntilTick.values().removeIf(until -> currentTick >= until);
        reserved.addAll(this.unreachableUntilTick.keySet());
        final Set<VillagerFarmCell> station = this.farFields.station(farmer.actorId());
        final Map<VillagerFarmCell, VillagerFarmPlotSurvey.FieldState> states = new LinkedHashMap<>();
        for (VillagerFarmCell cell : this.plots.getOrDefault(farmer.villageKey(), List.of())) {
            if (!reserved.contains(cell) && (station.isEmpty() || station.contains(cell))) {
                states.put(cell, this.survey.read(farmer.world(), cell));
            }
        }
        final boolean capped = this.foodFull.test(farmer);
        // Bare soil is work only for a farmer with seed: it is tilled to be planted at once, or not at all.
        final boolean seeded = this.carriesSeed(farmer.actorId());
        final boolean hoe = this.inventory.snapshot(farmer.actorId()).value()
            .map(snapshot -> snapshot.aggregateCounts().entrySet().stream()
                .anyMatch(held -> held.getValue() > 0 && held.getKey().value().endsWith("_hoe"))).orElse(false);
        final Integer height = this.villageY.get(farmer.villageKey());
        List<VillagerFarmCell> work = harvestOnly
            ? states.entrySet().stream().filter(entry -> !capped && entry.getValue().harvestable() && (height == null || near(entry.getKey(), height)))
                .map(Map.Entry::getKey).toList()
            // Bare soil is work only for one who can till it: without a hoe a spot of bare cells starts a session with
            // nothing to do, again and again, while ripe cells elsewhere wait (live 2026-11-13: sixteen times "nothing to
            // harvest in reach" beside four ripe cells).
            : cells(states, state -> !capped && state.harvestable() || seeded && hoe && state.tillable());
        if (work.isEmpty() && seeded && !harvestOnly) {
            work = cells(states, VillagerFarmPlotSurvey.FieldState::plantable);
        }
        if (work.isEmpty() && seeded && harvestOnly) {
            // A stand-in also sows cells already tilled near the village's height with seed it carries; it tills nothing
            // (Minds, 2026-11-13: Fallowmere's 8 open cells waited unsown while its only farmer was at the edge).
            work = states.entrySet().stream().filter(entry -> entry.getValue().plantable() && (height == null || near(entry.getKey(), height)))
                .map(Map.Entry::getKey).toList();
        }
        if (work.isEmpty() && !station.isEmpty()) {
            // The far field's work is done: the farmer is let go, and planned for among every cell it can read.
            this.farFields.leave(farmer.actorId(), farmer.world(), currentTick);
            return this.plan(farmer, currentTick, harvestOnly);
        }
        if (work.isEmpty()) {
            return null;
        }
        final List<VillagerFarmCell> candidates = work;
        final Location from = farmer.position();
        final VillagerFarmCell spot = candidates.stream()
            .max(Comparator.comparingLong((VillagerFarmCell cell) ->
                    candidates.stream().filter(other -> inReach(cell, other)).count())
                .thenComparingDouble(cell -> from == null ? 0.0D
                    : -cell.horizontalDistanceSquared(from.getX(), from.getZ())))
            .orElseThrow();
        final VillagerFarmSession session = new VillagerFarmSession(
            farmer.actorId(),
            farmer.snapshot().ownerKey(),
            farmer.villageKey(),
            farmer.world(),
            spot,
            states.keySet().stream().filter(cell -> inReach(spot, cell)).toList()
        );
        session.tills = !harvestOnly;
        session.harvests = !capped;
        // At a far field the harvest is carried while cells beyond this patch wait: the deposit is the walk home. With its
        // last patch there the farmer's stay ends, and the field it could read rests before a walk goes there again.
        session.carriesOn = !station.isEmpty() && states.entrySet().stream().anyMatch(entry -> !session.reach.contains(entry.getKey())
            && (!capped && entry.getValue().harvestable()
                || seeded && (entry.getValue().plantable() || hoe && entry.getValue().tillable())));
        if (!station.isEmpty() && !session.carriesOn) {
            this.farFields.leave(farmer.actorId(), farmer.world(), currentTick);
        }
        return session;
    }

    private boolean carriesSeed(final ActorId actorId) {
        return this.inventory.snapshot(actorId).value()
            .map(snapshot -> VillagerFarmProduce.chooseSeed(null, snapshot.aggregateCounts()).isPresent())
            .orElse(false);
    }

    private boolean fieldWorkAvailable(final ActorId actorId) {
        for (ActorCapability capability : FIELD_WORK) {
            final boolean available = this.capabilities.availability(actorId, capability).value()
                .map(CapabilityAvailability::available)
                .orElse(false);
            if (!available) {
                return false;
            }
        }
        return true;
    }

    private void end(final VillagerFarmSession session, final long currentTick) {
        this.fieldDays.accept(session.villageKey, new int[] {session.harvested.size(), session.tilled, session.planted});
        final Set<VillagerFarmCell> players = this.playerFields.computeIfAbsent(session.villageKey, ignored -> new HashSet<>());
        // What the village harvested or sowed is its own again; what Core refused as a player's planting is the player's.
        players.removeAll(session.harvested.keySet());
        players.removeAll(session.sown);
        players.addAll(session.playerPlaced);
        if (!session.harvested.isEmpty() && session.actorId.equals(this.pileHelpers.get(session.villageKey))) {
            this.pileHarvested.add(session.villageKey);
        }
        if (!session.harvested.isEmpty() || session.planted > 0) {
            final boolean hoe = this.inventory.snapshot(session.actorId).value()
                .map(snapshot -> snapshot.aggregateCounts().keySet().stream().anyMatch(item -> item.value().endsWith("_hoe")))
                .orElse(false);
            this.logger.info("Farm session in village " + session.villageKey + " ended: " + session.harvested.size()
                + " cells harvested, " + session.planted + " planted, " + (hoe ? "with a hoe" : "without a hoe")
                + (session.lastRefusal.isEmpty() ? "" : " (last refusal " + session.lastRefusal + ")") + ".");
        }
        this.runner.release(session).ifPresent(requestId -> this.draining.put(
            session.actorId, new Drain(requestId, session.pendingFamily, currentTick + VillagerFarmSessionRunner.STAGE_TIMEOUT_TICKS)
        ));
        session.unreachable.forEach(cell -> this.unreachableUntilTick.put(cell, currentTick + UNREACHABLE_COOLDOWN_TICKS));
        this.sessions.remove(session.actorId);
        this.nextEligibleTick.put(session.actorId, currentTick + SESSION_COOLDOWN_TICKS);
    }

    /** Lets a farmer go once Core's pickup or transfer for its ended session has ended. */
    private void drain(final long currentTick) {
        this.draining.entrySet().removeIf(entry -> {
            final Drain drain = entry.getValue();
            if (this.runner.pendingOutcome(drain.requestId(), drain.family()).isEmpty() && currentTick < drain.untilTick()) {
                return false;
            }
            this.workOutcomes.forget(drain.requestId());
            return true;
        });
    }

    /** A pickup or transfer Core still walks a farmer for after its session ended. */
    private record Drain(java.util.UUID requestId, VillagerFarmSession.PendingFamily family, long untilTick) {
    }

    private static List<VillagerFarmCell> cells(
        final Map<VillagerFarmCell, VillagerFarmPlotSurvey.FieldState> states,
        final java.util.function.Predicate<VillagerFarmPlotSurvey.FieldState> wanted
    ) {
        return states.entrySet().stream()
            .filter(entry -> wanted.test(entry.getValue()))
            .map(Map.Entry::getKey)
            .toList();
    }

    private static boolean inReach(final VillagerFarmCell spot, final VillagerFarmCell cell) {
        return Math.abs(cell.y() - spot.y()) <= 1 && spot.horizontalDistance(cell) <= WORK_REACH_BLOCKS;
    }

    /**
     * One pass's outcome.
     *
     * @param activeSessions work sessions in progress after the pass
     * @param started sessions started this pass
     * @param completed sessions that finished their work this pass
     */
    public record FarmSummary(int activeSessions, int started, int completed) {
        /** @return whether anything changed this pass */
        public boolean changed() {
            return this.started > 0 || this.completed > 0;
        }
    }
}
