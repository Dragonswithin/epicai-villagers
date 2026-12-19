package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.core.api.world.WorldSurveyService;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.farm.VillagerFarmLayout;
import ai.epic.villagers.farm.VillagerFarmPlotStore;
import ai.epic.villagers.farm.VillagerFarmSites;
import ai.epic.villagers.plan.VillagerPlanBlocks;
import ai.epic.villagers.subject.VillagerOwnership;
import ai.epic.villagers.wall.VillagerWallPlan;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Retains overdue native steps until cancellation or terminal evidence is available.
 * Adopts completed plot receipts before the host’s pen handover opportunity or its next plot decision.
 * Has each village's crop farmer, or in a village with none its stand-in farmer
 * ({@code VillagerFarmWorkCoordinator#farms}; the maintainer's stand-in rule of 2026-10-28, applied here
 * 2026-11-12 so that a village with no farmer and no field still gets one), lay out and build a farm plot for every crop it carries seed for
 * and no field of its village grows, and a row of berry bushes once it carries sweet berries (the maintainer,
 * 2026-10-28: berries are seeds too) (copy the vanilla village farms, matched to the
 * village type and mixed in size, outside the wall, the site cleared and levelled; everything it
 * takes is a need the farmer asks others for or fetches itself).
 *
 * <p>Choosing, which {@link VillagerFarmPlotSiting} does for a village with no plot left to build, adding what it
 * lays out to this owner's plots: a village's next plot ({@link VillagerFarmLayout#size} by its number, at most
 * {@link #MAX_PLOTS}) is sited on the ring outside its wall ({@link VillagerFarmSites}) from Core's
 * ground read of the candidates' columns (live or saved, nothing loaded), and kept in
 * {@link VillagerFarmPlotStore} with its crop. Before that read, a crop plot is laid at water when the village's
 * ring holds a place for one (the next plot at water, 9 by 9, sunk one block at most, built plots
 * not moved). The place is taken from a whole read of the ring only, since a part of it gives a different place by
 * what happens to be loaded (live 2026-11-12): every {@link VillagerFarmWaterPlaces#READ_TICKS} a village with room for a plot and no
 * answer yet reads the loaded columns of its ring ({@link VillagerFarmWaterPlaces}, reached by {@link #waterPlaces}) into what it has read so far, as does an
 * operator's {@link VillagerFarmWaterPlaces#places}, and once every
 * column has been read notes the least levelling of {@link VillagerFarmSites#readAtWater} whose water is a still
 * source, or that there is none ({@link VillagerFarmWaterPlaces#readOnWhenDue}, kept in {@link VillagerFarmPlotStore}). A plot due before
 * that waits for it up to {@link VillagerFarmPlotSiting#WATER_WAIT_DAYS} day of the world's time and is then an ordinary plot, so a
 * village does not lose its water place because nobody stood near when the plot fell due (Minds, 2026-11-12). A
 * place is judged again where its chunks are loaded, when the plot is laid out and when a farmer first comes to a
 * plot nothing is built of yet; one that no longer holds is dropped. A plot at water needs no bucket. Building: its cells ({@link VillagerFarmLayout#cells})
 * are worked in order by a free farmer of the village, each cell's next step chosen by
 * {@link VillagerFarmPlotSteps} (clear above, fill below, then frame block, poured water or tilled
 * dirt; a water bucket since Core API 2.101, an empty one filled from the channel or nearby water
 * first, or from water up to {@link VillagerFarWater#REACH_BLOCKS} blocks off that the farmer carries back, being
 * walked to that water first when its ground is not loaded). Each step is a world action with Core's approach; a cell in an unloaded chunk is walked
 * to first, and one still unloaded once there waits; a walk still running after
 * {@link #WALK_TIMEOUT_TICKS} is cancelled. Its item (dirt, the frame block, a water bucket
 * or bucket, a hoe; a shovel is held for digging when carried) is a {@code NEED} wish ({@link #wishes}) while it is missing, which the
 * storehouse, neighbours and crafters fill, and which stays {@link #NEED_KEPT_TICKS} past a job that sleep or another
 * owner ended, so a crafter's order for it holds; and a plot whose step lacked an item is not walked to again
 * while its ground is unloaded and its farmer still lacks that item: it waits where the farmer is, the wish standing. A plot whose every cell is done is built: its farmland
 * goes to {@link VillagerFarmWorkCoordinator#adopt}, which plants it with the plot's crop; a berry
 * row is planted as it is built and picked by {@link VillagerPlantGathering}. A step
 * refused or failed, or a cell waiting {@link #WAIT_TICKS} for its item, leaves the cell for
 * {@link #SKIP_TICKS}; one refused while Core has paused actions for server pressure, or while
 * another owner or a temporary obstruction prevents admission, only rests the plot for {@link #PAUSE_REST_TICKS}. A plot whose
 * farmer waited out {@link #WAIT_TICKS} for water is farmed dry (and, built, is watered after all once a farmer
 * carries a bucket it can fill: {@link VillagerDryPlotWatering} says when, and then only the plot's channel cells
 * are worked, so its crops stand), its channel tilled as soil (the wait
 * is counted in server ticks Villagers ran and kept with the dry mark by {@link VillagerFarmPlotWaits},
 * so a restart or a park neither starts it over nor asks a dry plot for water again); one
 * waiting out another item steps aside for {@link #STALL_TICKS}, so the village lays out and builds
 * its next plot meanwhile. A plot that stepped aside for its frame block is framed instead with a plain block the
 * village holds a whole frame's worth of. Its stored corner owns that change even when the scheduler selects a different plot
 * ({@link VillagerFarmLayout#FALLBACK_FRAMES}; "Another plain block"), kept in
 * {@link VillagerFarmPlotStore} and as built, with no later swap ({@link VillagerPlotFrames} owns each plot's frame); with none of those either, the village starts no plot
 * job until it holds one, in a chest or a pocket ({@link #frameWait}): its farmers stay home rather than wait at a plot
 * nobody can frame (Minds, 2026-11-13: Sandwall's farmer sat at a plot waiting on sandstone, out of the hoe's reach). A village keeps laying out plots, up to {@link #MAX_PLOTS}, while it has
 * fewer than {@link #FIELD_CELLS_PER_RESIDENT} field cells a resident. A farmer is given the next step
 * only while no other owner drives it; the host may {@link #preempt} a job whose farmer a
 * conversation hold takes, which cancels its walk or world action (every plot step is cancellable)
 * and keeps the plot's progress. Each plot chosen, step, cut and plot built is logged. Server-thread
 * only.</p>
 *
 * <p>A built plot is not read again, so a frame block of one that a creeper blast or an Enderman removes is told to
 * this owner ({@link #framesDamaged}; "All the village built": "plot frames"): the plot is then
 * worked like one whose channel is watered after all, but its frame cells only, by any farmer, with the plot's own
 * frame block, its crops standing, until every frame cell is set again, and only while the village has no plot still
 * to build or water. Which plots are being framed again is kept
 * in {@link VillagerFarmPlotStore}, so neither a park nor a restart forgets one.</p>
 */
public final class VillagerFarmBuilding {
    private boolean recordsReadable;
    boolean recordsReadable(){return this.recordsReadable;}
    static final long CHECK_PERIOD_TICKS = 40L;
    static final long STEP_TIMEOUT_TICKS = 6_000L;
    /** How long a walk to the work may run before it is cancelled and the work tried again. */
    static final long WALK_TIMEOUT_TICKS = 2_400L;
    static final long WAIT_TICKS = 12_000L;
    /**
     * How long a farmer's need for a plot's item stays on its wishlist after its job went (sleep, field work, another
     * owner): a crafter's order for it is dropped the moment the wish is gone (live 2026-11-12 in Hollowmead: a bucket
     * ordered for a farmer and the ingots ordered for that, both dropped ten seconds later).
     */
    static final long NEED_KEPT_TICKS = 6_000L;
    static final long SKIP_TICKS = 2_400L;
    static final long RETRY_TICKS = 1_200L;
    /** How long a plot whose farmer waited out {@link #WAIT_TICKS} for an item steps aside for the next. */
    static final long STALL_TICKS = 12_000L;
    /** How long a village's plot rests after Core paused its actions for server pressure. */
    static final long PAUSE_REST_TICKS = 200L;
    /** How long a plot rests after its farmer's walk to it did not arrive. */
    static final long WALK_FAILED_REST_TICKS = 1_200L;
    static final int MAX_PLOTS = 8;
    /** Field cells a village keeps per resident before it stops laying out more plots. */
    static final int FIELD_CELLS_PER_RESIDENT = 16;
    static final int BATCH_ITEMS = 16;
    static final ItemKey BUCKET = new ItemKey("minecraft:bucket");
    static final ItemKey WATER_BUCKET = new ItemKey("minecraft:water_bucket");
    static final List<ItemKey> HOES = keys("wooden_hoe", "stone_hoe", "copper_hoe",
        "iron_hoe", "golden_hoe", "diamond_hoe", "netherite_hoe");
    static final List<ItemKey> SHOVELS = VillagerRepairs.SHOVELS;
    static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(10);
    static final String PURPOSE = "villagers_farm_plot";
    /** Where a walk to water may end: a place to stand within three blocks of the water, a block above or below it. */
    static final ai.epic.core.api.navigation.ArrivalEnvelope WATERSIDE = new ai.epic.core.api.navigation.ArrivalEnvelope(3.0D, 2.0D, true);

    private final NavigationService navigation;
    private final VillagerNavigationOutcomes walks;
    private final WorldActionService worldActions;
    private final InventoryService inventory;
    private final VillagerWorkOutcomes outcomes;
    private final VillagerFarmPlotSteps.Cells cells;
    private final VillagerFarmPlotSteps steps;
    private final VillagerFarmWorkCoordinator farms;
    private final VillagerFarmPlotStore store;
    private final Function<VillagerResidentCapture.Village, String> biomes;
    private final Consumer<ActorId> release;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final Map<String, List<VillagerFarmPlotStore.Plot>> plots = new LinkedHashMap<>();
    private final Map<String, Long> skipUntil = new HashMap<>();
    private final Map<String, Long> restUntil = new HashMap<>();
    private final Map<String, ActorId> plotFarmers = new HashMap<>();
    private final Map<String, VillagerFarmSites.Site> workingSite = new HashMap<>();
    private final Map<String, Long> stalledUntil = new HashMap<>();
    /** How long each plot has waited for its item, and which plots are farmed dry; stored. */
    private final VillagerFarmPlotWaits waits;
    private final Map<String, Job> jobs = new HashMap<>();
    /** Chooses where and of what crop a village's next plot is laid out, and lays it out. */
    private final VillagerFarmPlotSiting siting;
    private final Set<String> adopted = new java.util.HashSet<>();
    /** Where each village's next plot could lie at water, and the ring read that finds it. */
    private final VillagerFarmWaterPlaces water;
    private long nextCheckTick = Long.MIN_VALUE;
    /** When a built plot farmed dry is watered after all. */
    private final VillagerDryPlotWatering watering;
    private final VillagerFarWater farWater;
    /** What each plot last lacked for its next step, by plot key, until its farmer carries it; memory only. */
    private final Map<String, List<ItemKey>> unmetNeeds = new HashMap<>();
    /** Each farmer's last need for a plot's item, kept {@link #NEED_KEPT_TICKS} past its job. */
    private final Map<ActorId, KeptNeed> keptNeeds = new HashMap<>();
    private long nowTick;
    /** Each plot's frame block, a plain one given instead included, and the villages waiting on one. */
    private final VillagerPlotFrames frames;
    /** Built plots whose channel is being dug and poured now, by plot key; memory only, the world says it again. */
    private final Set<String> rewatering = new java.util.HashSet<>();
    /** Built plots a mob took a frame block of, by plot key, until every frame cell is set again; stored. */
    private final Set<String> reframing = new java.util.HashSet<>();

    /**
     * Creates the owner and reads the stored plots.
     *
     * @param survey Core's world survey, for ground reads of candidate sites
     * @param navigation Core navigation, for the walk to a far plot
     * @param walks walk ends learned from Core events
     * @param worldActions Core world actions, for each step
     * @param inventory Core inventory, for what farmers carry and hold
     * @param outcomes world-action ends learned from Core events
     * @param cells live block reads
     * @param walls a village's wall plan, whose radius the plots stand outside
     * @param farms the farm coordinator, which plants built plots
     * @param store the plot file
     * @param biomes the namespaced biome key at a village's center
     * @param release ends a farmer's patrol or feature visit before a step walks it
     * @param clock wall clock for authorization expiry
     * @param logger plugin logger
     */
    public VillagerFarmBuilding(
        final WorldSurveyService survey,
        final NavigationService navigation,
        final VillagerNavigationOutcomes walks,
        final WorldActionService worldActions,
        final InventoryService inventory,
        final VillagerWorkOutcomes outcomes,
        final VillagerFarmPlotSteps.Cells cells,
        final Function<String, Optional<VillagerWallPlan>> walls,
        final VillagerFarmWorkCoordinator farms,
        final VillagerFarmPlotStore store,
        final Function<VillagerResidentCapture.Village, String> biomes,
        final Consumer<ActorId> release,
        final Supplier<Instant> clock,
        final Logger logger
    ) {
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.walks = Objects.requireNonNull(walks, "walks");
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.cells = Objects.requireNonNull(cells, "cells");
        this.farWater = new VillagerFarWater(cells, logger);
        this.steps = new VillagerFarmPlotSteps(cells, this.farWater);
        this.watering = new VillagerDryPlotWatering(cells, this.steps, this::carried, logger);
        this.farms = Objects.requireNonNull(farms, "farms");
        this.store = Objects.requireNonNull(store, "store");
        this.biomes = Objects.requireNonNull(biomes, "biomes");
        this.frames = new VillagerPlotFrames(store, biomes, this::carried, logger);
        this.release = Objects.requireNonNull(release, "release");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
        try {
            store.load().forEach((key, list) -> this.plots.put(key, new ArrayList<>(list)));
            this.recordsReadable=true;
        } catch (IOException failure) {
            logger.warning("Farm plots not kept (" + failure.getMessage() + "); villages lay out their plots again.");
        }
        try {
            final Set<String> built = new java.util.HashSet<>();
            this.plots.forEach((key, list) -> list.stream().filter(VillagerFarmPlotStore.Plot::built)
                .forEach(plot -> built.add(siteKey(key, plot.site()))));
            store.loadReframes().stream().filter(built::contains).forEach(this.reframing::add);
        } catch (IOException failure) {
            logger.warning("Farm plots to frame again could not be read (" + failure.getMessage()
                + "); a frame a mob took before this start is not set again.");
        }
        Objects.requireNonNull(survey, "survey");
        Objects.requireNonNull(walls, "walls");
        this.water = new VillagerFarmWaterPlaces(cells, walls, store, key -> this.plots.getOrDefault(key, List.of()), logger);
        this.siting = new VillagerFarmPlotSiting(survey, farms, this.water, new VillagerFarmPlotSiting.Plots() {
            @Override
            public List<VillagerFarmPlotStore.Plot> of(final String key) {
                return VillagerFarmBuilding.this.plots.getOrDefault(key, List.of());
            }

            @Override
            public void lay(final String key, final VillagerFarmPlotStore.Plot plot) {
                VillagerFarmBuilding.this.plots.computeIfAbsent(key, ignored -> new ArrayList<>()).add(plot);
                VillagerFarmBuilding.this.save(key);
            }
        }, this::carried, logger);
        // A wait is kept only for a plot still to be built (its key, or its village's while none is being worked).
        final Set<String> unbuilt = new java.util.HashSet<>(this.plots.keySet());
        this.plots.forEach((key, list) -> list.stream().filter(plot -> !plot.built())
            .forEach(plot -> unbuilt.add(siteKey(key, plot.site()))));
        this.waits = new VillagerFarmPlotWaits(store, unbuilt, logger);
    }

    /**
     * Ends finished steps and, once a check is due, sites and builds each village's plots.
     *
     * @param currentTick server tick
     * @param capture the capture every coordinator reads
     * @param alarmed villages whose alarm is up
     * @param holders residents other owners drive now, by owner
     */
    public void tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Map<String, Set<ActorId>> holders
    ) {
        final Set<ActorId> busy = new java.util.HashSet<>();
        holders.values().forEach(busy::addAll);
        if (!capture.complete()) {
            return;
        }
        this.farWater.tick(currentTick);
        this.nowTick = currentTick;
        this.keptNeeds.values().removeIf(kept -> kept.untilTick() <= currentTick);
        this.settleSteps(currentTick);
        this.skipUntil.values().removeIf(until -> until <= currentTick);
        if (currentTick < this.nextCheckTick) {
            return;
        }
        this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        this.siting.advance(currentTick);
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final String key = village.key();
            if (this.adopted.add(key)) {
                this.plots.getOrDefault(key, List.of()).stream().filter(VillagerFarmPlotStore.Plot::built)
                    .forEach(plot -> this.adopt(key, village.world().getUID(), plot));
            }
            this.water.readOnWhenDue(village, currentTick);
            if (alarmed.contains(key) || this.jobs.containsKey(key) && this.jobs.get(key).pending != null
                || currentTick < this.restUntil.getOrDefault(key, Long.MIN_VALUE)) {
                continue;
            }
            final List<VillagerResidentView> farmers = capture.residents().stream()
                .filter(view -> view.villageKey().equals(key) && VillagerFarmWorkCoordinator.farms(view, capture))
                .toList();
            // A plot stalled for an item nobody brings steps aside, so the next can be laid out and built.
            this.stalledUntil.values().removeIf(until -> until <= currentTick);
            // Nobody is sent to a plot far above or below the village once one near its height is built.
            final List<VillagerFarmPlotStore.Plot> worked = this.worked(key, village);
            this.strikeFarUnbuilt(key, village, worked);
            this.watering.due(key, village, worked, farmers, site -> siteKey(key, site), currentTick)
                .ifPresent(plot -> this.rewatering.add(siteKey(key, plot.site())));
            final Optional<VillagerFarmPlotStore.Plot> unbuilt = worked.stream()
                .filter(plot -> (!plot.built() || this.rewatering.contains(siteKey(key, plot.site())))
                    && !this.stalledUntil.containsKey(siteKey(key, plot.site()))).findFirst()
                // A built plot to frame again comes after every plot still to build or water: food first, as repairs
                // already pass over a farmer whose village has a plot to build (VillagerRepairs#farmersFirst).
                .or(() -> worked.stream().filter(plot -> plot.built() && this.reframing.contains(siteKey(key, plot.site()))
                    && !this.stalledUntil.containsKey(siteKey(key, plot.site()))).findFirst());
            if (unbuilt.isEmpty()) {
                this.fieldWorkSince.remove(key);
                this.plotTurn.remove(key);
            }
            if (this.frames.waitsOn(key, village, capture, this.plots.getOrDefault(key, List.of()))) {
                this.fieldWorkSince.remove(key);
                this.plotTurn.remove(key);
                // No plot job while its frame block is held nowhere and nobody brought it: the farmer stays home, where a
                // hoe can reach it (Minds, 2026-11-13: Alina sat at Sandwall's plot 135 blocks from the hoe, waiting on sandstone).
                continue;
            }
            if (unbuilt.isPresent()) {
                final var plot = unbuilt.orElseThrow();
                // A frame is set again by any farmer; only a channel's pouring asks for one that can water.
                final List<VillagerResidentView> candidates = plot.built() && !this.reframing.contains(siteKey(key, plot.site()))
                    ? farmers.stream().filter(view -> this.watering.canWater(view, plot.site())).toList()
                    : farmers;
                final Optional<VillagerResidentView> free = candidates.stream()
                    .filter(view -> view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty() && view.position() != null)
                    .filter(view -> !busy.contains(view.actorId()))
                    .findFirst();
                // A plot that field work has kept waiting PLOT_TURN_TICKS gets its turn: field work lets its farmers go at
                // their step's end (Minds, as director, 2026-11-15, from the one-day watch: no plot was built anywhere).
                final List<VillagerResidentView> atFieldWork = candidates.stream()
                    .filter(view -> view.phase() == VillagerDailyPhase.ACTIVE && holders.getOrDefault("field work", Set.of()).contains(view.actorId()))
                    .toList();
                if (free.isEmpty() && !atFieldWork.isEmpty()) {
                    final long since = this.fieldWorkSince.computeIfAbsent(key, ignored -> currentTick);
                    if (currentTick - since >= PLOT_TURN_TICKS && this.plotTurn.put(key, atFieldWork.stream().map(VillagerResidentView::actorId)
                        .collect(java.util.stream.Collectors.toUnmodifiableSet())) == null) {
                        this.logger.info("Village " + key + "'s farm plot has waited " + PLOT_TURN_TICKS / 20L + " s on field work: "
                            + atFieldWork.stream().map(view -> view.resident().identityName()).toList() + " builds it after the step under way.");
                    }
                } else if (candidates.stream().noneMatch(view -> view.phase() == VillagerDailyPhase.ACTIVE)) {
                    this.fieldWorkSince.remove(key);
                    this.plotTurn.remove(key);
                }
                if (free.isPresent()) {
                    this.fieldWorkSince.remove(key);
                    this.plotTurn.remove(key);
                    this.work(key, village, plot, free.orElseThrow(), currentTick);
                } else if (this.siting.past(key, currentTick)) {
                    this.siting.putOff(key, currentTick + RETRY_TICKS);
                    this.logger.info("Village " + key + "'s farm plot waits for a farmer: " + farmers.stream()
                        .map(view -> view.resident().identityName() + " " + view.phase() + (view.onDuty() ? " on duty" : "")
                            + holders.entrySet().stream().filter(entry -> entry.getValue().contains(view.actorId()))
                                .map(entry -> " driven by " + entry.getKey()).findFirst().orElse(""))
                        .toList() + ".");
                }
            } else if (this.siting.due(key, currentTick)) {
                final int residents = (int) capture.residents().stream().filter(view -> view.villageKey().equals(key)).count();
                this.siting.siteNext(key, village, farmers, residents, currentTick);
            }
        }
    }

    /**
     * Reports a farmer's needs for its plot's items.
     *
     * @param actorId a resident
     * @return what its current step needs
     */
    public List<VillagerWish> wishes(final ActorId actorId) {
        final List<VillagerWish> building = this.jobs.values().stream()
            .filter(job -> job.farmer.equals(actorId) && job.pending == null && !job.needed.isEmpty())
            .map(job -> new VillagerWish(VillagerWishKind.NEED,
                HOES.equals(job.needed) ? VillagerWishPurpose.TOOL : VillagerWishPurpose.BUILDING, job.needed, job.amount, 0,
                "a farmer needs " + job.needed.getFirst().value() + " for a farm plot"))
            .toList();
        if (!building.isEmpty()) {
            // With what the plot's later steps lack, so one round at the chests fetches all of it.
            return java.util.stream.Stream.concat(building.stream(), this.ahead(actorId).stream()
                .filter(wish -> building.stream().noneMatch(now -> now.accepted().equals(wish.accepted())))).toList();
        }
        if (!this.ahead(actorId).isEmpty()) {
            return this.ahead(actorId);
        }
        final KeptNeed kept = this.keptNeeds.get(actorId);
        if (kept != null && kept.untilTick() > this.nowTick) {
            // Its job went for now; the need stays so the order a crafter took for it is not dropped.
            return List.of(new VillagerWish(VillagerWishKind.NEED,
                HOES.equals(kept.needed()) ? VillagerWishPurpose.TOOL : VillagerWishPurpose.BUILDING, kept.needed(), kept.amount(), 0,
                "a farmer needs " + kept.needed().getFirst().value() + " for a farm plot"));
        }
        // A bucket for a plot farmed dry, unless the plot being built already asks for one.
        return this.watering.wishes(actorId);
    }

    /**
     * @param villageKey village cluster key
     * @return whether its last whole ring read offered no buildable plot near its height ({@code VillagerGardens})
     */
    public boolean nothingNearHome(final String villageKey) {
        return this.siting.nothingNearHome(villageKey);
    }

    /** @return a village's wall radius, or its defended radius with no wall planned */
    public double reach(final VillagerResidentCapture.Village village) {
        return this.water.wallRadius(village);
    }

    /** What a farmer's plot will need at later steps and it does not carry, as read when it last worked on it. */
    private List<VillagerWish> ahead(final ActorId actorId) {
        return this.jobs.values().stream().filter(job -> job.farmer.equals(actorId)).findFirst().map(job -> job.ahead).orElse(List.of());
    }

    /**
     * @param villageKey village cluster key
     * @return the level of the plot a farmer of that village is building now, empty with none
     */
    public java.util.OptionalInt workingLevel(final String villageKey) {
        final VillagerFarmSites.Site site = this.jobs.containsKey(villageKey) ? this.workingSite.get(villageKey) : null;
        return site == null ? java.util.OptionalInt.empty() : java.util.OptionalInt.of(site.level());
    }

    /**
     * @param mayHold whether a village's chests may hold an item: false only where they were all read and hold none of its
     *     kind, so that a plot waits on its frame block only where the village surely has none
     */
    public void frameStock(final java.util.function.BiPredicate<VillagerResidentCapture.Village, ItemKey> mayHold) {
        this.frames.frameStock(mayHold);
    }

    /**
     * @param held how many of exactly that item a village's read chests hold, so that a plot waits on its frame block only
     *     where the village holds none of it, and is framed with a plain block only where it holds a whole frame's worth
     *     ({@link VillagerPlotFrames#frameCounts})
     */
    public void frameCounts(final java.util.function.ToIntBiFunction<VillagerResidentCapture.Village, ItemKey> held) {
        this.frames.frameCounts(held);
    }

    /** Explicit operator fixture; exact live input and production chooser, no job or world mutation. */
    List<String> cropProof(final VillagerResidentCapture.Village village, final long tick) {
        if (!village.world().isChunkLoaded(village.center().getBlockX()>>4,village.center().getBlockZ()>>4)) {
            return List.of("Farm crop fixture blocked: village mean chunk unloaded; no biome read or chunk load.");
        }
        final var contexts=this.plots.getOrDefault(village.key(),List.of()).stream()
            .sorted(java.util.Comparator.comparing(VillagerFarmPlotStore.Plot::built)).limit(4)
            .map(plot->new VillagerFarmCropProof.Context(plot,this.frames.frameOf(village.key(),village,plot.site()),
                this.frames.alsoFrame(village.key(),village,plot.site()),this.waits.dry(siteKey(village.key(),plot.site())))).toList();
        return new VillagerFarmCropProof(this.cells,(world,context,cell)->this.steps.next(world,context.plot().site().level(),cell,
            context.frame(),context.alsoFrame(),context.plot().site(),context.dry())).inspect(village.world(),contexts,tick);
    }

    /**
     * Says, for the operator's plan, what each unbuilt plot of a village still lacks to be placed: dirt for its soil and
     * the ground under its cells, and its frame block, counted from each cell's next step as its blocks stand now (Minds'
     * scout, 2026-11-14: nothing said how much dirt Sandwall's plots on sand would take).
     *
     * @param village the village
     * @return a line a plot, empty with none unbuilt
     */
    public List<String> plotsLack(final VillagerResidentCapture.Village village) {
        final String key = village.key();
        final List<String> lines = new ArrayList<>();
        for (VillagerFarmPlotStore.Plot plot : this.plots.getOrDefault(key, List.of())) {
            if (plot.built()) {
                continue;
            }
            final VillagerFarmSites.Site site = plot.site();
            final String frame = this.frames.frameOf(key, village, site);
            final Set<String> alsoFrame = this.frames.alsoFrame(key, village, site);
            final Map<String, Integer> lacking = new java.util.TreeMap<>();
            int unloaded = 0;
            for (VillagerFarmLayout.Cell cell : VillagerFarmLayout.cells(site.minX(), site.minZ(), site.size())) {
                if (this.cells.blockData(village.world(), cell.x(), site.level(), cell.z()).isEmpty()) {
                    unloaded++;
                    continue;
                }
                final Optional<VillagerFarmPlotSteps.Step> step = this.steps.next(village.world(), site.level(), cell, frame, alsoFrame, site,
                    this.waits.dry(siteKey(key, site)));
                if (step.isEmpty()) {
                    continue;
                }
                if (step.orElseThrow().kind() == VillagerFarmPlotSteps.StepKind.PLACE) {
                    lacking.merge(step.orElseThrow().item().value(), 1, Integer::sum);
                } else if (step.orElseThrow().kind() == VillagerFarmPlotSteps.StepKind.DIG
                    && (cell.role() == VillagerFarmLayout.Role.SOIL || cell.role() == VillagerFarmLayout.Role.BUSH)) {
                    lacking.merge("minecraft:dirt", 1, Integer::sum);
                } else if (step.orElseThrow().kind() == VillagerFarmPlotSteps.StepKind.DIG && cell.role() == VillagerFarmLayout.Role.FRAME) {
                    lacking.merge(frame, 1, Integer::sum);
                }
            }
            lines.add("  unbuilt " + plot.crop() + " plot at " + site.minX() + "," + site.level() + "," + site.minZ() + " framed with " + frame
                + ": still to place, at least " + lacking + (unloaded > 0 ? "; " + unloaded + " cells not loaded" : "")
                + " (one step a cell read now; a cell's ground and its own block may each want one)");
        }
        return lines;
    }

    /**
     * @param villageKey village cluster key
     * @return the operator's line when the village's plot jobs wait on a frame block it holds nowhere, empty otherwise
     */
    public Optional<String> frameWait(final String villageKey) {
        return this.frames.frameWait(villageKey);
    }

    /** @param means whether a village's chests hold a bucket or the iron for one ({@link VillagerDryPlotWatering#means}) */
    public void bucketMeans(final java.util.function.Predicate<VillagerResidentCapture.Village> means) {
        this.watering.means(means);
    }

    /** Tests a single cell against current recorded frames, including plots still being built. */
    boolean frameAt(java.util.function.Predicate<String> inWorld, int x, int y, int z) {
        for (var entry : this.plots.entrySet()) {
            for (var plot : entry.getValue()) {
                final var site = plot.site();
                if (site.level() == y && VillagerFarmLayout.isFrame(site.size(), x - site.minX(), z - site.minZ())
                    && inWorld.test(entry.getKey())) return true;
            }
        }
        return false;
    }

    /**
     * The frame cells of every plot of a village in a world that lie in a box, built or not: a way out never breaks one
     * ({@link VillagerOwnBlocks}).
     *
     * @param inWorld whether a village, by its key, lies in the world asked about
     * @return each frame cell at its plot's level in the box, as x, y and z
     */
    List<int[]> frameCells(final java.util.function.Predicate<String> inWorld, final int minX, final int minY, final int minZ,
        final int maxX, final int maxY, final int maxZ) {
        final List<int[]> found = new ArrayList<>();
        for (Map.Entry<String, List<VillagerFarmPlotStore.Plot>> entry : this.plots.entrySet()) {
            if (!inWorld.test(entry.getKey())) {
                continue;
            }
            for (VillagerFarmPlotStore.Plot plot : entry.getValue()) {
                final VillagerFarmSites.Site site = plot.site();
                if (site.level() < minY || site.level() > maxY || site.minX() > maxX || site.minX() + site.size().width() <= minX
                    || site.minZ() > maxZ || site.minZ() + site.size().depth() <= minZ) {
                    continue;
                }
                for (VillagerFarmLayout.Cell cell : VillagerFarmLayout.cells(site.minX(), site.minZ(), site.size())) {
                    if (cell.role() == VillagerFarmLayout.Role.FRAME && cell.x() >= minX && cell.x() <= maxX && cell.z() >= minZ
                        && cell.z() <= maxZ) {
                        found.add(new int[] {cell.x(), site.level(), cell.z()});
                    }
                }
            }
        }
        return found;
    }

    /**
     * Lists bush cells of recorded rows for gathering. The gatherer checks ripeness, including on unfinished rows.
     *
     * @param villageKey village cluster key
     * @return the cells a bush stands in
     */
    public List<VillagerPlantGathering.Spot> berryRows(final String villageKey) {
        return this.berryRows(villageKey, false);
    }

    /** Selects bush positions on completed rows in the captured world, respecting existing farm and gathering refusals. */
    List<VillagerUnattendedGrowth.Cell> growableBerryRows(final VillagerResidentCapture.Village village) {
        final UUID world = village.world().getUID();
        return this.berryRows(village.key(), true).stream()
            .filter(spot -> this.farms.villageMayGrow(village.key(), new VillagerFarmCell(world, spot.x(), spot.y() - 1, spot.z())))
            .map(spot -> new VillagerUnattendedGrowth.Cell(world, spot.x(), spot.y(), spot.z())).toList();
    }

    private List<VillagerPlantGathering.Spot> berryRows(final String village, final boolean completedOnly) {
        return this.plots.getOrDefault(village, List.of()).stream()
            .filter(plot -> plot.site().size() == VillagerFarmLayout.Size.ROW && plot.crop().equals(VillagerFarmPlotSteps.BUSH))
            .filter(plot -> !completedOnly || plot.built())
            .flatMap(plot -> VillagerFarmLayout.cells(plot.site().minX(), plot.site().minZ(), plot.site().size()).stream()
                .map(cell -> new VillagerPlantGathering.Spot(cell.x(), plot.site().level() + 1, cell.z(), VillagerFarmPlotSteps.BUSH)))
            .toList();
    }

    /**
     * Lists what a farmer holds for the plot it builds, from its first step until the plot is built,
     * so it is not handed away mid-build: the frame blocks, dirt, berries and buckets.
     *
     * @param actorId a resident
     * @return the items, empty when it builds no plot
     */
    public Set<ItemKey> reserved(final ActorId actorId) {
        if (!this.plotFarmers.containsValue(actorId)) {
            return Set.of();
        }
        final Set<ItemKey> held = new java.util.HashSet<>(Set.of(VillagerFarmPlotSteps.DIRT, VillagerFarmPlotSteps.BERRIES,
            BUCKET, WATER_BUCKET, new ItemKey("minecraft:sandstone")));
        java.util.stream.Stream.of("oak", "spruce", "acacia").forEach(wood -> held.add(new ItemKey("minecraft:" + wood + "_log")));
        return Set.copyOf(held);
    }

    /**
     * The crop farmers a plot is waiting on: those of a village that has a plot laid out, not yet
     * built and not stepped aside, so the host keeps berry picking from taking them every pass
     * (live 2026-11-11 on the test server: a plot "waits for a farmer: [Walter ACTIVE driven by berries]" for
     * minutes, thirteen bushes picked meanwhile, in a village with no farmland).
     *
     * @param capture the latest capture
     * @return those farmers
     */
    public Set<ActorId> plotFarmers(final VillagerResidentCapture capture) {
        final Set<ActorId> wanted = new java.util.HashSet<>();
        for (VillagerResidentView view : capture.residents()) {
            // A village waiting on a frame block it holds nowhere starts no plot job: its farmers are free for other work.
            if (VillagerFarmWorkCoordinator.farms(view, capture) && !this.frames.waiting(view.villageKey())
                && this.plots.getOrDefault(view.villageKey(), List.of()).stream()
                    .anyMatch(plot -> !plot.built() && !this.stalledUntil.containsKey(siteKey(view.villageKey(), plot.site())))) {
                wanted.add(view.actorId());
            }
        }
        return Set.copyOf(wanted);
    }

    /**
     * The residents that have begun a plot still waiting to be built ({@link #plotFarmers} that did its first
     * step), so the host does not call a starving one home from it.
     *
     * @param capture the latest capture
     * @return those residents
     */
    public Set<ActorId> plotBuilders(final VillagerResidentCapture capture) {
        final Set<ActorId> builders = new java.util.HashSet<>(this.plotFarmers(capture));
        builders.retainAll(this.plotFarmers.values());
        return Set.copyOf(builders);
    }

    /**
     * Lists the ground a village's farm plots take, laid out or built, for owners that must keep off it.
     *
     * @param villageKey village cluster key
     * @return each plot as {@code minX, minZ, maxX, maxZ}
     */
    public List<int[]> plotBoxes(final String villageKey) {
        return this.plots.getOrDefault(villageKey, List.of()).stream()
            .map(plot -> new int[] {plot.site().minX(), plot.site().minZ(), plot.site().minX() + plot.site().size().width() - 1,
                plot.site().minZ() + plot.site().size().depth() - 1})
            .toList();
    }

    /** @return the owner of each village's place for a plot at water, which the host gives its ground reader and asks for an operator's lines */
    public VillagerFarmWaterPlaces waterPlaces() {
        return this.water;
    }

    /** How long a plot waits on field work before field work lets the farmer go to it: two minutes. */
    static final long PLOT_TURN_TICKS = 2_400L;
    /** First field-work wait in the current active period, retained across other owners until a farmer is free. */
    private final Map<String, Long> fieldWorkSince = new HashMap<>();
    /** The farmers each village's plot has its turn of, which field work lets go at their step's end. */
    private final Map<String, Set<ActorId>> plotTurn = new HashMap<>();

    /** @return farmers whose village's plot has its turn of them, whom field work lets go and takes no more ({@link #PLOT_TURN_TICKS}) */
    public Set<ActorId> plotTurn() {
        return this.plotTurn.values().stream().flatMap(Set::stream).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /** Reserves granted plot workers from new trades while urgent food needs stay eligible. */
    Set<ActorId> plotTurnHeldFromTrade(final Set<ActorId> starving, final Set<ActorId> atHungerEdge) {
        return this.plotTurn().stream()
            .filter(actor -> !starving.contains(actor) && !atHungerEdge.contains(actor))
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /** Identifies an on-site builder between steps, using the captured feet and the current plot job. */
    boolean buildingOnSite(final VillagerResidentView resident) {
        final String key = resident.villageKey();
        final var job = this.jobs.get(key);
        final var site = this.workingSite.get(key);
        final var feet = resident.position();
        if (job == null || site == null || feet == null || !job.farmer.equals(resident.actorId())
            || !job.needed.isEmpty() || this.unmetNeeds.containsKey(siteKey(key, site))) return false;
        return feet.getBlockX() >= site.minX() && feet.getBlockX() < site.minX() + site.size().width()
            && feet.getBlockZ() >= site.minZ() && feet.getBlockZ() < site.minZ() + site.size().depth()
            && Math.abs(feet.getY() - site.level() - 1.0D) <= 2.0D;
    }

    /** @return farmers whose step runs in Core */
    public Set<ActorId> activeActorIds() {
        return this.jobs.values().stream().filter(job -> job.pending != null).map(job -> job.farmer)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    void reservedByPens(final java.util.function.Function<String,java.util.function.BiPredicate<Integer,Integer>> pens) {
        this.siting.reservedByPens(pens);
        this.water.reservedByPens(pens);
    }

    /**
     * Ends a farmer's plot job because another owner, such as a conversation hold, now has it. Its
     * walk to the plot is cancelled through navigation and its step through world actions. A step
     * already committing stays reserved until it settles. A job waiting for an item ends with its need. The cell is not passed over, the plot's wait for an item keeps its start,
     * and the farmer keeps the plot's items ({@link #reserved}), so the plot is built on from where it
     * stopped.
     *
     * @param actorId the farmer
     * @param currentTick server tick used to bound repeated cancellation requests
     * @return true when a job was ended
     */
    public boolean preempt(final ActorId actorId, final long currentTick) {
        final Optional<Map.Entry<String, Job>> held = this.jobs.entrySet().stream()
            .filter(entry -> entry.getValue().farmer.equals(actorId)).findFirst();
        if (held.isEmpty()) {
            return false;
        }
        final String key = held.orElseThrow().getKey();
        final Job job = held.orElseThrow().getValue();
        if (job.pending != null && job.walking) {
            final NavigationRequestId walk = new NavigationRequestId(job.pending);
            this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, job.farmer, walk);
            this.walks.forget(walk);
        } else if (job.pending != null) {
            if (currentTick < job.nextExpiryCheck) {
                return false;
            }
            job.nextExpiryCheck = currentTick + CHECK_PERIOD_TICKS;
            final var terminal = this.cancelStep(job);
            if (terminal.isEmpty() || terminal.orElseThrow().completed()) {
                return false;
            }
            this.outcomes.forget(job.pending);
        }
        this.jobs.remove(key);
        this.logger.info("Farm plot job of village " + key + " cut short: another owner has its farmer; the plot is built on later.");
        return true;
    }

    /**
     * Cancels cancellable plot work on the server thread and releases the local outcome watches.
     * Core finishes actions already committing. Saved material waits and dry marks are retained, and
     * so are the built plots still to be framed again, which nothing else would name a second time.
     */
    public void stop() {
        this.jobs.values().stream().filter(job -> job.pending != null).forEach(job -> {
            if (job.walking) {
                final var walk = new NavigationRequestId(job.pending);
                if (this.walks.outcome(walk).isEmpty()) {
                    this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, job.farmer, walk);
                }
                this.walks.forget(walk);
            } else {
                if (this.outcomes.outcome(job.pending).isEmpty()) {
                    this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY, new WorldActionRequestId(job.pending));
                }
                this.outcomes.forget(job.pending);
            }
        });
        this.jobs.clear();
        this.skipUntil.clear();
        this.restUntil.clear();
        this.plotFarmers.clear();
        this.workingSite.clear();
        this.stalledUntil.clear();
        this.frames.stop();
        this.rewatering.clear();
        this.keptNeeds.clear();
        this.unmetNeeds.clear();
        this.watering.stop();
        this.farWater.stop();
        // What each plot has waited is kept: a park or a restart does not start the wait over.
        this.waits.stop();
        this.siting.stop();
        this.adopted.clear();
        this.nextCheckTick = Long.MIN_VALUE;
    }

    /**
     * A village's plots anybody is sent to: all of them, or only those near its height once one of those is built or
     * the village has a field cell near its height (else an unbuilt plot far below would be built on, step after
     * step, before any plot near home is sited).
     */
    private List<VillagerFarmPlotStore.Plot> worked(final String key, final VillagerResidentCapture.Village village) {
        final List<VillagerFarmPlotStore.Plot> all = this.plots.getOrDefault(key, List.of());
        final boolean farKnown = all.stream().anyMatch(plot -> VillagerFarmPlotSiting.far(village, plot));
        return farKnown && (all.stream().anyMatch(plot -> plot.built() && !VillagerFarmPlotSiting.far(village, plot))
                || this.farms.nearFieldCells(key) > 0)
            ? all.stream().filter(plot -> !VillagerFarmPlotSiting.far(village, plot)).toList() : all;
    }

    /**
     * Strikes off the record the far plots nobody is sent to any more of which nothing is built (Minds, 2026-11-13:
     * Greenhollow kept two plots laid out 70 and 48 blocks below it): an unbuilt plot left out of {@code worked},
     * with no job on it, whose first frame cell is loaded and does not hold the frame block. A plot with anything
     * built, or whose ground is not loaded, stays.
     */
    private void strikeFarUnbuilt(final String key, final VillagerResidentCapture.Village village, final List<VillagerFarmPlotStore.Plot> worked) {
        final List<VillagerFarmPlotStore.Plot> all = this.plots.get(key);
        if (all == null || worked.size() == all.size()) {
            return;
        }
        final List<VillagerFarmPlotStore.Plot> struck = all.stream()
            .filter(plot -> !plot.built() && !worked.contains(plot) && !plot.site().equals(this.workingSite.get(key)))
            .filter(plot -> this.cells.blockData(village.world(), plot.site().minX(), plot.site().level(), plot.site().minZ())
                .filter(data -> !VillagerPlanBlocks.key(data).equals(this.frames.frameOf(key, village, plot.site()))
                    && !this.frames.alsoFrame(key, village, plot.site()).contains(VillagerPlanBlocks.key(data))).isPresent())
            .toList();
        if (struck.isEmpty()) {
            return;
        }
        all.removeAll(struck);
        this.save(key);
        struck.forEach(plot -> this.logger.info("Village " + key + " strikes the unbuilt " + plot.crop() + " plot at " + plot.site().minX() + ","
            + plot.site().level() + "," + plot.site().minZ() + " off its record: it lies "
            + Math.abs(plot.site().level() - village.center().getBlockY()) + " blocks from the village's height and nothing is built of it."));
    }

    private void work(
        final String key,
        final VillagerResidentCapture.Village village,
        final VillagerFarmPlotStore.Plot plot,
        final VillagerResidentView farmer,
        final long currentTick
    ) {
        final VillagerFarmSites.Site site = plot.site();
        final World world = village.world();
        final String frame = this.frames.frameOf(key, village, site);
        final Set<String> alsoFrame = this.frames.alsoFrame(key, village, site);
        // A plot at water laid out from memory is judged again once its ground is loaded, while nothing is built of it:
        // its first frame block not yet set.
        // A built plot is never dropped here: one framed again may miss that very block (framesDamaged).
        if (site.size().inlet() && !plot.built() && !this.jobs.containsKey(key)
            && this.cells.blockData(world, site.minX(), site.level(), site.minZ()).filter(data -> !VillagerPlanBlocks.key(data).equals(frame)).isPresent()
            && !this.water.holds(village, site).orElse(true)) {
            this.plots.get(key).remove(plot);
            this.save(key);
            this.logger.info("Village " + key + "'s plot at water at " + site.minX() + "," + site.level() + "," + site.minZ()
                + " no longer holds where it was laid out, with nothing built of it; it is dropped and laid out again.");
            return;
        }
        this.plotFarmers.put(key, farmer.actorId());
        this.workingSite.put(key, plot.site());
        Job job = this.jobs.get(key);
        if (job == null || !job.farmer.equals(farmer.actorId())) {
            job = new Job(farmer.actorId());
            this.jobs.put(key, job);
        }
        job.frame = frame;
        // A plot that lacks a material waits once for it, where its farmer is: it is not walked to again, cell by cell,
        // only to find the same thing missing (live 2026-11-13: Victoria walked to her plot ten times in eight minutes for
        // an acacia log her village does not hold, the field watch taking her away between).
        final String plotKey = siteKey(key, site);
        final List<ItemKey> unmet = this.unmetNeeds.get(plotKey);
        if (unmet != null) {
            final Map<ItemKey, Integer> held = this.carried(job.farmer);
            if (unmet.stream().anyMatch(item -> held.getOrDefault(item, 0) > 0)) {
                this.unmetNeeds.remove(plotKey);
            } else if (this.cells.blockData(world, site.minX(), site.level(), site.minZ()).isEmpty()) {
                if (this.waits.waited(plotKey, currentTick) >= WAIT_TICKS && unmet.contains(WATER_BUCKET)
                    && !this.rewatering.contains(plotKey)) {
                    // Water waited out from afar is farmed dry as at the plot, not stepped aside from (live 2026-11-15:
                    // Sandwall's plot at -2707,65,950 stepped aside for a bucket no iron could make).
                    this.waits.farmedDry(plotKey);
                    this.unmetNeeds.remove(plotKey);
                    this.logger.info("Farm plot of village " + key + " gets no water; its channel is farmed dry.");
                    return;
                }
                if (this.waits.waited(plotKey, currentTick) >= WAIT_TICKS) {
                    this.waits.end(plotKey, true);
                    if (unmet.getFirst().value().equals(frame)) {
                        this.frames.lacked(key, site, unmet.getFirst());
                    }
                    this.unmetNeeds.remove(plotKey);
                    this.stalledUntil.put(plotKey, currentTick + STALL_TICKS);
                    this.logger.info("Farm plot of village " + key + " steps aside: its farmer waited too long for " + unmet.getFirst().value() + ".");
                    return;
                }
                // The wish stays, so whoever can fill it does.
                job.needed = unmet;
                job.amount = unmet.size() == 1 ? BATCH_ITEMS : 1;
                this.keptNeeds.put(job.farmer, new KeptNeed(unmet, job.amount, currentTick + NEED_KEPT_TICKS));
                return;
            }
        }
        // A built plot watered after all has only its channel worked: every other cell is farmed, crops on it.
        final boolean channelOnly = plot.built();
        // One a mob took frame blocks of has only its frame worked first, for the same reason.
        final VillagerFarmLayout.Role builtRole = this.reframing.contains(plotKey) ? VillagerFarmLayout.Role.FRAME : VillagerFarmLayout.Role.WATER;
        job.ahead = channelOnly ? List.of() : this.lacking(world, site, frame, alsoFrame, this.carried(job.farmer));
        for (VillagerFarmLayout.Cell cell : VillagerFarmLayout.cells(site.minX(), site.minZ(), site.size())) {
            if (this.skipUntil.containsKey(spot(key, cell.x(), cell.z())) || channelOnly && cell.role() != builtRole) {
                continue;
            }
            final Optional<VillagerFarmPlotSteps.Step> step = this.steps.next(world, site.level(), cell, frame, alsoFrame, site,
                this.waits.dry(siteKey(key, site)));
            if (step.isEmpty()) {
                if (this.cells.blockData(world, cell.x(), site.level(), cell.z()).isEmpty()) {
                    // Walking to the cell itself loads its chunk; one still unloaded once there waits.
                    final String spot = spot(key, cell.x(), cell.z());
                    if (spot.equals(job.walkedTo)) {
                        this.pass(key, job, cell, currentTick, "Farm plot cell " + cell.x() + "," + cell.z() + " is still unloaded after the walk");
                    } else {
                        job.walkedTo = spot;
                        this.walk(key, job, farmer, new Location(world, cell.x() + 0.5D, site.level() + 1, cell.z() + 0.5D), currentTick);
                    }
                    return;
                }
                continue;
            }
            this.act(key, site, job, farmer, cell, step.orElseThrow(), currentTick);
            return;
        }
        final List<VillagerFarmLayout.Cell> waiting = VillagerFarmLayout.cells(site.minX(), site.minZ(), site.size()).stream()
            .filter(cell -> this.skipUntil.containsKey(spot(key, cell.x(), cell.z()))).toList();
        if (waiting.isEmpty()) {
            this.finish(key, world.getUID(), plot);
        }
    }

    /**
     * What an unbuilt plot's later steps will need that its farmer does not carry: a hoe, and a frame block for every
     * frame cell not yet set, so that it is all fetched in one round at the chests and not step by step (Minds,
     * 2026-11-13: each lacking item was a climb for a hill village's farmer). Seed is gathered, not fetched.
     */
    private List<VillagerWish> lacking(
        final World world, final VillagerFarmSites.Site site, final String frame, final Set<String> alsoFrame,
        final Map<ItemKey, Integer> carried
    ) {
        final List<VillagerWish> lacking = new ArrayList<>();
        if (!site.size().equals(VillagerFarmLayout.Size.ROW) && HOES.stream().noneMatch(hoe -> carried.getOrDefault(hoe, 0) > 0)) {
            lacking.add(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.TOOL, HOES, 1, 0, "a farmer needs a hoe for a farm plot"));
        }
        final int open = (int) VillagerFarmLayout.cells(site.minX(), site.minZ(), site.size()).stream()
            .filter(cell -> cell.role() == VillagerFarmLayout.Role.FRAME)
            .filter(cell -> this.cells.blockData(world, cell.x(), site.level(), cell.z())
                .filter(data -> !VillagerFarmPlotSteps.framed(VillagerPlanBlocks.key(data), frame, alsoFrame)).isPresent())
            .count();
        final ItemKey frameItem = new ItemKey(frame);
        final int held = carried.getOrDefault(frameItem, 0);
        if (held < Math.min(open, 64)) {
            lacking.add(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, List.of(frameItem), Math.min(open, 64), held,
                "a farmer needs " + frame + " for a farm plot's frame"));
        }
        return List.copyOf(lacking);
    }

    private void act(
        final String key,
        final VillagerFarmSites.Site working,
        final Job job,
        final VillagerResidentView farmer,
        final VillagerFarmLayout.Cell cell,
        final VillagerFarmPlotSteps.Step step,
        final long currentTick
    ) {
        final Map<ItemKey, Integer> carried = this.carried(job.farmer);
        int[] target = {step.x(), step.y(), step.z()};
        job.filledAt = null;
        job.filledFor = null;
        String expected = step.expected();
        WorldActionKind kind;
        Optional<ItemKey> item;
        List<ItemKey> needed;
        switch (step.kind()) {
            case DIG -> {
                kind = WorldActionKind.BREAK_BLOCK;
                item = SHOVELS.stream().filter(shovel -> carried.getOrDefault(shovel, 0) > 0).findFirst();
                needed = List.of();
            }
            case PLACE -> {
                kind = WorldActionKind.PLACE_BLOCK;
                item = Optional.of(step.item());
                needed = carried.getOrDefault(step.item(), 0) > 0 ? List.of() : List.of(step.item());
            }
            case PLANT -> {
                kind = WorldActionKind.USE_ITEM_ON_BLOCK;
                item = Optional.of(step.item());
                needed = carried.getOrDefault(step.item(), 0) > 0 ? List.of() : List.of(step.item());
            }
            case TILL -> {
                kind = WorldActionKind.USE_ITEM_ON_BLOCK;
                item = HOES.stream().filter(hoe -> carried.getOrDefault(hoe, 0) > 0).findFirst();
                needed = item.isPresent() ? List.of() : HOES;
            }
            default -> {
                kind = WorldActionKind.USE_ITEM_ON_BLOCK;
                if (carried.getOrDefault(WATER_BUCKET, 0) > 0) {
                    item = Optional.of(WATER_BUCKET);
                    needed = List.of();
                } else if (carried.getOrDefault(BUCKET, 0) > 0 && step.source().isPresent()) {
                    item = Optional.of(BUCKET);
                    target = step.source().orElseThrow();
                    job.filledAt = target;
                    expected = "minecraft:water";
                    needed = List.of();
                } else {
                    item = Optional.empty();
                    needed = List.of(WATER_BUCKET, BUCKET);
                }
            }
        }
        final String plotKey = siteKey(key, working);
        if (!needed.isEmpty()) {
            // The wait is the plot's, so a job ended by sleep or another owner does not start it over.
            final long waited = this.waits.waited(plotKey, currentTick);
            if (waited >= WAIT_TICKS && needed.contains(WATER_BUCKET) && this.rewatering.remove(plotKey)) {
                // A built plot keeps what it has: the pouring is given up and tried again when a bucket and water are there.
                this.waits.end(plotKey, false);
                this.waits.forget(plotKey);
                this.jobs.remove(key);
                this.plotFarmers.remove(key);
                this.watering.rest(plotKey, currentTick);
                this.logger.info("Farm plot of village " + key + " got no water for its channel; it is farmed dry as before.");
                return;
            }
            if (waited >= WAIT_TICKS && needed.contains(WATER_BUCKET)) {
                // No village bucket without iron (live 2026-10-28): the plot is farmed dry, crops growing slower.
                this.waits.farmedDry(plotKey);
                this.logger.info("Farm plot of village " + key + " gets no water; its channel is farmed dry.");
                return;
            }
            if (waited >= WAIT_TICKS) {
                this.waits.end(plotKey, true);
                if (needed.size() == 1 && needed.getFirst().value().equals(job.frame)) {
                    this.frames.lacked(key, working, needed.getFirst());
                    this.unmetNeeds.remove(plotKey);
                }
                this.stalledUntil.put(plotKey, currentTick + STALL_TICKS);
                this.pass(key, job, cell, currentTick, "farmer waited too long for " + needed.getFirst().value());
                return;
            }
            if (!needed.equals(job.needed)) {
                this.logger.info("Farmer " + farmer.resident().identityName() + " needs " + needed.getFirst().value()
                    + " for the farm plot at " + step.x() + "," + step.y() + "," + step.z() + ".");
            }
            job.needed = needed;
            this.unmetNeeds.put(plotKey, needed);
            this.keptNeeds.put(job.farmer, new KeptNeed(needed, needed.size() == 1 ? BATCH_ITEMS : 1, currentTick + NEED_KEPT_TICKS));
            job.amount = needed.size() == 1 ? BATCH_ITEMS : 1;
            return;
        }
        job.needed = List.of();
        this.unmetNeeds.remove(plotKey);
        this.keptNeeds.remove(job.farmer);
        job.filledFor = job.filledAt == null ? null : working;
        this.waits.end(plotKey, true);
        if (job.filledAt != null && this.cells.blockData(farmer.world(), target[0], target[1], target[2]).isEmpty()) {
            // Water carried from afar lies in ground that is not loaded with nobody near: the farmer is walked to it
            // first, as to an unloaded plot cell, since a fill asked from where it stands is refused (live 2026-11-13:
            // three times "target_not_loaded" for water 74 blocks off).
            final String water = "water:" + target[0] + "," + target[2];
            if (water.equals(job.walkedTo)) {
                this.pass(key, job, cell, currentTick, "The water at " + target[0] + "," + target[1] + "," + target[2]
                    + " is still unloaded after the walk to it");
            } else {
                job.walkedTo = water;
                // The cell above water is no place to stand: the walk may end anywhere within reach of it, on its bank.
                this.walk(key, job, farmer, new Location(farmer.world(), target[0] + 0.5D, target[1] + 1, target[2] + 0.5D), currentTick,
                    "the water it fills its bucket at, ", WATERSIDE);
            }
            return;
        }
        if (item.isPresent() && !this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, job.farmer, item).succeeded()) {
            this.pass(key, job, cell, currentTick, "farmer could not take " + item.orElseThrow().value() + " in hand");
            return;
        }
        this.release.accept(job.farmer);
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()), job.farmer, kind,
            VillagerWorldPositions.blockCenter(farmer.world(), target[0], target[1], target[2]), item, expected,
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, farmer.resident().owner().ownerKey(), Set.of(kind),
                PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)),
            VillagerMutations.forAction(kind, expected), true,
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()
        ));
        final String what = "Farmer " + farmer.resident().identityName() + " " + step.kind().name().toLowerCase(java.util.Locale.ROOT)
            + "s " + target[0] + "," + target[1] + "," + target[2] + item.map(used -> " with " + used.value()).orElse("") + " for a farm plot";
        if (submitted.value().isEmpty()) {
            final String code = submitted.code();
            if (VillagerMutations.paused(code)) {
                this.jobs.remove(key);
                this.restUntil.put(key, currentTick + PAUSE_REST_TICKS);
                this.logger.info(what + " refused: " + code + "; the plot rests.");
            } else if (submitted.outcome() == ApiOutcome.CONFLICT && switch (code) {
                case VillagerFarmSessionRunner.NAVIGATION_ACTIVE, "actor_tree_busy", "target_obstructed", "block_changed" -> true;
                default -> false;
            }) {
                // A transient holder or changed live block needs a fresh read of the same cell after the short rest.
                this.restUntil.put(key, currentTick + PAUSE_REST_TICKS);
                this.logger.info(what + " refused: " + code + "; the plot will read the cell again.");
            } else {
                this.pass(key, job, cell, currentTick, what + " refused: " + code);
            }
            return;
        }
        job.pending = submitted.value().orElseThrow().value();
        job.nextExpiryCheck = 0;
        job.walking = false;
        job.cell = cell;
        job.stepTick = currentTick;
        this.outcomes.watch(job.pending);
        this.logger.info(what + ".");
    }

    private void walk(final String key, final Job job, final VillagerResidentView farmer, final Location at, final long currentTick) {
        this.walk(key, job, farmer, at, currentTick, "the farm plot at ", null);
    }

    private void walk(
        final String key, final Job job, final VillagerResidentView farmer, final Location at, final long currentTick, final String where,
        final ai.epic.core.api.navigation.ArrivalEnvelope arrival
    ) {
        this.release.accept(job.farmer);
        final ai.epic.core.api.navigation.NavigationRequest visit = VillagerNavigationRequests.visit(job.farmer, at, NavigationPriority.ROUTINE);
        final ApiResult<NavigationRequestId> submitted = this.navigation.submit(arrival == null ? visit
            : new ai.epic.core.api.navigation.NavigationRequest(visit.submitter(), visit.actorId(), visit.target(), visit.priority(), visit.mode(),
                visit.constraints(), arrival, visit.groundGait()));
        if (submitted.value().isEmpty()) {
            // Not walked, so a cell still unloaded later is not passed over for it; the plot rests a moment.
            job.walkedTo = null;
            this.restUntil.put(key, currentTick + PAUSE_REST_TICKS);
            return;
        }
        this.walks.watch(submitted.value().orElseThrow());
        job.pending = submitted.value().orElseThrow().value();
        job.walking = true;
        job.stepTick = currentTick;
        this.logger.info("Farmer " + farmer.resident().identityName() + " walks to " + where
            + at.getBlockX() + "," + at.getBlockY() + "," + at.getBlockZ() + ".");
    }

    /** Adopts terminal plot steps before gifts arbitrate. Only a successful step gives a handover turn. */
    Set<ActorId> settleSteps(long tick) {
        if (this.jobs.isEmpty()) return Set.of();
        final Set<ActorId> settled = new java.util.HashSet<>();
        for (var entry : Map.copyOf(this.jobs).entrySet()) {
            if (this.endStep(entry.getKey(), entry.getValue(), tick)) settled.add(entry.getValue().farmer);
        }
        return settled;
    }

    private boolean endStep(final String key, final Job job, final long currentTick) {
        if (job.pending == null) {
            return false;
        }
        final boolean done;
        final String code;
        if (job.walking) {
            final NavigationRequestId walk = new NavigationRequestId(job.pending);
            final Optional<VillagerNavigationOutcomes.Outcome> outcome = this.walks.outcome(walk);
            if (outcome.isEmpty() && currentTick < job.stepTick + WALK_TIMEOUT_TICKS) {
                return false;
            }
            if (outcome.isEmpty()) {
                // Core keeps walking a request nobody follows, holding the resident's one route (live 2026-10-28:
                // a farmer walked 25 minutes after the plot gave its walk up); an overdue walk is cancelled.
                this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, job.farmer, walk);
            }
            this.walks.forget(walk);
            done = outcome.map(VillagerNavigationOutcomes.Outcome::arrived).orElse(false);
            code = outcome.map(VillagerNavigationOutcomes.Outcome::code).orElse("timed_out");
        } else {
            final Optional<VillagerWorkOutcomes.Outcome> outcome = this.outcomes.outcome(job.pending)
                .or(() -> this.expireStep(job, currentTick));
            if (outcome.isEmpty()) {
                return false;
            }
            this.outcomes.forget(job.pending);
            done = outcome.orElseThrow().completed();
            code = outcome.orElseThrow().code();
        }
        final UUID request = job.pending;
        job.pending = null;
        if (!done && job.cell != null && !job.walking && VillagerMutations.playerPlaced(code)) {
            // the maintainer's rule: a player's block is not an actor's to break; the plot leaves that cell to the player.
            this.jobs.remove(key);
            this.skipUntil.put(spot(key, job.cell.x(), job.cell.z()), currentTick + VillagerMutations.PLAYER_PLACED_REST_TICKS);
            this.logger.warning("The farm plot of village " + key + " leaves the cell at " + job.cell.x() + "," + job.cell.z()
                + " alone: a player placed what stands there.");
        } else if (!done && job.cell != null && !job.walking && VillagerMutations.notYet(code)) {
            this.jobs.remove(key);
            this.skipUntil.put(spot(key, job.cell.x(), job.cell.z()), currentTick + VillagerMutations.PROVENANCE_RETRY_TICKS);
        } else if (!done && job.cell != null && !job.walking && job.filledFor != null
            && this.farWater.unreached(job.filledFor, job.filledAt[0], job.filledAt[1], job.filledAt[2], code)) {
            // Water carried from far could not be had there: the cell is not passed over, other water is looked for.
            this.jobs.remove(key);
        } else if (!done && job.cell != null && !job.walking) {
            this.pass(key, job, job.cell, currentTick, "Farm plot step at " + job.cell.x() + "," + job.cell.z()
                + " ended without success: " + code + " (request " + request + ")");
        } else if (!done) {
            // A walk that did not arrive is not asked again at once (live 2026-11-12: a farmer was sent to its plot 156
            // times in six minutes, every walk failing within the two seconds to the next check and nothing said).
            this.jobs.remove(key);
            this.restUntil.put(key, currentTick + WALK_FAILED_REST_TICKS);
            this.logger.info("The walk to the farm plot of village " + key + " ended without arriving: " + code + " (request " + request
                + "); the plot rests " + WALK_FAILED_REST_TICKS / 20L + " s.");
        }
        return done;
    }

    /** Requests cancellation after the step deadline while retaining a committing action's ownership. */
    private Optional<VillagerWorkOutcomes.Outcome> expireStep(final Job job, final long tick) {
        if (tick < job.stepTick + STEP_TIMEOUT_TICKS || tick < job.nextExpiryCheck) {
            return Optional.empty();
        }
        job.nextExpiryCheck = tick + CHECK_PERIOD_TICKS;
        return this.cancelStep(job);
    }

    /** Reads the terminal outcome of the original action after requesting cancellation. */
    private Optional<VillagerWorkOutcomes.Outcome> cancelStep(final Job job) {
        final var request = new WorldActionRequestId(job.pending);
        final var cancelled = this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY, request);
        final var status = cancelled.value();
        if (status.isPresent()) {
            final var terminal = status.orElseThrow();
            return switch (terminal.state()) {
                case COMPLETED -> Optional.of(new VillagerWorkOutcomes.Outcome(true, terminal.detailCode()));
                case FAILED, REVIEW_REQUIRED -> Optional.of(new VillagerWorkOutcomes.Outcome(false, terminal.detailCode()));
                default -> Optional.empty();
            };
        }
        if (cancelled.outcome() == ApiOutcome.NOT_FOUND) {
            final var receipt = this.worldActions.receipt(request);
            if (receipt.value().isPresent()) {
                return Optional.of(new VillagerWorkOutcomes.Outcome(true, "committed"));
            }
            if (receipt.outcome() == ApiOutcome.NOT_FOUND) {
                return Optional.of(new VillagerWorkOutcomes.Outcome(false, "timed_out"));
            }
        }
        return Optional.empty();
    }

    private void pass(final String key, final Job job, final VillagerFarmLayout.Cell cell, final long currentTick, final String why) {
        this.jobs.remove(key);
        this.skipUntil.put(spot(key, cell.x(), cell.z()), currentTick + SKIP_TICKS);
        this.logger.info(why + "; the cell waits.");
    }

    private void finish(final String key, final UUID worldId, final VillagerFarmPlotStore.Plot plot) {
        final List<VillagerFarmPlotStore.Plot> village = this.plots.get(key);
        village.set(village.indexOf(plot), plot.finished());
        // A built plot waits for nothing more: its wait and its dry mark go.
        this.waits.built(siteKey(key, plot.site()));
        this.jobs.remove(key);
        this.plotFarmers.remove(key);
        if (plot.built() && this.reframing.remove(siteKey(key, plot.site()))) {
            try {
                this.store.forgetReframe(siteKey(key, plot.site()));
            } catch (IOException failure) {
                this.logger.warning("Farm plot " + siteKey(key, plot.site()) + " framed again was not forgotten (" + failure.getMessage()
                    + "); the next start reads its frame once more.");
            }
            this.logger.info("Village " + key + " framed its " + plot.crop() + " plot at " + plot.site().minX() + ","
                + plot.site().level() + "," + plot.site().minZ() + " again.");
            return;
        }
        if (this.rewatering.remove(siteKey(key, plot.site()))) {
            this.logger.info("Village " + key + " watered the channel of its " + plot.crop() + " plot at " + plot.site().minX() + ","
                + plot.site().level() + "," + plot.site().minZ() + ".");
            return;
        }
        this.save(key);
        this.adopt(key, worldId, plot);
        this.logger.info("Village " + key + " built its " + plot.crop() + " plot at " + plot.site().minX() + "," + plot.site().level()
            + "," + plot.site().minZ() + ".");
    }

    /**
     * Takes the blocks a creeper blast or an Enderman removed in a village's world: a built plot that lost a block of
     * its frame is framed again by the ordinary plot work, its frame cells only ("All the village
     * built": "plot frames"). Only a removed block that was a frame block of that plot counts ({@link VillagerPlotFrames#frameOf},
     * {@link VillagerPlotFrames#alsoFrame}): another block in a frame cell was never the plot's. An unbuilt plot needs
     * no word, its cells being read as it is built. Said once for each plot until it is framed again.
     *
     * @param village the village
     * @param removed the blocks removed, with their block data before the event
     */
    void framesDamaged(final VillagerResidentCapture.Village village, final List<VillagerVillagePlans.Missing> removed) {
        final String key = village.key();
        for (VillagerFarmPlotStore.Plot plot : this.plots.getOrDefault(key, List.of())) {
            final VillagerFarmSites.Site site = plot.site();
            if (!plot.built() || this.reframing.contains(siteKey(key, site))) {
                continue;
            }
            final List<String> taken = VillagerFarmLayout.cells(site.minX(), site.minZ(), site.size()).stream()
                .filter(cell -> cell.role() == VillagerFarmLayout.Role.FRAME)
                .flatMap(cell -> removed.stream().filter(block -> block.x() == cell.x() && block.y() == site.level() && block.z() == cell.z()))
                .map(block -> VillagerPlanBlocks.key(block.blockData())).toList();
            if (taken.isEmpty()) {
                // The frame block is by the village's biome, read only for a plot the blast reached.
                continue;
            }
            final String frame = this.frames.frameOf(key, village, site);
            final Set<String> alsoFrame = this.frames.alsoFrame(key, village, site);
            if (taken.stream().anyMatch(block -> VillagerFarmPlotSteps.framed(block, frame, alsoFrame))) {
                this.reframing.add(siteKey(key, site));
                try {
                    this.store.saveReframe(siteKey(key, site));
                } catch (IOException failure) {
                    this.logger.warning("Farm plot " + siteKey(key, site) + " to frame again was not kept (" + failure.getMessage()
                        + "); it is framed in this run and forgotten at a restart.");
                }
                this.logger.info("Village " + key + "'s " + plot.crop() + " plot at " + site.minX() + "," + site.level() + "," + site.minZ()
                    + " lost frame blocks to a mob; a farmer frames it again.");
            }
        }
    }

    /**
     * @param key village cluster key
     * @return whether a plot of it with soil to till, any but a berry row, is laid out and not built
     */
    public boolean plotToTill(final String key) {
        return this.plots.getOrDefault(key, List.of()).stream()
            .anyMatch(plot -> !plot.built() && plot.site().size() != VillagerFarmLayout.Size.ROW);
    }

    /**
     * Counts a village's plots, for {@link VillagerFieldDays}.
     *
     * @param key village cluster key
     * @return its plots and how many of them are built, in that order
     */
    public int[] plotCounts(final String key) {
        final List<VillagerFarmPlotStore.Plot> village = this.plots.getOrDefault(key, List.of());
        return new int[] {village.size(), (int) village.stream().filter(VillagerFarmPlotStore.Plot::built).count()};
    }

    private void adopt(final String key, final UUID worldId, final VillagerFarmPlotStore.Plot plot) {
        final VillagerFarmSites.Site site = plot.site();
        final List<VillagerFarmCell> soil = VillagerFarmLayout.cells(site.minX(), site.minZ(), site.size()).stream()
            .filter(cell -> cell.role() == VillagerFarmLayout.Role.SOIL)
            .map(cell -> new VillagerFarmCell(worldId, cell.x(), site.level(), cell.z()))
            .toList();
        VillagerCropKind.forBlock(plot.crop()).ifPresent(crop -> this.farms.adopt(key, soil, crop));
    }

    private void save(final String key) {
        try {
            this.store.save(key, this.plots.getOrDefault(key, List.of()));
        } catch (IOException failure) {
            this.logger.warning("Farm plots could not be saved: " + failure.getMessage() + ".");
        }
    }

    private Map<ItemKey, Integer> carried(final ActorId actorId) {
        return this.inventory.snapshot(actorId).value().map(InventorySnapshot::aggregateCounts).orElse(Map.of());
    }

    static String siteKey(final String key, final VillagerFarmSites.Site site) {
        return key + "|" + site.minX() + "," + site.minZ();
    }

    private static String spot(final String key, final int x, final int z) {
        return key + "|" + x + "," + z;
    }

    private static List<ItemKey> keys(final String... names) {
        return Arrays.stream(names).map(name -> new ItemKey("minecraft:" + name)).toList();
    }

    /** One village's plot read in progress. */
    private record KeptNeed(List<ItemKey> needed, int amount, long untilTick) {
    }

    private static final class Job {
        private final ActorId farmer;
        private List<ItemKey> needed = List.of();
        /** The frame block of the plot it works, by the village's biome. */
        private String frame = "";
        /** What later steps of the plot will need and the farmer lacks, for one round at the chests. */
        private List<VillagerWish> ahead = List.of();
        private int amount;
        private UUID pending;
        private boolean walking;
        private long stepTick;
        private long nextExpiryCheck;
        private VillagerFarmLayout.Cell cell;
        private String walkedTo;
        /** Where the running step fills a bucket, and for which plot; null for any other step. */
        private int[] filledAt;
        private VillagerFarmSites.Site filledFor;

        private Job(final ActorId farmer) {
            this.farmer = farmer;
        }
    }
}
