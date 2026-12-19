package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.capability.CapabilityAvailability;
import ai.epic.core.api.capability.CapabilityService;
import ai.epic.core.api.inventory.ContainerTransferDirection;
import ai.epic.core.api.inventory.ContainerTransferRequest;
import ai.epic.core.api.inventory.ContainerTransferRequestId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.PickupRequest;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionDrop;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.core.api.world.WorldSurveyService;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.mining.VillagerDirtPitLayout;
import ai.epic.villagers.mining.VillagerMineBlocks;
import ai.epic.villagers.mining.VillagerDirtPitStore;
import ai.epic.villagers.role.VillagerNeedsPolicy;
import ai.epic.villagers.subject.VillagerOwnership;
import ai.epic.villagers.wall.VillagerWallPlan;
import ai.epic.villagers.plan.VillagerPlanBlocks;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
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
import org.bukkit.World;

/**
 * Has each village dig a small dirt pit outside its wall while its chests are short of dirt, and
 * store what comes up ("Wood doors + dirt pit": "each village digs a small dirt pit
 * outside its wall when its chests run short, worked by its miner or a stand-in"). Dirt shuts doors
 * where a village has no wood, fills farm plots and mends craters, and before this nothing dug it on
 * purpose.
 *
 * <p>When: a village digs while its chests take more dirt ({@link VillagerStorehouseStock#accepts}:
 * up to the dirt cap, then not again until the stock falls to three quarters of it). Nobody need be
 * asking for dirt; it is a stock, like the quarry's stone. A village with no dirt ground sites a sand pit instead
 * ({@link VillagerDirtPitSites}; Minds, 2026-11-14, as director, under the maintainer's "Another plain block ... can gather by
 * hand"), dug while its chests take more sand. A village whose repairs wait on sand or gravel sites a pit topped by that
 * material while its chests take it ({@link #wantedGround}; "Dig them naturally"); sand frames a plot
 * ({@code VillagerPlotFrames}) where the biome's block cannot be had.</p>
 *
 * <p>Where: {@link VillagerDirtPitSites} names a candidate from block reads; Core's block log is then asked once
 * whether any player changed blocks near it ({@link VillagerBlockLogAsk}, one ask at a time for all villages). A player
 * found there refuses the site for {@link #REFUSED_SITE_TICKS}; an empty answer takes it; no answer (no CoreProtect, a
 * failed read, or none in time) takes an ordinary pit's site too, the block reads having passed. A village digs one pit at a time and keeps spent pits in its site history. After three
 * pits in its height band, every additional site requires a positive clear answer from the block log.</p>
 *
 * <p>{@link VillagerPitSurfaceSurveys} prepares previously surveyed saved squares between
 * passes; this owner still decides whether and where to seek a new pit on its ordinary deadline.
 * <p>How: every {@link #CHECK_PERIOD_TICKS} a village with no step running picks one digger among
 * its residents that no other owner drives ({@link #digger}: its miner, else the quarry's stand-in,
 * else any other resident that is no guard), awake, off duty, with Core's block breaking and pickup
 * available; digging takes nobody from other work, and a resident sheltering from rain is another
 * owner's. Whoever dug last keeps the turn while it is free and the village is short ("Keep the
 * turn"); otherwise the choice is made afresh, so the miner takes the pit back when it is free, and whoever dug last
 * stores the dirt it still holds before another digs. Only the miner
 * or the stand-in wants a shovel, and the shovel either carries is held for the pit while it has cells to dig
 * ({@link #reservedTools}). The worker first stores what the pit yielded and it
 * can spare ({@link #STORED}, {@link VillagerNeedsPolicy#spare}) once that is {@link #DEPOSIT_THRESHOLD} or the pit
 * rests, into the nearest chest. Material assigned to that worker's ground repair stays with it.
 * The dirt cap stops the digging, not the storing. A chest
 * that is full, not reached, or with no place to stand by it is passed over a while
 * ({@link VillagerVillageFeatureCatalog#unreachable}), and a digger left with none keeps what it carries, with one warning.
 * Otherwise it digs the pit's
 * next cell ({@link VillagerDirtPitLayout}: {@code BREAK_BLOCK} with approach, a carried shovel in
 * hand; dirt needs none, so a shovel is only a {@link #wishes want}). It requests each actual native
 * stack on that completed break's receipt by entity and original request. Core revalidates the
 * stack at pickup. A vanished or merged stack stays uncollected, and after restart the saved
 * next cell resumes without searching for loose spoil from the previous trip.
 * Every natural block is taken ("Minners need to start collecting all block types";
 * {@link #yields}): sand, gravel and clay by hand, stone only by a digger carrying a pickaxe. A cell
 * that is open is passed; one this digger cannot take is passed and left; a layer in
 * which none of the pit's own ground (dirt, or a sand pit's sand) was dug ends the pit, as does its last cell. Every break asks Core to leave a
 * player's block alone ({@link VillagerMutations#forAction}): {@code player_placed} passes the
 * cell with a warning, {@code block_provenance_unknown} tries it again. The stepped side lets
 * whatever falls in walk out. Spent pits remain in the landscape. {@link VillagerPitExit} walks trapped residents out,
 * and {@link #contains} excludes excavations from repairs for later mob damage.</p>
 *
 * <p>A pit lies beyond its village's houses and Core keeps loaded only the chunks round resident bodies, so the next
 * cell, whose block must be read for the strict break, is often not loaded (live 2026-11-30 on the test server: two villages said
 * so 142 times in two hours and dug four cells, while Firholt lacked 130 dirt to mend its ground). The chosen digger is
 * then walked to the pit with one durable Core navigation goal ({@link VillagerDirtPitWalks}, bound by
 * {@link #navigation}) and is driven by the pit while it walks ({@link #activeActorIds}). On the pass that sees it
 * arrive it digs by the same {@code dig}, as a pickup follows its break, if its village still digs there: the pit is
 * open and near its height, the chests still take what it yields, and the digger may still dig and has Core's block
 * breaking and pickup. A walk Core refuses rests the pit {@link #AFTER_FAILURE_TICKS}, as a refused dig does; one Core
 * fails or ends, one running longer than {@link VillagerDirtPitWalks#WALK_TIMEOUT_TICKS}, and one that arrives with the
 * cell still not loaded rest it {@link #AFTER_WALK_TICKS}; each is said once until the reason changes or a walk gets
 * there. A walk is cancelled in Core, and nothing rests, when its digger is gone or no longer awake and off duty, when
 * its village is named alarmed to {@link #tick}, when another owner takes the digger ({@link #preempt}) and at
 * {@link #stop}.</p>
 *
 * <p>The host {@link #preempt}s a worker another owner now has, as it does a quarry miner: the step
 * is cancelled in Core and ends at once, or finishes when Core already commits it. Pits and their
 * progress are kept by {@link VillagerDirtPitStore}; steps, walks, sitings and refused sites live in
 * memory. A village digs dirt only within {@code VillagerFarmSites.MAX_CLIMB} blocks of its own height: a pit
 * farther above or below is left as it is, with nobody sent to it, and a site that far is passed over; a village
 * with no ground for a pit near its height digs none and says so once; spent pits remain untouched. Each siting, refusal, layer and spent pit is
 * logged. A village that digs nothing at a check says why, once until the reason changes or a dig or a walk starts
 * ({@link #idle}): its chests are not short or are not all read, it has no pit and no site for one, nobody is free
 * (its miner is named when it is at its quarry work, {@link #quarrySessions}), or the pit's next cell is not
 * loaded and no navigation service is bound to walk its digger there. Server-thread only.</p>
 */
public final class VillagerDirtPit {
    /** Further sites in the village's height band require a clear player-activity lookup. */
    private static final int SITES_BEFORE_REQUIRED_LOG = 3;
    static final long CHECK_PERIOD_TICKS = 40L;
    static final long STEP_TIMEOUT_TICKS = 6_000L;
    static final long AFTER_FAILURE_TICKS = 600L;
    /** How long a pit rests after a walk that did not get its digger to a loaded cell, as a far field rests after such a walk. */
    static final long AFTER_WALK_TICKS = 6_000L;
    /** Ticks between two tries to site a village's pit. */
    static final long SITING_PERIOD_TICKS = 200L;
    /** How long a site a player was active near, or with something made beside it, is not tried again: a day. */
    static final long REFUSED_SITE_TICKS = 24_000L;
    static final int DEPOSIT_THRESHOLD = 16;
    static final double PICKUP_RADIUS = 6.0D;
    /** Failed digs of one cell after which it is passed. */
    static final int CELL_ATTEMPTS = 3;
    static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(10);
    static final String PURPOSE = "villagers_dirt_pit";
    static final ItemKey DIRT = new ItemKey(VillagerDirtPitLayout.DROP);
    /**
     * What a digger stores from a pit: dirt and what it digs by hand beside it. Stone a miner digs there
     * with its pickaxe is stored by {@link VillagerQuarry}, whose miner it is.
     */
    static final List<ItemKey> STORED = List.of(DIRT, new ItemKey("minecraft:sand"), new ItemKey("minecraft:red_sand"),
        new ItemKey("minecraft:gravel"), new ItemKey("minecraft:clay_ball"));
    static final List<ItemKey> SHOVELS = VillagerRepairs.SHOVELS;

    private final WorldActionService worldActions;
    private final InventoryService inventory;
    private final CapabilityService capabilities;
    private final VillagerWorkOutcomes outcomes;
    private final VillagerVillageFeatureCatalog catalog;
    private final VillagerStorehouseStock stock;
    private final VillagerDirtPitSites sites;
    private VillagerPitSurfaceSurveys surfaceSurveys;

    /** Installs optional saved-column preparation. The original pit duty keeps all work and protection decisions. */
    void phaseSurfaces(final VillagerPitSurfaceSurveys surveys) {
        this.surfaceSurveys = Objects.requireNonNull(surveys);
    }

    void suspendSurfaces() {
        if (this.surfaceSurveys != null) this.surfaceSurveys.suspend();
    }
    private final VillagerQuarrySites.Ground ground;
    private final VillagerDirtPitStore store;
    /** Asks Core's block log about a site before it is taken. */
    private final VillagerBlockLogAsk blockLog;
    private final Function<String, Optional<VillagerWallPlan>> walls;
    private final Function<String, List<int[]>> keepClear;
    private final Consumer<ActorId> release;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final Map<String, List<VillagerDirtPitStore.Pit>> pits = new LinkedHashMap<>();
    private final Map<String, Step> steps = new HashMap<>();
    /** Each village's walk of its digger to a pit whose next cell is not loaded; nobody is walked before {@link #navigation}. */
    private final VillagerDirtPitWalks walks = new VillagerDirtPitWalks();
    /** Why each village's last walk to its pit was refused or did not get its digger there, said once while it stays the same. */
    private final Map<String, String> walkSaid = new HashMap<>();
    private final Map<String, Long> restUntil = new HashMap<>();
    private final Map<String, Long> sitingAt = new HashMap<>();
    private final Map<String, Long> refusedSites = new HashMap<>();
    private final Map<String, Integer> cellFailures = new HashMap<>();
    private final Map<String, VillagerVillageFeatureCatalog.Feature> depositChest = new HashMap<>();
    /** The line said once a running deposit has put its goods in the chest. */
    private final Map<String, String> storing = new HashMap<>();
    /** The miner or stand-in of each village with a pit under way, who wants a shovel. */
    private final Set<ActorId> workers = new HashSet<>();
    /** The miners and stand-in of each village with a pit not yet dug out, whose shovel is the pit's: see {@link #reservedTools}. */
    private final Set<ActorId> shovelKeepers = new HashSet<>();
    /** Who dug last in each village, so the dirt it still holds is stored when another takes the pit. */
    private final Map<String, ActorId> lastDigger = new HashMap<>();
    private java.util.function.ToIntBiFunction<ActorId, ItemKey> repairLoad = (actor, item) -> 0;

    /** Supplies the quantity in this worker's inventory assigned to a ground repair at another site. */
    void repairLoad(final java.util.function.ToIntBiFunction<ActorId, ItemKey> repairLoad) {
        this.repairLoad = java.util.Objects.requireNonNull(repairLoad);
    }
    /** Why each village last dug nothing at a check, said once while it stays the same; forgotten when a dig or a walk starts. */
    private final Map<String, String> idleSaid = new HashMap<>();
    private Supplier<Set<ActorId>> quarrySessions = Set::of;

    /**
     * @param sessions the miners at their quarry work between two steps, whom the host keeps from the pit
     *     ({@code VillagerQuarry#sessionActorIds}); named in the line that says why a village digs nothing
     */
    void quarrySessions(final Supplier<Set<ActorId>> sessions) {
        this.quarrySessions = Objects.requireNonNull(sessions, "sessions");
    }

    /**
     * @param navigation Core navigation, for the walk of a digger to a pit whose next cell is not loaded; before it is
     *     bound nobody is walked and such a pit waits for a resident to stand near
     */
    void navigation(final NavigationService navigation) {
        this.walks.navigation(navigation);
    }
    /** Villages told once that no additional pit is dug without Core's block log. */
    private final Set<String> noLogSaid = new HashSet<>();
    /** Far pits whose leaving was said, and villages whose lack of a site near their height was said. */
    private final Set<String> farSaid = new HashSet<>();
    private final Set<String> noSiteSaid = new HashSet<>();
    /** What each village's last fruitless look for a pit site found, said once while it stays the same. */
    private final Map<String, String> noFitSaid = new HashMap<>();
    /** Villages whose last deposit ended on a full chest, until one succeeds. */
    private final Set<String> chestsFull = new HashSet<>();
    /** Diggers already said to keep what they carry, until a deposit of theirs succeeds. */
    private final Set<ActorId> keepsSaid = new HashSet<>();
    private Asking asking;
    private long nextCheckTick = Long.MIN_VALUE;

    /**
     * Creates the owner and reads the stored pits.
     *
     * @param worldActions Core world actions, for the digging
     * @param inventory Core inventory, for the shovel, pickups and deposits
     * @param capabilities Core capabilities, whether breaking and pickup are available
     * @param outcomes step ends learned from Core events
     * @param catalog the villages' features, their chests among them
     * @param stock the villages' stock against their caps
     * @param sites chooses candidates from block reads
     * @param ground block reads in loaded chunks
     * @param store the pits' table, or null to keep them in memory only
     * @param survey Core's world survey, for who changed blocks near a site
     * @param walls each village's wall plan
     * @param keepClear each village's boxes to keep clear of, as {@code minX, minZ, maxX, maxZ}
     * @param release ends a worker's patrol or feature visit before its walk
     * @param clock wall clock for authorization expiry
     * @param logger plugin logger
     */
    public VillagerDirtPit(
        final WorldActionService worldActions,
        final InventoryService inventory,
        final CapabilityService capabilities,
        final VillagerWorkOutcomes outcomes,
        final VillagerVillageFeatureCatalog catalog,
        final VillagerStorehouseStock stock,
        final VillagerDirtPitSites sites,
        final VillagerQuarrySites.Ground ground,
        final VillagerDirtPitStore store,
        final WorldSurveyService survey,
        final Function<String, Optional<VillagerWallPlan>> walls,
        final Function<String, List<int[]>> keepClear,
        final Consumer<ActorId> release,
        final Supplier<Instant> clock,
        final Logger logger
    ) {
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.capabilities = Objects.requireNonNull(capabilities, "capabilities");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.stock = Objects.requireNonNull(stock, "stock");
        this.sites = Objects.requireNonNull(sites, "sites");
        this.ground = Objects.requireNonNull(ground, "ground");
        this.store = store;
        this.blockLog = new VillagerBlockLogAsk(Objects.requireNonNull(survey, "survey"));
        this.walls = Objects.requireNonNull(walls, "walls");
        this.keepClear = Objects.requireNonNull(keepClear, "keepClear");
        this.release = Objects.requireNonNull(release, "release");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
        if (store != null) {
            try {
                store.load().forEach((village, kept) -> this.pits.put(village, new ArrayList<>(kept)));
            } catch (IOException failure) {
                logger.warning("Dirt pits not read (" + failure.getMessage() + "); villages site theirs again.");
            }
        }
    }

    /**
     * Ends finished steps, follows each walk to a pit and a site's read, and, once a check is due, sites or digs in each
     * village.
     *
     * @param currentTick server tick
     * @param capture the capture every coordinator reads
     * @param alarmed villages whose alarm is up
     * @param busy residents another owner drives now
     */
    public void tick(final long currentTick, final VillagerResidentCapture capture, final Set<String> alarmed, final Set<ActorId> busy) {
        if (!capture.complete()) {
            this.suspendSurfaces();
            return;
        }
        if (this.surfaceSurveys != null) this.surfaceSurveys.admit(currentTick, capture.villages());
        for (Map.Entry<String, Step> entry : Map.copyOf(this.steps).entrySet()) {
            this.endStep(entry.getKey(), entry.getValue(), currentTick);
        }
        this.followWalks(currentTick, capture, alarmed);
        this.restUntil.values().removeIf(until -> until <= currentTick);
        this.refusedSites.values().removeIf(until -> until <= currentTick);
        this.answered(currentTick);
        if (currentTick < this.nextCheckTick) {
            return;
        }
        this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        this.workers.clear();
        this.shovelKeepers.clear();
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final String key = village.key();
            if (this.open(key).isPresent()) {
                // Whoever digs this pit as its trade keeps its shovel while a step runs, the pit rests or the chests are
                // at their cap, when it is not named a worker above.
                capture.residents().stream().filter(view -> view.villageKey().equals(key) && rank(view, capture) < 2)
                    .forEach(view -> this.shovelKeepers.add(view.actorId()));
            }
            if (this.steps.containsKey(key) || this.walks.walk(key).isPresent() || this.restUntil.containsKey(key)
                || alarmed.contains(key)) {
                continue;
            }
            // A pit far above or below the village is left as it is: nobody is sent to it (Minds, 2026-11-13).
            final Optional<VillagerDirtPitStore.Pit> open = this.open(key).filter(pit -> !far(village, pit));
            // Sand or gravel a repair waits on: a pit of that material is sited, unless the open one is one already or none
            // was found lately ("Dig them naturally").
            final Optional<ItemKey> called = this.wantedGround.apply(key)
                .filter(item -> currentTick >= this.noWantedGroundUntil.getOrDefault(key, Long.MIN_VALUE))
                .filter(item -> this.stock.accepts(key, village.world(), item, currentTick))
                .filter(item -> open.map(pit -> !VillagerDirtPitLayout.drop(pit.top()).equals(item.value())).orElse(true));
            if (called.isPresent() && this.asking == null) {
                // The open pit is worked on meanwhile; the new one, once sited, is the newest and is dug first.
                this.site(village, currentTick, capture, called.map(ItemKey::value));
            }
            // A sand pit is dug while the chests take sand; a dirt pit, and the siting of a new one, while they take dirt.
            final ItemKey dug = open.map(pit -> new ItemKey(VillagerDirtPitLayout.drop(pit.top()))).orElse(DIRT);
            final boolean short_ = this.stock.accepts(key, village.world(), dug, currentTick);
            this.open(key).filter(pit -> far(village, pit)).filter(pit -> this.farSaid.add(key + "|" + pit.number())).ifPresent(pit ->
                VillagerActivityLogger.plain(this.logger).info("Village " + key + " leaves its dirt pit at " + pit.x() + "," + pit.surfaceY() + "," + pit.z() + ": it lies "
                    + Math.abs(pit.surfaceY() - village.center().getBlockY()) + " blocks from the village's height y "
                    + village.center().getBlockY() + ", and nobody is sent that far for dirt."));
            // With a miner's replacement pending only a miner digs: the turn is not handed to whoever comes next.
            final boolean minerOnly = this.minerComing.test(key);
            final List<VillagerResidentView> able = capture.residents().stream()
                .filter(view -> view.villageKey().equals(key) && mayDig(view) && (!minerOnly || rank(view, capture) == 0)).toList();
            if (short_ && open.isPresent()) {
                // The shovel is wanted by whoever digs as its trade, free or not, so the wish does not come and go with the digger.
                digger(able.stream().filter(view -> rank(view, capture) < 2).toList(), capture)
                    .ifPresent(view -> this.workers.add(view.actorId()));
            }
            // Whoever dug last keeps the turn while it is free and the village is short ("Keep the turn":
            // "The digger at the pit keeps digging until it carries 16 dirt, another job takes it, or the village no longer
            // needs dirt; then it stores all of it in one trip"). Live that morning a new digger was chosen after every
            // block, and the one leaving carried one to three blocks the long way to the chest.
            final Optional<VillagerResidentView> keeps = short_ && open.isPresent()
                ? Optional.ofNullable(this.lastDigger.get(key)).flatMap(last -> able.stream().filter(view -> view.actorId().equals(last)).findFirst())
                    .filter(view -> !busy.contains(view.actorId()) && this.available(view.actorId()))
                : Optional.empty();
            final Optional<VillagerResidentView> free = keeps.or(() -> digger(able.stream()
                .filter(view -> !busy.contains(view.actorId()) && this.available(view.actorId())).toList(), capture));
            // Whoever dug last stores the dirt it still holds when the pit passes to another, so none stays in a pocket.
            final Optional<VillagerResidentView> holder = Optional.ofNullable(this.lastDigger.get(key))
                .filter(last -> free.map(view -> !view.actorId().equals(last)).orElse(true))
                .flatMap(last -> able.stream().filter(view -> view.actorId().equals(last)).findFirst())
                .filter(view -> !busy.contains(view.actorId()) && this.available(view.actorId()));
            if (holder.isPresent()) {
                final int held = this.spare(holder.orElseThrow());
                if (held > 0 && this.deposit(key, holder.orElseThrow(), currentTick)) {
                    continue;
                }
                if (held <= 0) {
                    this.lastDigger.remove(key);
                }
            }
            if (free.isPresent()) {
                final int spare = this.spare(free.orElseThrow());
                if ((spare >= DEPOSIT_THRESHOLD || spare > 0 && (!short_ || open.isEmpty()))
                    && this.deposit(key, free.orElseThrow(), currentTick)) {
                    continue;
                }
            }
            if (!short_) {
                this.idle(key, dug, this.stock.whole(key, village.world(), currentTick) ? "its chests are not short of it"
                    : "not every chest of the village is read, so what they hold is not known");
                continue;
            }
            if (open.isEmpty()) {
                this.site(village, currentTick, capture, Optional.empty());
                if ((this.asking == null || !this.asking.village().equals(key)) && this.open(key).filter(pit -> !far(village, pit)).isEmpty()) {
                    this.idle(key, dug, "it has no pit near its height and has found no site for one");
                }
                continue;
            }
            if (free.isEmpty()) {
                this.idle(key, dug, this.nobody(able, capture, busy, minerOnly));
            }
            free.ifPresent(view -> {
                this.lastDigger.put(key, view.actorId());
                this.dig(key, view, open.orElseThrow(), currentTick);
            });
        }
    }

    /**
     * Says why a village digs nothing at this check, once until the reason changes or a dig or a walk starts. Live 2026-11-29 on
     * the test server: Stonefield, 171 dirt short for its craters, dug nothing for 1 h 56 min and no line said why; the host
     * keeps a miner at its quarry work from the pit, and {@link VillagerStorehouseStock#accepts} answers "not short"
     * while a chest is not read, and neither was logged.
     */
    private void idle(final String key, final ItemKey item, final String why) {
        if (!why.equals(this.idleSaid.put(key, why))) {
            this.logger.info("Village " + key + " digs no " + item.value() + ": " + why + ".");
        }
    }

    /** Why none of a village's residents digs now, for {@link #idle}. */
    private String nobody(
        final List<VillagerResidentView> able, final VillagerResidentCapture capture, final Set<ActorId> busy, final boolean minerOnly
    ) {
        // With a miner's replacement pending only a miner digs, so the others are not in the list at all.
        final String only = minerOnly ? "a miner's replacement is on its way, so only a miner digs, and " : "";
        if (able.isEmpty()) {
            return only + (minerOnly ? "no miner" : "none of its residents who may dig") + " is awake and off duty";
        }
        final Set<ActorId> sessions = this.quarrySessions.get();
        final Optional<VillagerResidentView> atQuarry = able.stream()
            .filter(view -> rank(view, capture) < 2 && sessions.contains(view.actorId())).findFirst();
        if (atQuarry.isPresent()) {
            return only + (rank(atQuarry.orElseThrow(), capture) == 0 ? "its miner " : "its stand-in miner ")
                + atQuarry.orElseThrow().resident().identityName() + " is at its quarry work"
                + (minerOnly ? "" : " and no other resident is free");
        }
        return only + (able.stream().allMatch(view -> busy.contains(view.actorId()))
            ? "other work or another owner has each of its residents who may dig"
            : "its free residents are without Core's block breaking or pickup");
    }

    /** Whether a resident may dig at all: awake in its active day, off duty, standing somewhere, and no guard. */
    private static boolean mayDig(final VillagerResidentView view) {
        return view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty() && view.position() != null
            && !VillagerRolePolicyCatalog.isGuardRole(view.professionId());
    }

    /** A digger's rank: 0 the miner, 1 the quarry's stand-in, 2 anyone else. */
    private static int rank(final VillagerResidentView view, final VillagerResidentCapture capture) {
        return "miner".equals(view.professionId()) ? 0 : VillagerQuarry.standInMiner(view, capture) ? 1 : 2;
    }

    /**
     * Picks a village's digger among its free residents: its miner first, then the quarry's stand-in
     * ({@link VillagerQuarry#standInMiner}), then any other, since digging dirt takes no skill and a
     * stand-in is also its village's crafter and builder (live 2026-11-11 on the test server: one dug two cells
     * in fourteen minutes); within a rank the lowest actor id, so the choice is stable. One digger a
     * village at a time, as the pit lies outside the defended area (Minds, 2026-11-11).
     *
     * @param free the village's residents to pick among
     * @param capture the capture, for the stand-in rule
     * @return the digger, empty when the list is
     */
    static Optional<VillagerResidentView> digger(final List<VillagerResidentView> free, final VillagerResidentCapture capture) {
        return free.stream().min(Comparator
            .<VillagerResidentView>comparingInt(view -> rank(view, capture))
            .thenComparing(view -> view.actorId().toString()));
    }

    /** @return workers whose step runs in Core, and diggers a walk to their village's pit carries */
    public Set<ActorId> activeActorIds() {
        return java.util.stream.Stream.concat(this.steps.values().stream().map(Step::worker), this.walks.actors().stream())
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /**
     * Ends a worker's step because another owner, such as a conversation hold, now has it. Its dig,
     * pickup or deposit is cancelled in Core and ends now, the pit's progress unchanged; a step Core
     * already commits or reported ended is left to finish with nothing submitted after it. Its walk to
     * the pit is cancelled in Core and forgotten, and the pit does not rest for it.
     *
     * @param actorId the worker
     * @param currentTick server tick
     * @return true when a step or a walk was ended or set to end
     */
    public boolean preempt(final ActorId actorId, final long currentTick) {
        final Optional<String> walked = this.walks.villageOf(actorId);
        if (walked.isPresent()) {
            this.walks.release(walked.orElseThrow());
            this.logger.info("Dirt pit walk in village " + walked.orElseThrow() + " cut short: another owner has its worker.");
            return true;
        }
        final Optional<Map.Entry<String, Step>> found = this.steps.entrySet().stream()
            .filter(entry -> entry.getValue().worker().equals(actorId) && !entry.getValue().preempted())
            .findFirst();
        if (found.isEmpty()) {
            return false;
        }
        final String key = found.orElseThrow().getKey();
        final Step step = found.orElseThrow().getValue();
        final boolean finishing = this.outcomes.outcome(step.request()).isPresent() || !switch (step.stage()) {
            case BREAK -> VillagerCoreCancels.worldAction(this.worldActions, step.request());
            case PICKUP -> VillagerCoreCancels.pickup(this.inventory, step.request());
            case DEPOSIT -> VillagerCoreCancels.transfer(this.inventory, step.request());
        };
        if (finishing) {
            this.steps.put(key, step.preempt());
        } else {
            this.outcomes.forget(step.request());
            this.steps.remove(key);
        }
        this.logger.info("Dirt pit " + step.stage().name().toLowerCase(java.util.Locale.ROOT) + " in village " + key
            + " cut short: another owner has its worker" + (finishing ? "; Core finishes the step first." : "."));
        return true;
    }

    /**
     * Reports a pit worker's want of a shovel from one current read of available quantities.
     * An unreadable bag leaves the want in place.
     *
     * @param actorId a resident
     * @return a want for a shovel while it digs a pit under way and carries none, else empty: dirt
     *     comes up by hand, so a shovel only speeds the work
     */
    public List<VillagerWish> wishes(final ActorId actorId) {
        if (!this.workers.contains(actorId)) {
            return List.of();
        }
        final Map<ItemKey, Integer> available = this.inventory.aggregateCounts(actorId).value().orElse(Map.of());
        if (SHOVELS.stream().anyMatch(shovel -> available.getOrDefault(shovel, 0) > 0)) {
            return List.of();
        }
        return List.of(new VillagerWish(VillagerWishKind.WANT, VillagerWishPurpose.TOOL, SHOVELS, 1, 0,
            "a pit digger wants a shovel"));
    }

    /**
     * The shovel a pit's own digger holds for it: the one it takes in hand to dig, which it neither sells, pays with,
     * gives away nor stores while its village has a pit to dig. The shovel is only a want of the pit and no role's
     * tool, so by its role a digger's shovel would be all spare (live 2026-11-29 on the test server: Stonefield's only miner,
     * who also digs its dirt pit, paid for a stone pickaxe with his wooden shovel at 20:39:31, bought one back, and
     * paid with it again at 21:58:07).
     *
     * @param actorId a resident
     * @return that shovel, or none for anyone but a miner or the stand-in of a village with a pit not dug out, as the
     *     last check saw it, or one carrying none
     */
    Set<ItemKey> reservedTools(final ActorId actorId) {
        if (!this.shovelKeepers.contains(actorId)) {
            return Set.of();
        }
        final Map<ItemKey, Integer> carried = this.inventory.aggregateCounts(actorId).value().orElse(Map.of());
        return SHOVELS.stream().filter(shovel -> carried.getOrDefault(shovel, 0) > 0).reduce((first, better) -> better)
            .map(Set::of).orElse(Set.of());
    }

    /**
     * Reports whether a block lies in one of a village's pits, which is never damage to mend.
     *
     * @param villageKey village cluster key
     * @param x block x
     * @param y block y
     * @param z block z
     * @return true inside a pit's square, spent or not
     */
    public boolean contains(final String villageKey, final int x, final int y, final int z) {
        return this.pits.getOrDefault(villageKey, List.of()).stream()
            .anyMatch(pit -> VillagerDirtPitLayout.contains(pit.x(), pit.surfaceY(), pit.z(), x, y, z));
    }

    /** @return every village's pits by village key, in the order sited */
    public Map<String, List<VillagerDirtPitStore.Pit>> pits() {
        final Map<String, List<VillagerDirtPitStore.Pit>> copy = new LinkedHashMap<>();
        this.pits.forEach((village, kept) -> copy.put(village, List.copyOf(kept)));
        return copy;
    }

    /**
     * Describes every pit, for the operator's plan command.
     *
     * @param label a village's key as the operator's lists print it
     * @return one line a pit
     */
    public List<String> lines(final Function<String, String> label) {
        final List<String> lines = new ArrayList<>();
        this.pits.forEach((village, kept) -> kept.forEach(pit -> lines.add(label.apply(village) + ": dirt pit at " + pit.x() + ","
            + pit.surfaceY() + "," + pit.z() + ", " + pit.next() + " of " + VillagerDirtPitLayout.size() + " cells done (dug or passed over)"
            + (pit.spent() ? ", spent" : ""))));
        return lines;
    }

    /**
     * Forgets running steps, the site being asked about, rests and what was last said of an idle pit or a walk, and cancels
     * every walk to a pit in Core; pits and their progress stay.
     */
    public void stop() {
        this.suspendSurfaces();
        this.steps.values().forEach(step -> this.outcomes.forget(step.request()));
        this.steps.clear();
        this.walks.stop();
        this.walkSaid.clear();
        this.restUntil.clear();
        this.sitingAt.clear();
        this.cellFailures.clear();
        this.lastDigger.clear();
        this.workers.clear();
        this.idleSaid.clear();
        this.shovelKeepers.clear();
        this.asking = null;
        this.nextCheckTick = Long.MIN_VALUE;
    }

    /** @param minerComing whether a village (by key) has a miner's replacement pending, so that no stand-in digs meanwhile */
    public void holdStandIns(final java.util.function.Predicate<String> minerComing) {
        this.minerComing = Objects.requireNonNull(minerComing, "minerComing");
    }

    private java.util.function.Predicate<String> minerComing = village -> false;
    /** The material other than dirt a village's repairs wait on, sand or gravel, that a pit of its own is sited for. */
    private java.util.function.Function<String, Optional<ItemKey>> wantedGround = village -> Optional.empty();
    /** Until when a village found no ground of its wanted material, so it digs dirt meanwhile. */
    private final Map<String, Long> noWantedGroundUntil = new HashMap<>();

    /**
     * Sets what material a village's repairs wait on that a pit of its own may give (in the question
     * dialog: sand and gravel "Dig them naturally" from the nearest natural deposit, like the dirt pit): while its chests
     * take it and its open pit is of another kind, it sites a pit topped by that material alone.
     *
     * @param wanted sand or gravel the village waits on, by village key; empty for none
     */
    public void wantedGround(final java.util.function.Function<String, Optional<ItemKey>> wanted) {
        this.wantedGround = Objects.requireNonNull(wanted, "wanted");
    }

    private Optional<VillagerDirtPitStore.Pit> open(final String key) {
        final List<VillagerDirtPitStore.Pit> unspent = this.pits.getOrDefault(key, List.of()).stream().filter(pit -> !pit.spent()).toList();
        // The newest: a pit sited near home after a far one was left comes after it.
        return unspent.isEmpty() ? Optional.empty() : Optional.of(unspent.getLast());
    }

    /**
     * Whether a pit lies more than {@link VillagerFarmSites#MAX_CLIMB} above or below its village's middle (live
     * 2026-11-13: a hill village's pit lay sixty-six blocks down its slope, and two of its people died there).
     */
    private static boolean far(final VillagerResidentCapture.Village village, final VillagerDirtPitStore.Pit pit) {
        return Math.abs(pit.surfaceY() - village.center().getBlockY()) > ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB;
    }

    /** Looks for a site and asks Core who was active there; one village is asked about at a time. */
    private void site(final VillagerResidentCapture.Village village, final long currentTick, final VillagerResidentCapture capture,
        final Optional<String> material) {
        final String key = village.key();
        final List<VillagerDirtPitStore.Pit> dug = this.pits.getOrDefault(key, List.of());
        if (this.asking != null || currentTick < this.sitingAt.getOrDefault(key, Long.MIN_VALUE)) {
            return;
        }
        this.sitingAt.put(key, currentTick + SITING_PERIOD_TICKS);
        final List<VillagerDefendedArea> defended = capture.villages().values().stream().map(VillagerResidentCapture.Village::defendedArea).toList();
        final VillagerDirtPitSites.Choice choice = this.sites.choose(
            village.world(), village.center().getBlockX(), village.center().getBlockZ(), village.defendedArea().radiusBlocks(),
            this.walls.apply(key), new VillagerDirtPitSites.Around(defended, this.keepClear.apply(key), dug, this.refusedSites.keySet()),
            this.surfaceSurveys, key, currentTick, material
        );
        if (choice.refused().isPresent()) {
            this.refusedSites.put(choice.refused().orElseThrow(), currentTick + REFUSED_SITE_TICKS);
            this.logger.info("Village " + key + " takes no dirt pit site beside something made: " + choice.why().orElse("unknown") + ".");
            return;
        }
        if (choice.site().isEmpty()) {
            if (material.isPresent() && choice.why().isPresent() && choice.unread() == 0) {
                // No ground of that material near: dirt is dug meanwhile, and the material is looked for again later. A look
                // with candidates still unread is not that: their reads are queued and the next look, a siting period on,
                // sees them (live on the test server 2026-12-03 Stonefield's one sand look read 4 of 164 and then waited a day).
                this.noWantedGroundUntil.put(key, currentTick + REFUSED_SITE_TICKS);
            }
            choice.why().filter(why -> !why.equals(this.noFitSaid.put(key, why))).ifPresent(why ->
                VillagerActivityLogger.plain(this.logger).info("Village " + key + " finds no " + material.map(item -> item + " ").orElse("")
                    + "pit site this look: " + why + "."));
            return;
        }
        this.noFitSaid.remove(key);
        final int[] site = choice.site().orElseThrow();
        if (Math.abs(site[1] - village.center().getBlockY()) > ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB) {
            // Too far above or below: passed over like a refused site, so the next look tries the next place; a village
            // whose ground near its height holds no pit digs none, and says so once.
            this.refusedSites.put(VillagerDirtPitSites.key(village.world(), site[0], site[2]), currentTick + REFUSED_SITE_TICKS);
            if (this.noSiteSaid.add(key)) {
                VillagerActivityLogger.plain(this.logger).info("Village " + key + " takes no dirt pit site at " + site[0] + "," + site[1] + "," + site[2] + ": it lies "
                    + Math.abs(site[1] - village.center().getBlockY()) + " blocks from the village's height y " + village.center().getBlockY()
                    + ". It digs dirt only within " + ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB
                    + " blocks of its height and none until it finds ground for a pit there.");
            }
            return;
        }
        this.noSiteSaid.remove(key);
        final int middle = VillagerDirtPitLayout.SIDE / 2;
        final boolean requiresClearLog = dug.stream().filter(pit -> !far(village, pit))
            .limit(SITES_BEFORE_REQUIRED_LOG).count() == SITES_BEFORE_REQUIRED_LOG;
        this.asking = new Asking(key, village.world(), site, choice.top(),
            this.blockLog.ask(VillagerWorldPositions.blockCenter(village.world(), site[0] + middle, site[1], site[2] + middle)), requiresClearLog);
        this.answered(currentTick);
    }

    /** Asks Core's block log about the site under question, or follows the ask already made ({@link VillagerBlockLogAsk}). */
    private void answered(final long currentTick) {
        if (this.asking == null) {
            return;
        }
        final VillagerBlockLogAsk.Result said = this.blockLog.follow(this.asking.ask(), currentTick);
        switch (said.answer()) {
            case WAITING -> { }
            case PLAYERS -> {
                final int[] site = this.asking.site();
                this.refusedSites.put(VillagerDirtPitSites.key(this.asking.world(), site[0], site[2]), currentTick + REFUSED_SITE_TICKS);
                this.logger.info("Village " + this.asking.village() + " takes no dirt pit site at " + site[0] + "," + site[1] + "," + site[2]
                    + ": " + said.player().orElse("a player") + " changed blocks within " + VillagerBlockLogAsk.RADIUS_BLOCKS
                    + " blocks of it in the last " + VillagerBlockLogAsk.AGE.toDays() + " days.");
                this.asking = null;
            }
            // Core cannot read its block log here, or gave no answer: the block reads passed, so an ordinary pit's site is
            // taken; an additional pit is not, with no block log to say nobody built there (Minds, as director, 2026-11-15).
            case NO_ANSWER -> this.unasked(this.asking, false, said.why(), currentTick);
            case CLEAR -> this.unasked(this.asking, true, said.why(), currentTick);
            default -> throw new IllegalStateException();
        }
    }

    /**
     * Takes a site whose block log said nobody built near it, or could not say: an ordinary pit's is taken, the block reads
     * having passed; an additional pit's only on the log's own answer, and otherwise is passed over a day, said once.
     */
    private void unasked(final Asking asked, final boolean logAnswered, final String why, final long currentTick) {
        if (asked.requiresClearLog() && !logAnswered) {
            final int[] site = asked.site();
            this.refusedSites.put(VillagerDirtPitSites.key(asked.world(), site[0], site[2]), currentTick + REFUSED_SITE_TICKS);
            this.asking = null;
            if (this.noLogSaid.add(asked.village())) {
                this.logger.info("Village " + asked.village() + " leaves this additional pit site alone: " + why + ", and without it nothing says nobody built"
                    + " there.");
            }
            return;
        }
        this.noLogSaid.remove(asked.village());
        this.begin(asked, why);
    }

    private void begin(final Asking asked, final String why) {
        final int[] site = asked.site();
        final List<VillagerDirtPitStore.Pit> dug = this.pits.computeIfAbsent(asked.village(), ignored -> new ArrayList<>());
        final VillagerDirtPitStore.Pit pit = new VillagerDirtPitStore.Pit(dug.size(), asked.world().getUID(), site[0], site[2], site[1], 0, 0,
            false, asked.top());
        dug.add(pit);
        this.save(asked.village(), pit);
        this.asking = null;
        this.logger.info("Village " + asked.village() + (pit.dirt() ? " dirt pit " : " sand pit (no dirt ground near it) ") + (pit.number() + 1)
            + " at " + site[0] + "," + site[1] + "," + site[2] + (pit.dirt() ? "" : ", topped by " + pit.top()) + " (" + why + ").");
    }

    /** How many of the things a pit yields a resident carries and can spare. */
    private int spare(final VillagerResidentView view) {
        final Map<ItemKey, Integer> carried = this.carried(view.actorId());
        return STORED.stream().mapToInt(item -> this.spare(view, carried, item)).sum();
    }

    /** Real surplus after the digger's personal needs and assigned repair cargo are retained. */
    private int spare(final VillagerResidentView view, final Map<ItemKey, Integer> carried, final ItemKey item) {
        return Math.max(0, VillagerNeedsPolicy.spare(view.professionId(), carried, item)
            - this.repairLoad.applyAsInt(view.actorId(), item));
    }

    /**
     * What digging a pit cell leaves, empty for a cell that is passed: dirt for the dirt kinds; for
     * sand, gravel, clay and other soil, dug by hand, their own drop; for stone and ore only when the
     * digger carries a pickaxe good enough (collect all block types).
     */
    static Optional<ItemKey> yields(final String block, final int pickaxeTier) {
        if (VillagerDirtPitLayout.dirt(block)) {
            return Optional.of(DIRT);
        }
        final VillagerMineBlocks.Kind kind = VillagerMineBlocks.kind(block);
        final boolean dug = kind == VillagerMineBlocks.Kind.SOIL
            || (kind == VillagerMineBlocks.Kind.STONE || kind == VillagerMineBlocks.Kind.ORE)
                && pickaxeTier >= VillagerMineBlocks.tier(block);
        return dug ? VillagerMineBlocks.drop(block) : Optional.empty();
    }

    /** Passes the cells that need no dig and breaks the next that holds something the digger can take. */
    private void dig(final String key, final VillagerResidentView worker, final VillagerDirtPitStore.Pit pit, final long currentTick) {
        final List<VillagerDirtPitLayout.Cell> cells = VillagerDirtPitLayout.cells(pit.x(), pit.surfaceY(), pit.z());
        VillagerDirtPitStore.Pit now = pit;
        final int pickaxe = VillagerMineBlocks.pickaxeTier(this.carried(worker.actorId()));
        while (!now.spent()) {
            final VillagerDirtPitLayout.Cell cell = cells.get(now.next());
            final Optional<String> block = this.ground.key(worker.world(), cell.x(), cell.y(), cell.z());
            if (block.isEmpty()) {
                // The cell's chunk is not loaded: the digger is walked to the pit, and where nobody can be the pit waits.
                if (!this.walkToPit(key, worker, now, cell, currentTick)) {
                    this.idle(key, new ItemKey(VillagerDirtPitLayout.drop(now.top())),
                        "its pit's next cell at " + cell.x() + "," + cell.y() + "," + cell.z() + " is not loaded");
                }
                break;
            }
            final Optional<ItemKey> drop = yields(block.orElseThrow(), pickaxe);
            if (drop.isPresent()) {
                this.replace(key, now);
                this.breakCell(key, worker, now, cell, block.orElseThrow(), drop.orElseThrow(), currentTick);
                return;
            }
            // Open already, or something this digger cannot take (stone without a pickaxe, a made block), which is left.
            now = this.advanced(key, now, false);
        }
        this.replace(key, now);
    }

    /**
     * Asks Core to walk the chosen digger to a pit whose next cell is not loaded. Live 2026-11-30 on the test server: nothing
     * walked a digger there, so a pit 50 to 90 blocks from its houses was dug only while a resident happened to stand
     * near ("Village ... digs no minecraft:dirt: its pit's next cell at 708,74,-1077 is not loaded.", 142 such lines in
     * two hours). A walk Core refuses rests the pit as a refused dig does, said once for each change of Core's code.
     *
     * @return false when nobody can be walked, no navigation service being bound: the village then says its pit waits
     */
    private boolean walkToPit(
        final String key, final VillagerResidentView worker, final VillagerDirtPitStore.Pit pit, final VillagerDirtPitLayout.Cell cell,
        final long currentTick
    ) {
        if (!this.walks.bound()) {
            return false;
        }
        this.release.accept(worker.actorId());
        final ApiResult<NavigationRequestId> submitted = this.walks.start(key, worker, pit, cell, currentTick);
        final String name = worker.resident().identityName();
        if (submitted.value().isEmpty()) {
            this.restUntil.put(key, currentTick + AFTER_FAILURE_TICKS);
            final String why = "Core refused " + submitted.code();
            if (!why.equals(this.walkSaid.put(key, why))) {
                this.logger.info("Digger " + name + "'s walk to its village's dirt pit at " + at(pit) + " waits: " + why + ".");
            }
            return true;
        }
        this.idleSaid.remove(key);
        this.logger.info("Digger " + name + " walks to its village's dirt pit at " + at(pit) + ", whose next cell at " + cell.x() + ","
            + cell.y() + "," + cell.z() + " is not loaded (actor=" + worker.actorId() + " walk=" + submitted.value().orElseThrow().value()
            + ").");
        return true;
    }

    /**
     * Follows each village's walk to its pit. A walk whose digger is gone or may no longer dig, or whose village is among
     * the alarmed, where the pit starts nothing (an alarm, or an errand the host holds after a death), is cancelled in
     * Core and nothing rests, the pit not being at fault; an arrival is followed by the dig ({@link #arrived}); any other
     * end rests the pit ({@link #walkFailed}).
     */
    private void followWalks(final long currentTick, final VillagerResidentCapture capture, final Set<String> alarmed) {
        for (String key : this.walks.villages()) {
            final VillagerDirtPitWalks.Walk walk = this.walks.walk(key).orElseThrow();
            final VillagerResidentView view = capture.byActor(walk.digger()).orElse(null);
            final String cut = view == null ? "its digger is gone" : !mayDig(view) ? "its digger is no longer awake and off duty"
                : alarmed.contains(key) ? "its village's alarm is up or its errand is held" : null;
            if (cut != null) {
                this.walks.release(key);
                this.logger.info("Dirt pit walk in village " + key + " cut short: " + cut + ".");
                continue;
            }
            final VillagerDirtPitWalks.Result end = this.walks.follow(key, currentTick);
            if (end.state() == VillagerDirtPitWalks.State.ARRIVED) {
                this.arrived(key, view, walk, capture, currentTick);
            } else if (end.state() == VillagerDirtPitWalks.State.FAILED) {
                this.walkFailed(key, walk, end.why(), currentTick);
            }
        }
    }

    /**
     * Has the digger that arrived at its village's pit dig on this pass, as a pickup follows its break: nobody else drove
     * it while it walked, and at the next check another owner may have it. It digs only if its village still digs there
     * by the check's own conditions; otherwise the next check decides. An arrival that left the cell not loaded rests
     * the pit.
     */
    private void arrived(
        final String key, final VillagerResidentView view, final VillagerDirtPitWalks.Walk walk, final VillagerResidentCapture capture,
        final long currentTick
    ) {
        final VillagerDirtPitLayout.Cell cell = walk.cell();
        if (this.ground.key(view.world(), cell.x(), cell.y(), cell.z()).isEmpty()) {
            this.walkFailed(key, walk, "it arrived and the pit's next cell at " + cell.x() + "," + cell.y() + "," + cell.z()
                + " is still not loaded", currentTick);
            return;
        }
        this.walkSaid.remove(key);
        final VillagerResidentCapture.Village village = capture.villages().get(key);
        final Optional<VillagerDirtPitStore.Pit> open = this.open(key)
            .filter(pit -> village != null && pit.number() == walk.pit().number() && !far(village, pit));
        if (open.isPresent()
            && this.stock.accepts(key, village.world(), new ItemKey(VillagerDirtPitLayout.drop(open.orElseThrow().top())), currentTick)
            && (!this.minerComing.test(key) || rank(view, capture) == 0) && this.available(view.actorId())) {
            this.dig(key, view, open.orElseThrow(), currentTick);
        }
    }

    /** Rests the pit after a walk that did not get its digger to a loaded cell, and says why once for each change of reason. */
    private void walkFailed(final String key, final VillagerDirtPitWalks.Walk walk, final String why, final long currentTick) {
        this.restUntil.put(key, currentTick + AFTER_WALK_TICKS);
        if (!why.equals(this.walkSaid.put(key, why))) {
            this.logger.info("Digger " + walk.name() + "'s walk to its village's dirt pit at " + at(walk.pit()) + " did not get it there: "
                + why + "; the pit rests " + AFTER_WALK_TICKS / 20L + " s before a walk goes there again.");
        }
    }

    private static String at(final VillagerDirtPitStore.Pit pit) {
        return pit.x() + "," + pit.surfaceY() + "," + pit.z();
    }

    private void breakCell(
        final String key, final VillagerResidentView worker, final VillagerDirtPitStore.Pit pit, final VillagerDirtPitLayout.Cell cell,
        final String block, final ItemKey drop, final long currentTick
    ) {
        final Map<ItemKey, Integer> carried = this.carried(worker.actorId());
        if (VillagerMineBlocks.tier(block) > 0) {
            carried.keySet().stream().filter(item -> item.value().endsWith("_pickaxe") && carried.get(item) > 0)
                .max(Comparator.comparingInt(item -> VillagerMineBlocks.pickaxeTier(Map.of(item, 1))))
                .ifPresent(pickaxe -> this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, worker.actorId(), Optional.of(pickaxe)));
        } else {
            SHOVELS.stream().filter(shovel -> carried.getOrDefault(shovel, 0) > 0).reduce((first, better) -> better)
                .ifPresent(shovel -> this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, worker.actorId(), Optional.of(shovel)));
        }
        this.release.accept(worker.actorId());
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()), worker.actorId(), WorldActionKind.BREAK_BLOCK,
            VillagerWorldPositions.blockCenter(worker.world(), cell.x(), cell.y(), cell.z()), Optional.empty(), block,
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, worker.resident().owner().ownerKey(),
                Set.of(WorldActionKind.BREAK_BLOCK), PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)),
            VillagerMutations.forAction(WorldActionKind.BREAK_BLOCK, block), true,
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()
        ).withTrackedBreakDrops());
        final String what = "Digger " + worker.resident().identityName() + " digs " + block + " at " + cell.x() + "," + cell.y() + ","
            + cell.z() + " (dirt pit, layer " + (cell.layer() + 1) + ")";
        if (submitted.value().isEmpty()) {
            this.restUntil.put(key, currentTick + AFTER_FAILURE_TICKS);
            final boolean passed = VillagerQuarry.CELL_REFUSALS.contains(submitted.code());
            if (passed) {
                this.replace(key, this.advanced(key, pit, false));
            }
            this.logger.info(what + " refused: " + submitted.code() + (passed ? "; the cell is passed" : "") + ".");
            return;
        }
        final UUID request = submitted.value().orElseThrow().value();
        this.outcomes.watch(request);
        this.idleSaid.remove(key);
        this.steps.put(key, new Step(worker.actorId(), worker.world(), request, Stage.BREAK, cell, drop, null, currentTick, false));
        this.logger.info(what + " (actor=" + worker.actorId() + " break=" + request + ").");
    }

    /**
     * Stores the first of the pit's yields the worker can spare, all of it: a cap stops the digging,
     * not the storing. False when it has none to store or no chest is left to try;
     * when that is because the chests are full, one warning says the digger keeps what it carries.
     */
    private boolean deposit(final String key, final VillagerResidentView worker, final long currentTick) {
        final Map<ItemKey, Integer> held = this.carried(worker.actorId());
        final Optional<ItemKey> stored = STORED.stream()
            .filter(item -> this.spare(worker, held, item) > 0).findFirst();
        if (stored.isEmpty()) {
            return false;
        }
        final ItemKey item = stored.orElseThrow();
        final int amount = this.spare(worker, held, item);
        final Optional<VillagerVillageFeatureCatalog.Feature> chest = this.catalog.features(key, VillagerVillageFeatureKind.STORAGE).stream()
            .filter(found -> found.worldId().equals(worker.world().getUID()) && !this.catalog.passedOver(found))
            .min(Comparator.comparingDouble(found -> found.target().distanceSquared(worker.position())));
        if (chest.isEmpty()) {
            if (this.chestsFull.contains(key) && this.keepsSaid.add(worker.actorId())) {
                this.logger.warning("Digger " + worker.resident().identityName() + " keeps what it carries: no chest of village " + key
                    + " has room.");
            }
            return false;
        }
        this.release.accept(worker.actorId());
        final VillagerVillageFeatureCatalog.Feature found = chest.orElseThrow();
        final ApiResult<ContainerTransferRequestId> submitted = this.inventory.submitContainerTransfer(new ContainerTransferRequest(
            VillagerOwnership.PLUGIN_KEY, worker.actorId(),
            VillagerWorldPositions.blockCenter(worker.world(), found.x(), found.y(), found.z()),
            ContainerTransferDirection.DEPOSIT, item, amount,
            java.util.Optional.empty(), java.util.Optional.empty(), java.util.Optional.empty()
        ));
        // Core walks the body to the chest and moves the goods only there: this is the asking, not the storing (live
        // 2026-11-15, 22:49:56: "Digger Leon stores minecraft:dirt x2" while he stood trapped 140 blocks from the chest).
        final String goods = item.value() + " x" + amount + " at " + found.x() + "," + found.y() + "," + found.z();
        final String what = "Digger " + worker.resident().identityName() + " goes to store " + goods;
        if (submitted.value().isEmpty()) {
            final boolean passed = VillagerQuarry.NO_STANDPOINT.equals(submitted.code());
            if (passed) {
                // A chest with no place to stand by it is passed over a while, as a chest not reached is.
                this.catalog.unreachable(found);
            }
            this.restUntil.put(key, currentTick + AFTER_FAILURE_TICKS);
            this.logger.info(what + " refused: " + submitted.code() + (passed ? "; the chest is passed over a while" : "") + ".");
            return true;
        }
        this.depositChest.put(key, found);
        this.storing.put(key, "Digger " + worker.resident().identityName() + " stored " + goods);
        this.outcomes.watch(submitted.value().orElseThrow().value());
        this.steps.put(key, new Step(worker.actorId(), worker.world(), submitted.value().orElseThrow().value(), Stage.DEPOSIT, null,
            null, null, currentTick, false));
        this.logger.info(what + " (" + submitted.value().orElseThrow().value() + ").");
        return true;
    }

    private void endStep(final String key, final Step step, final long currentTick) {
        final Optional<VillagerWorkOutcomes.Outcome> outcome = this.outcomes.outcome(step.request());
        if (outcome.isEmpty() && currentTick < step.startedTick() + STEP_TIMEOUT_TICKS) {
            return;
        }
        this.outcomes.forget(step.request());
        this.steps.remove(key);
        final boolean completed = outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false);
        final String code = outcome.map(VillagerWorkOutcomes.Outcome::code).orElse("timed_out");
        if (step.preempted() && !completed) {
            // Cut short by another owner, not by the cell or chest: nothing is passed, rested, or marked.
            return;
        }
        if (step.stage() == Stage.BREAK) {
            this.finishBreak(key, step, completed, code, currentTick);
            return;
        }
        if (step.stage() == Stage.PICKUP && !step.preempted() && outcome.isPresent()
            && this.pickNext(key, step.worker(), step.world(), step.remaining(), currentTick)) {
            return;
        }
        final String stored = step.stage() == Stage.DEPOSIT ? this.storing.remove(key) : null;
        if (step.stage() == Stage.DEPOSIT && completed) {
            if (stored != null) {
                this.logger.info(stored + ".");
            }
            this.chestsFull.remove(key);
            this.keepsSaid.remove(step.worker());
        }
        if (!completed) {
            final boolean full = code.contains(VillagerQuarry.CONTAINER_FULL);
            if (step.stage() == Stage.DEPOSIT && this.depositChest.containsKey(key) && (full || VillagerStorehouse.approachEnded(code))) {
                // A chest not reached, or full, is passed over for a while; the next deposit takes another.
                this.catalog.unreachable(this.depositChest.get(key));
                if (full) {
                    this.chestsFull.add(key);
                }
            }
            this.restUntil.put(key, currentTick + AFTER_FAILURE_TICKS);
            this.logger.info("Dirt pit " + step.stage().name().toLowerCase(java.util.Locale.ROOT) + " in village " + key
                + " ended without success: " + code + ".");
        }
    }

    private void finishBreak(final String key, final Step step, final boolean completed, final String code, final long currentTick) {
        final VillagerDirtPitLayout.Cell cell = step.cell();
        final Optional<VillagerDirtPitStore.Pit> open = this.open(key);
        if (open.isEmpty()) {
            return;
        }
        final String at = key + "|" + cell.x() + "," + cell.y() + "," + cell.z();
        if (!completed && VillagerMutations.notYet(code)) {
            // Core could not judge whose block it is yet: the cell is not passed, and the dig is tried again.
            this.restUntil.put(key, currentTick + VillagerMutations.PROVENANCE_RETRY_TICKS);
            return;
        }
        if (!completed && VillagerMutations.playerPlaced(code)) {
            // the maintainer's rule: a player's block is not an actor's to break; the pit digs on around it.
            this.replace(key, this.advanced(key, open.orElseThrow(), false));
            this.logger.warning("Dirt pit in village " + key + " leaves the block at " + cell.x() + "," + cell.y() + "," + cell.z()
                + " standing: a player placed it; the cell is passed.");
            return;
        }
        if (!completed) {
            this.restUntil.put(key, currentTick + AFTER_FAILURE_TICKS);
            final boolean passed = this.cellFailures.merge(at, 1, Integer::sum) >= CELL_ATTEMPTS;
            if (passed) {
                this.cellFailures.remove(at);
                this.replace(key, this.advanced(key, open.orElseThrow(), false));
            }
            this.logger.info("Dirt pit dig at " + cell.x() + "," + cell.y() + "," + cell.z() + " in village " + key
                + " ended without success: " + code + (passed ? "; the cell is passed." : "."));
            return;
        }
        this.cellFailures.remove(at);
        this.replace(key, this.advanced(key, open.orElseThrow(),
            new ItemKey(VillagerDirtPitLayout.drop(open.orElseThrow().top())).equals(step.drop())));
        if (step.preempted()) {
            return;
        }
        final var origin = new WorldActionRequestId(step.request());
        final var target = VillagerWorldPositions.blockCenter(step.world(), cell.x(), cell.y(), cell.z());
        this.worldActions.receipt(origin).value()
            .filter(receipt -> receipt.requestId().equals(origin) && receipt.actorId().equals(step.worker())
                && receipt.kind() == WorldActionKind.BREAK_BLOCK && receipt.target().equals(target))
            .ifPresent(receipt -> this.pickNext(key, step.worker(), step.world(),
                new PitDrops(origin, new ArrayDeque<>(receipt.breakDrops())), currentTick));
    }

    /** Submits one original ground stack at a time. The worker's native inventory supplies the amounts later deposited. */
    private boolean pickNext(final String key, final ActorId worker, final World world, final PitDrops remaining,
                             final long currentTick) {
        while (!remaining.stacks().isEmpty()) {
            final WorldActionDrop drop = remaining.stacks().removeFirst();
            if (!drop.worldId().equals(world.getUID())) {
                continue;
            }
            final ApiResult<PickupRequestId> result = this.inventory.submitPickup(new PickupRequest(
                VillagerOwnership.PLUGIN_KEY, worker, Optional.of(drop.entityId()), Optional.of(drop.item()),
                PICKUP_RADIUS, drop.amount(), Optional.empty(), Optional.empty()).withBreakOrigin(remaining.origin()));
            if (result.value().isPresent()) {
                final UUID request = result.value().orElseThrow().value();
                this.outcomes.watch(request);
                this.steps.put(key, new Step(worker, world, request, Stage.PICKUP, null, null, remaining, currentTick, false));
                this.logger.info("Dirt pit pickup requested: actor=" + worker + " break=" + remaining.origin().value()
                    + " pickup=" + request + " entity=" + drop.entityId() + " item=" + drop.item().value() + " spawned=" + drop.amount());
                return true;
            }
        }
        return false;
    }

    /**
     * Moves a pit past its next cell. A layer that ends with nothing dug in it ends the pit, as
     * does the last cell. Its completed excavation remains in the village and in its saved history.
     */
    private VillagerDirtPitStore.Pit advanced(final String key, final VillagerDirtPitStore.Pit pit, final boolean dug) {
        final int next = pit.next() + 1;
        final int layerDug = pit.layerDug() + (dug ? 1 : 0);
        final boolean layerEnds = VillagerDirtPitLayout.layerOf(next) != VillagerDirtPitLayout.layerOf(pit.next());
        if (!layerEnds) {
            return pit.with(next, layerDug, false);
        }
        final boolean spent = next >= VillagerDirtPitLayout.size() || layerDug == 0;
        this.logger.info("Village " + key + " dirt pit at " + pit.x() + "," + pit.surfaceY() + "," + pit.z() + ": layer "
            + (VillagerDirtPitLayout.layerOf(pit.next()) + 1) + " done, " + layerDug + " cells of " + VillagerDirtPitLayout.drop(pit.top()) + " dug"
            + (spent ? "; the pit is spent." : "."));
        return pit.with(next, 0, spent);
    }

    /** Keeps a pit's new progress, in memory and in the table. */
    private void replace(final String key, final VillagerDirtPitStore.Pit pit) {
        final List<VillagerDirtPitStore.Pit> kept = this.pits.get(key);
        if (kept == null || kept.get(pit.number()).equals(pit)) {
            return;
        }
        kept.set(pit.number(), pit);
        this.save(key, pit);
    }

    private void save(final String key, final VillagerDirtPitStore.Pit pit) {
        if (this.store == null) {
            return;
        }
        try {
            this.store.save(key, pit);
        } catch (IOException failure) {
            this.logger.warning("Dirt pit of village " + key + " not kept (" + failure.getMessage() + "); a restart digs from where it was.");
        }
    }

    private boolean available(final ActorId actorId) {
        return List.of(ActorCapability.BLOCK_BREAKING, ActorCapability.ITEM_PICKUP).stream()
            .allMatch(capability -> this.capabilities.availability(actorId, capability).value()
                .map(CapabilityAvailability::available).orElse(false));
    }

    private Map<ItemKey, Integer> carried(final ActorId actorId) {
        return new HashMap<>(this.inventory.snapshot(actorId).value().map(InventorySnapshot::aggregateCounts).orElse(Map.of()));
    }

    /** What a running step does. */
    private enum Stage { BREAK, PICKUP, DEPOSIT }

    /** Remaining native ground entities from a single completed pit break, held only for this server-thread trip. */
    private record PitDrops(WorldActionRequestId origin, ArrayDeque<WorldActionDrop> stacks) { }

    /** One village's step in Core. Only a pickup carries the remainder of its original break's yield. */
    private record Step(
        ActorId worker, World world, UUID request, Stage stage, VillagerDirtPitLayout.Cell cell, ItemKey drop, PitDrops remaining,
        long startedTick, boolean preempted
    ) {
        private Step preempt() {
            return new Step(this.worker, this.world, this.request, this.stage, this.cell, this.drop, this.remaining, this.startedTick, true);
        }
    }

    /** The site Core is being asked about: the village, its world, the corner and surface, and the read once accepted. */
    private record Asking(String village, World world, int[] site, String top, VillagerBlockLogAsk.Ask ask, boolean requiresClearLog) {
    }
}
