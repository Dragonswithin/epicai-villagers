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
import ai.epic.core.api.inventory.PickupReceipt;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.navigation.ArrivalEnvelope;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.navigation.SurfaceRoutePreference;
import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.core.api.world.MutationConstraints;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionState;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerVillageFeatureKind;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.farm.VillagerFarmSites;
import ai.epic.villagers.mining.VillagerMineBlocks;
import ai.epic.villagers.mining.VillagerQuarryLayout;
import ai.epic.villagers.mining.VillagerQuarryStore;
import ai.epic.villagers.subject.VillagerOwnership;
import ai.epic.villagers.wall.VillagerWallPlan;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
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
 * Has each village's miners (in a village with no miner, one other civilian, {@link #standInMiner},
 * which asks for a pickaxe) dig its quarry, slowly, and store what they bring up in the village's
 * chests (a pit outside the walls, then a stair mine down to about y 16 with short
 * branches; every ore met is mined along its vein; what is mined goes to the village chests, up to
 * their caps; each miner digs about 20 blocks a day).
 * On the server thread, an unloaded work target gets a dry Core approach. The quarry tracks and
 * cancels that walk with the miner's other work. {@link #settleApproaches} retires its claim before
 * the host snapshots who is available, then quarry work selects from current terrain. A distant miner goes to the pit
 * mouth first for a deep target so the search starts at the stair.
 *
 * <p>A village gets a quarry ({@link VillagerQuarrySites}); how far it is dug, which cell comes next, and a new
 * stair from its pit once one ends, is {@link VillagerQuarryProgress}'s. Once every side of its pit is spent, the
 * village moves to a new site {@link VillagerQuarryResiting} finds, at most one new stair or site a game day, and keeps
 * the old quarry ({@link #quarries(String)}) for its pit's keep-clear and its stairs' way up. Every {@link #CHECK_PERIOD_TICKS} a village
 * with no step running picks a miner that is awake, off duty, free, in a village not alarmed, with
 * Core's block breaking and pickup available, and with blocks left in its day's budget
 * ({@code blocksPerDay} a Minecraft day, ores included). The miner first stores what it carries once
 * it holds {@link #DEPOSIT_THRESHOLD} mined items, has used up its day, or cannot continue digging,
 * each item in full. Among eligible chests, village-level storage comes first, then distance.
 * A chest a deposit did not reach, that Core finds no place to stand by ({@link #NO_STANDPOINT}), or that is full
 * ({@link #CONTAINER_FULL}), is
 * passed over for a while ({@link VillagerVillageFeatureCatalog#unreachable}), and a miner left with
 * no chest that has room keeps what it carries, with one warning.
 * Otherwise it breaks the next cell through Core ({@code BREAK_BLOCK} with approach, its best
 * pickaxe in hand) and picks up what the block left, at a cap too ("Caps stay. What
 * is over a cap is still picked up"): a cap stops the digging, not the keeping, and what lies over
 * it is spent first on pit fill and by traders ({@code VillagerStorageCaps#over}). It keeps digging
 * at a stone cap ({@link VillagerStorehouseStock#accepts}) only while some ore still has room, and every ore beside a dug cell is queued, so a vein is followed.
 * A cobweb the dig uncovers or meets is cut with a carried sword in hand inside the same day's budget.
 * Each ordinary dig tracks the native stacks from its own cell. A stair drop refused for its stance
 * can wait on this server thread for the same miner's next completed cut immediately below it.
 * The one retry uses the same receipt and item and expires after 200 ticks or on quarry shutdown. The web pickup targets only the native string recorded for that exact cut. A miner with no sword leaves it, and logs the first time each web is left. While its village
 * needs more string for a workshop order ({@link #swordForWebsWhere}), that miner needs one sword, stone or wooden
 * ({@link #wishes}), which a crafter makes by the ordinary rule, and once it carries one it cuts the webs it left. The
 * webs left are kept in memory; after a start the first look at a quarry reads the cells beside its dug layout cells for
 * webs again ({@code VillagerQuarryProgress#websBesideDug}), since nothing uncovers them a second time. At a torch cell
 * it hangs a carried torch ({@code PLACE_BLOCK} against the side wall); a miner without one digs on
 * and needs {@link #TORCHES_WANTED} torches ({@link #wishes}), which a crafter makes, and hangs each
 * torch it owes once it carries one (dig on, light later). Before anything else,
 * its day's budget and a deposit included, a miner carrying a block of {@link VillagerMineBlocks#FILLS}
 * puts back a stair step's missing tread ({@code PLACE_BLOCK} with approach,
 * {@link VillagerQuarryProgress#missingTread}), so residents below can climb out again: into the tread's own cell,
 * which the step above reaches, never onto the floor of a hole under it; a tread with no block to place against
 * ({@link VillagerQuarryProgress#endAtUnsupportedTread}), or one Core could bring nobody within reach of
 * {@link VillagerQuarryProgress#TREAD_TRIES} times ({@link VillagerQuarryProgress#treadTryFailed}), ends its stair and a new one begins; a miner
 * that carries none takes one from the stair's wall first ({@link VillagerQuarryProgress#fillSource}),
 * and a miner that starves, whom the host lets the quarry have for this alone ({@link #repairOnly}),
 * does it too, as it digs out a stair cell that something fell into
 * ({@link VillagerQuarryProgress#blockedStair}). While the stair is broken ({@link #stairBroken}) and no
 * miner is free, any free resident but a guard stands in for these two jobs (live 2026-11-12 on
 * the test server: Matilda starved on the step under a two-block rise, and Ian stood starving below it).
 * Each step's start and a refusal is logged, and why a village's miner digs nothing at most every
 * {@link #EXPLAIN_TICKS} per resident or village; a failed or refused step leaves the village alone for
 * {@link #AFTER_FAILURE_TICKS}, and a pit, branch or vein cell Core fails to dig, or refuses for the
 * cell's own sake ({@link #CELL_REFUSALS}), is passed. A step is followed for at most
 * {@link #STEP_TIMEOUT_TICKS}. A cursor-advancing layout break persists its original request
 * before admission, then advances only with a matching Core receipt. On restart a missing or
 * uncertain receipt holds the cursor. The exact receipt is reconciled without repeating the cut;
 * restart adoption retains original drop obligations. The original miner gets a bounded
 * recovery window before new quarry work replaces its break marker. Unresolved custody is
 * retained for review.
 * An exact pickup refused for lack of a stance can wait in memory for a successful opening cut
 * by the same miner in the same world. A stair item waits for the directly lower stair cell.
 * A side item waits for a cut within four blocks of its source. Only the original stack is retried,
 * once, before the short tick deadline. The record is cleared when this quarry runtime stops.
 * Pit and branch drops refused for footing remain eligible for exact-entity review on later
 * quarry ticks, without using the startup recovery window to hold the next cut.</p>
 *
 * <p>Getting to the cut: a miner far from deep work first walks to the stair's mouth ({@link #approachGoal}), then
 * down the stair by known steps, {@link #DOWN_LEG_STEPS} a leg ({@link VillagerQuarryLayout#wayDown}), until the cut is
 * within {@link #DOWN_NEAR_STEPS}, which Core's own approach covers; the first leg after the walk to the mouth arrived
 * is taken from the mouth, since the capture's position may be older than the arrival. A walk whose goal lies below ground is asked with
 * {@code SurfaceRoutePreference.DIRECT}; the walk to the mouth keeps an ordinary visit's surface preference. A miner
 * standing within {@link #STAIR_END_BLOCKS} of either end of the line from mouth to cut is on the stair and is not
 * sent back to the mouth. A branch cell refused for want of a place to stand takes the rest of its arm with it
 * ({@link VillagerQuarryProgress#passRestOfArm}). A journaled break Core has forgotten whose block still stands is
 * given up ({@link VillagerQuarryUnknownBreaks}), and a pickup review whose drop is gone is retired with a record
 * ({@link VillagerQuarryLostDrops}). For {@link #SESSION_TICKS} after its last step a miner still counts as at its
 * quarry work ({@link #sessionActorIds}), so the dirt pit leaves it alone. A stair dug to its bottom goes on as an iron
 * branch while its village needs iron its chests do not hold ({@link #ironBranchWhere}, {@link VillagerIronBranch}); a
 * cell in or beside the branch is walked to down the stair to its bottom step and from there, or from inside the tunnel,
 * straight. A miner whose branch waits for a pickaxe of stone or better needs one ({@link #wishes}), ranked as a need
 * rather than the stone-for-wood want, since the village's other needs may wait on the iron. Mountain first: while its
 * village knows high ground, the miner is away on trips to a mountain tunnel ({@link VillagerMountainIron}), busy for
 * the quarry; home from one, it only stores what it brought here ({@link #storesOnly}), after any missing tread.</p>
 *
 * <p>A new step is admitted only for a miner outside {@code busy}, but a finished dig submits its
 * pickup at once, so the host {@link #preempt}s a miner that another owner, such as a conversation
 * hold, now has. A dig, torch, or tread ({@code WorldActionService.cancel}), and a pickup or
 * deposit (Core API 2.104), is cancelled and ends at once, its cell left for the next step. A step
 * Core already commits or reported ended is left to finish: the miner stays in
 * {@link #activeActorIds} until that step's end or {@link #STEP_TIMEOUT_TICKS} after its start, a
 * completed step counts as usual but submits no pickup after it, and an unsuccessful one changes
 * nothing, with no rest, passed cell, or unreachable chest. Server-thread only.</p>
 */
public final class VillagerQuarry {
    static final long CHECK_PERIOD_TICKS = 40L;
    /** How long a step may run: the walk out to the quarry from the village can take minutes (live 2026-10-23). */
    static final long STEP_TIMEOUT_TICKS = 6_000L;
    static final long AFTER_FAILURE_TICKS = 600L;
    /**
     * How long after its last step a miner still counts as at its quarry work: the wait after a failed step and a
     * little more, so a quarry waiting to try again keeps its miner by the pit.
     */
    static final long SESSION_TICKS = AFTER_FAILURE_TICKS + 100L;
    /** How many stair steps one leg down to deep work may go: a goal Core has already observed from where it stands. */
    static final int DOWN_LEG_STEPS = 12;
    /**
     * How many steps from the step a cell is dug from the miner needs no further leg: Core's own approach covers them,
     * as it did all of a shallower stair.
     */
    static final int DOWN_NEAR_STEPS = 12;
    /** How far past either end of the line from the mouth to its work a miner still stands on the stair, in blocks. */
    static final double STAIR_END_BLOCKS = 3.0D;
    /** Ticks between logs of why one miner digs nothing. */
    static final long EXPLAIN_TICKS = 1_200L;
    static final int DEPOSIT_THRESHOLD = 32;
    static final double PICKUP_RADIUS = 6.0D;
    static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(10);
    static final String PURPOSE = "villagers_quarry";
    /** Refusals that are about the cell itself, not the miner's moment, so the cell is passed. */
    static final Set<String> CELL_REFUSALS = Set.of(
        "no_interaction_standpoint", "block_changed", "block_unbreakable", "block_unloaded", "out_of_reach"
    );
    private static final long DAY_TICKS = 24_000L;
    private static final ItemKey TORCH = new ItemKey("minecraft:torch");
    /** Core's sign, inside a deposit's end code, that the chest took nothing more. */
    static final String CONTAINER_FULL = "container_full";
    /** Core's refusal of a request whose target has no place for the body to stand. */
    static final String NO_STANDPOINT = "no_interaction_standpoint";
    /** Torches a miner asks for once its stair waits on one. */
    static final int TORCHES_WANTED = 4;

    private static final ArrivalEnvelope WORK_APPROACH = new ArrivalEnvelope(2.5D, 2.0D, true);

    private final NavigationService navigation;
    private final VillagerNavigationOutcomes walks;
    private final WorldActionService worldActions;
    private final InventoryService inventory;
    private final CapabilityService capabilities;
    private final VillagerWorkOutcomes outcomes;
    private final VillagerVillageFeatureCatalog catalog;
    private final VillagerStorehouseStock stock;
    private final VillagerQuarrySites sites;
    /** Finds a spent quarry's next site; none until the host sets it. */
    private VillagerQuarryResiting resiting;
    private final VillagerQuarryStore store;
    /** Retires with a record a review whose pickup Core no longer knows and whose item is gone. */
    private final VillagerQuarryLostDrops lostDrops;
    /** When each miner's last step ran, kept for {@link #SESSION_TICKS}. */
    private final Map<ActorId, Long> lastStep = new HashMap<>();
    private final VillagerQuarryUnknownBreaks unknownBreaks;
    private final Map<String, VillagerQuarryStore.BreakIntent> breakIntents = new HashMap<>();
    private boolean breakStoreReady;
    private final Set<PickupRequestId> recoveringDebits = new HashSet<>();
    /** Review scans are paced per village in server ticks. */
    private final Map<String, Long> nextPickupReview = new HashMap<>();
    private final Set<String> pickupRecoveryChecked = new HashSet<>();
    private final Map<String, PickupRecoveryWindow> pickupRecoveryWindows = new HashMap<>();
    private final VillagerQuarryProgress progress;
    private Set<ActorId> repairOnly = Set.of();
    private final Function<String, Optional<VillagerWallPlan>> walls;
    private final Consumer<ActorId> release;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final int blocksPerDay;
    private final Map<String, Step> steps = new HashMap<>();
    private final Map<String, MouthArrival> mouthArrivals = new HashMap<>();
    private final Map<ActorId, long[]> dug = new HashMap<>();
    private final Map<String, VillagerVillageFeatureCatalog.Feature> depositChest = new java.util.HashMap<>();
    /** Residents mining this pass for a village with no miner ({@link #standInMiner}). */
    private final Set<ActorId> standIns = new java.util.HashSet<>();
    private final Map<String, Long> restUntil = new HashMap<>();
    /** Villages whose last deposit ended on a full chest, until one succeeds. */
    private final Set<String> chestsFull = new java.util.HashSet<>();
    /** Cobwebs a quarry uncovered and left for want of a sword, said once each this run. */
    private final Set<String> websNoted = new java.util.HashSet<>();
    /** Each village's webs left for want of a sword, cut once its miner has one; memory only. */
    private final Map<String, Set<VillagerQuarryLayout.Cell>> websLeft = new HashMap<>();
    /** The miner that left each village's webs, which alone asks for the sword to cut them. */
    private final Map<String, ActorId> webMiner = new HashMap<>();
    /** Villages whose dug cells were read again for webs this run, once each after a start. */
    private final Set<String> websRead = new java.util.HashSet<>();
    /** Whether a village, by key, needs more string for a workshop order; none by default. */
    private java.util.function.Predicate<String> wantsString = villageKey -> false;
    /** Whether a miner is home from its mountain tunnel and only stores what it brought; none by default. */
    private java.util.function.Predicate<ActorId> storesOnly = actorId -> false;
    /** Whether a village, by key, needs iron its chests do not hold ({@link VillagerIronWant}); none by default. */
    private java.util.function.Predicate<String> wantsIron = villageKey -> false;
    /** Which owner drives a resident, by name, for the line that says why a miner digs nothing; none until the host says. */
    private java.util.function.Function<ActorId, Optional<String>> drivenBy = actorId -> Optional.empty();
    /** Miners already said to keep what they carry, until a deposit of theirs succeeds. */
    private final Set<ActorId> keepsSaid = new java.util.HashSet<>();
    private final Set<ActorId> torchless = new java.util.HashSet<>();
    /** Miners whose iron branch waits for a pickaxe of stone or better ({@link VillagerIronBranch#PICKAXE_WAIT}). */
    private final Set<ActorId> belowIronTier = new java.util.HashSet<>();
    /** When each miner's reason for digging nothing may next be logged. */
    private final Map<ActorId, Long> explainedUntil = new HashMap<>();
    private final Map<String, Long> villageExplainedUntil = new HashMap<>();
    private long nextCheckTick = Long.MIN_VALUE;

    /**
     * Creates the owner and reads the stored quarries.
     *
     * @param navigation Core navigation for unloaded work targets
     * @param walks navigation ends learned from Core events
     * @param worldActions Core world actions, for the digging
     * @param inventory Core inventory, for the pickaxe, pickups and deposits
     * @param capabilities Core capabilities, whether breaking and pickup are available
     * @param outcomes step ends learned from Core events
     * @param catalog the villages' features, their chests among them
     * @param stock the villages' stock against their caps
     * @param sites chooses quarry sites and reads the ground
     * @param store the quarry file
     * @param walls each village's wall plan
     * @param release ends a miner's patrol or feature visit before its walk
     * @param blocksPerDay how many blocks a miner digs in a Minecraft day, at least 1
     * @param clock wall clock for authorization expiry
     * @param logger plugin logger
     */
    public VillagerQuarry(
        final NavigationService navigation,
        final VillagerNavigationOutcomes walks,
        final WorldActionService worldActions,
        final InventoryService inventory,
        final CapabilityService capabilities,
        final VillagerWorkOutcomes outcomes,
        final VillagerVillageFeatureCatalog catalog,
        final VillagerStorehouseStock stock,
        final VillagerQuarrySites sites,
        final VillagerQuarryStore store,
        final Function<String, Optional<VillagerWallPlan>> walls,
        final Consumer<ActorId> release,
        final int blocksPerDay,
        final Supplier<Instant> clock,
        final Logger logger
    ) {
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.walks = Objects.requireNonNull(walks, "walks");
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.capabilities = Objects.requireNonNull(capabilities, "capabilities");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.stock = Objects.requireNonNull(stock, "stock");
        this.sites = Objects.requireNonNull(sites, "sites");
        this.store = Objects.requireNonNull(store, "store");
        this.progress = new VillagerQuarryProgress(store, sites.ground(), logger);
        try {
            this.breakIntents.putAll(store.loadBreaks());
            this.breakStoreReady = true;
        } catch (IOException failure) {
            logger.warning("Quarry break intents could not be loaded: " + failure.getMessage());
        }
        this.walls = Objects.requireNonNull(walls, "walls");
        this.release = Objects.requireNonNull(release, "release");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.lostDrops = new VillagerQuarryLostDrops(this.store, this.logger);
        this.unknownBreaks = new VillagerQuarryUnknownBreaks(request -> this.worldActions.receipt(request).code(), this.sites.ground());
        if (blocksPerDay < 1) {
            throw new IllegalArgumentException("A miner digs at least one block a day.");
        }
        this.blocksPerDay = blocksPerDay;
    }

    /**
     * Ends finished steps and, once a check is due, starts the next in each village.
     *
     * @param currentTick server tick
     * @param capture the capture every coordinator reads
     * @param alarmed villages whose alarm is up
     * @param busy residents another owner drives now
     */
    public void tick(final long currentTick, final VillagerResidentCapture capture, final Set<String> alarmed, final Set<ActorId> busy) {
        if (!capture.complete()) {
            return;
        }
        this.steps.values().forEach(step -> this.lastStep.put(step.miner(), currentTick));
        this.lastStep.values().removeIf(last -> last + SESSION_TICKS < currentTick);
        for (Map.Entry<String, Step> entry : Map.copyOf(this.steps).entrySet()) {
            this.endStep(entry.getKey(), entry.getValue(), currentTick);
        }
        this.deferredDrops.values().forEach(drops -> drops.removeIf(drop -> drop.expires() <= currentTick));
        this.deferredDrops.values().removeIf(List::isEmpty);
        this.restUntil.values().removeIf(until -> until <= currentTick);
        this.mouthArrivals.values().removeIf(arrival -> arrival.expires() < currentTick);
        if (currentTick < this.nextCheckTick) {
            return;
        }
        this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        this.standIns.clear();
        capture.residents().stream().filter(view -> standInMiner(view, capture)).forEach(view -> this.standIns.add(view.actorId()));
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final String key = village.key();
            final Step running = this.steps.get(key);
            if (running != null) {
                if (running.stage() == Stage.APPROACH) {
                    this.explainVillage(key, "waiting for approach " + running.request(), currentTick);
                } else if (running.stage() == Stage.PICKUP) {
                    this.explainVillage(key, "waiting for pickup " + running.request(), currentTick);
                }
                continue;
            }
            if (!this.breakStoreReady) {
                this.explainVillage(key, "the quarry break journal is unavailable", currentTick);
                continue;
            }
            if (this.recoverBreak(key, currentTick)) {
                final var original = this.breakIntents.get(key);
                final var cell = original.target();
                if (this.unknownBreaks.abandoned(key, original, capture.residents(), currentTick)
                    && this.releaseBreak(key, original.request())) {
                    this.restUntil.put(key, currentTick + AFTER_FAILURE_TICKS);
                    this.logger.info("Quarry in village " + key + " gives up original break " + original.request().value() + " at "
                        + cell.x() + "," + cell.y() + "," + cell.z() + ": Core no longer knows it and its " + original.beforeBlock()
                        + " still stands, so nothing was dug; the cell is cut again.");
                    continue;
                }
                this.explainVillage(key, "waiting for original quarry break " + original.request().value()
                    + " at " + cell.x() + "," + cell.y() + "," + cell.z(), currentTick);
                continue;
            }
            // Reviews that can never settle are retired on their own schedule: the reviewed pass below runs only while no
            // live recovery window is open, and a busy quarry always has one (live 2026-11-28 on the test server, Stonefield).
            this.lostDrops.check(key, capture.residents(), this.progress.quarries().get(key), this.inventory::pickupReceipt, currentTick);
            if (this.restUntil.containsKey(key) || alarmed.contains(key)) {
                if (this.progress.has(key)) {
                    this.explainVillage(key, alarmed.contains(key) ? "an alarm or errand hold is active"
                        : "waiting to retry after the last step", currentTick);
                }
                continue;
            }
            if ((this.pickupRecoveryChecked.add(key) || this.pickupRecoveryWindows.containsKey(key))
                && this.recoverPickup(key, capture.residents(), busy, currentTick)) {
                continue;
            }
            if (currentTick >= this.nextPickupReview.getOrDefault(key, 0L)
                && this.recoverReviewedPickup(key, capture.residents(), busy, currentTick)) {
                continue;
            }
            final Optional<VillagerResidentView> miner = capture.residents().stream()
                // A stand-in only where no miner is alive or on its way: a replacement pending means the role is about
                // to be filled by someone whose work it is (Minds, 2026-11-13).
                .filter(view -> view.villageKey().equals(key)
                    && ("miner".equals(view.professionId()) || standInMiner(view, capture) && !this.minerComing.test(key)))
                .filter(view -> view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty() && view.position() != null)
                .filter(view -> !busy.contains(view.actorId()) && this.available(view.actorId()))
                .filter(view -> this.dugToday(view) < this.blocksPerDay || this.carriedMined(view.actorId()) > 0
                    || this.stairBroken(key, village.world()))
                // One that starves does nothing here but mend the stair, which is its way out.
                .filter(view -> !this.repairOnly.contains(view.actorId()) || this.stairBroken(key, village.world()))
                .min(Comparator.comparing(view -> view.actorId().toString()))
                // A broken stair does not wait for a miner (Minds, 2026-11-12: whoever is below it mends it before
                // anything else, and with no miner any free resident does): any free resident but a guard stands in.
                .or(() -> !this.stairBroken(key, village.world()) ? Optional.empty() : capture.residents().stream()
                    .filter(view -> view.villageKey().equals(key) && !VillagerRolePolicyCatalog.isGuardRole(view.professionId()))
                    .filter(view -> view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty() && view.position() != null)
                    .filter(view -> !busy.contains(view.actorId()) && this.available(view.actorId()))
                    .min(Comparator.comparing(view -> view.actorId().toString())));
            if (miner.isEmpty()) {
                if (this.progress.has(key)) {
                    this.explainVillage(key, "no eligible miner in the current resident capture", currentTick);
                }
                capture.residents().stream()
                    .filter(view -> view.villageKey().equals(key)
                        && ("miner".equals(view.professionId()) || standInMiner(view, capture)) && view.position() != null)
                    .forEach(idle -> this.explain(idle, view(idle, busy), currentTick));
                continue;
            }
            if (!this.progress.has(key)) {
                final Optional<VillagerQuarryStore.Quarry> chosen = this.sites.choose(
                    village.world(), village.center().getBlockX(), village.center().getBlockZ(),
                    village.defendedArea().radiusBlocks(), this.walls.apply(key), site -> true
                );
                if (chosen.isEmpty()) {
                    this.restUntil.put(key, currentTick + AFTER_FAILURE_TICKS);
                    continue;
                }
                this.progress.begin(key, chosen.orElseThrow());
                this.logger.info("Village " + key + " quarry at " + chosen.orElseThrow().x() + "," + chosen.orElseThrow().surfaceY()
                    + "," + chosen.orElseThrow().z() + ", its stair leading " + "ESWN".charAt(chosen.orElseThrow().direction()) + ".");
            } else if (this.resiting != null && this.progress.spent(key, village.world())) {
                // Every side of its pit spent: a new site outside its wall, at most one new stair or site a game day.
                this.resiting.look(village, currentTick).ifPresent(site -> this.progress.replace(key,
                    site.begun(VillagerQuarryProgress.day(village.world()))));
            }
            this.work(key, miner.orElseThrow(), currentTick);
        }
    }

    /**
     * @param villageKey village cluster key
     * @param world the quarry's world
     * @return whether a stair step the quarry has dug past stands on no tread, so nobody below it can climb out
     */
    public boolean treadMissing(final String villageKey, final World world) {
        return this.progress.has(villageKey) && this.progress.missingTread(villageKey, world).isPresent();
    }

    /**
     * @param villageKey village cluster key
     * @param world the quarry's world
     * @return whether the dug stair cannot be climbed: a tread is missing, or a stair cell is closed again
     */
    public boolean stairBroken(final String villageKey, final World world) {
        return this.treadMissing(villageKey, world) || this.progress.has(villageKey) && this.progress.blockedStair(villageKey, world).isPresent();
    }

    /** Whether a resident is its village's miner or its stand-in, as the last check saw it; anyone else here only mends the stair. */
    private boolean mines(final VillagerResidentView view) {
        return "miner".equals(view.professionId()) || this.standIns.contains(view.actorId());
    }

    /**
     * The pickaxe a stand-in miner holds for the quarry: the best it carries, which it neither sells, pays with, gives
     * away nor stores while it stands in. Its own role wants no pickaxe, so by its role every one it carries would be
     * spare (live 2026-11-29 on the test server: Rachel, a stand-in miner, was handed a wooden pickaxe and paid for a shovel
     * with it 38 seconds later). A miner by role keeps its own through {@code VillagerNeedsPolicy#spare}.
     *
     * @param actorId a resident
     * @return that pickaxe, or none for anyone but a stand-in miner as the last check saw it, or one carrying none
     */
    Set<ItemKey> reservedTools(final ActorId actorId) {
        if (!this.standIns.contains(actorId)) {
            return Set.of();
        }
        final Map<ItemKey, Integer> carried = this.counts(actorId);
        return ai.epic.villagers.role.VillagerWorkTool.PICKAXE.bestFirst().stream()
            .filter(pickaxe -> carried.getOrDefault(pickaxe, 0) > 0).findFirst().map(Set::of).orElse(Set.of());
    }

    /**
     * Names the miners that starve with nothing to eat: the host lets the quarry have them, and they do nothing
     * here but put a missing stair tread back.
     *
     * @param starving the residents, read each pass
     */
    /** @param minerComing whether a village (by key) has a miner's replacement pending, so that no stand-in digs meanwhile */
    public void holdStandIns(final java.util.function.Predicate<String> minerComing) {
        this.minerComing = java.util.Objects.requireNonNull(minerComing, "minerComing");
    }

    private java.util.function.Predicate<String> minerComing = village -> false;

    public void repairOnly(final Set<ActorId> starving) {
        this.repairOnly = Set.copyOf(starving);
    }

    /**
     * Adopts finished approaches before the host snapshots work ownership. An arrived miner must
     * not appear busy for its own finished walk when the quarry next chooses a resident.
     */
    void settleApproaches(final long currentTick) {
        for (final var entry : Map.copyOf(this.steps).entrySet()) {
            if (entry.getValue().stage() == Stage.APPROACH) {
                this.endApproach(entry.getKey(), entry.getValue(), currentTick);
            }
        }
    }

    /**
     * The miners between two quarry steps: one whose last step ran within {@link #SESSION_TICKS}. The dirt pit, which
     * takes a free resident, leaves these alone ("Find why the miner is slow". Live
     * on the test server: Stonefield's miner, who likes gardening and is also its pit digger, was sent to its growing field or
     * to the dirt pit 170 blocks off whenever its quarry waited to try a step again; the stand by the growing field has
     * since been removed for everyone).
     *
     * @return those miners, as of the last pass
     */
    public Set<ActorId> sessionActorIds() {
        return Set.copyOf(this.lastStep.keySet());
    }

    /** @return miners whose step runs in Core */
    public Set<ActorId> activeActorIds() {
        return this.steps.values().stream().map(Step::miner).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /**
     * Ends a miner's quarry step because another owner, such as a conversation hold, now has it.
     * Its step (a dig, torch, tread, pickup or deposit) is cancelled in Core and ends now, the
     * quarry's progress unchanged; a step Core already commits or reported ended is left to finish
     * with nothing submitted after it and no failure penalty. One line is logged.
     *
     * @param actorId the miner
     * @param currentTick server tick
     * @return true when a step was ended or set to end; false when the miner had none, or its step
     *     was already set to end
     */
    public boolean preempt(final ActorId actorId, final long currentTick) {
        final Optional<Map.Entry<String, Step>> found = this.steps.entrySet().stream()
            .filter(entry -> entry.getValue().miner().equals(actorId) && !entry.getValue().preempted())
            .findFirst();
        if (found.isEmpty()) {
            return false;
        }
        final String key = found.orElseThrow().getKey();
        final Step step = found.orElseThrow().getValue();
        if (step.stage() == Stage.APPROACH) {
            this.cancelApproach(step);
            this.steps.remove(key);
            return true;
        }
        final boolean finishing = this.outcomes.outcome(step.request()).isPresent() || !switch (step.stage()) {
            case APPROACH -> throw new IllegalStateException("Quarry approach already handled");
            case BREAK, PLACE, FILL -> VillagerCoreCancels.worldAction(this.worldActions, step.request());
            case PICKUP -> VillagerCoreCancels.pickup(this.inventory, step.request());
            case DEPOSIT -> VillagerCoreCancels.transfer(this.inventory, step.request());
        };
        if (finishing) {
            this.steps.put(key, step.preempt());
        } else {
            this.outcomes.forget(step.request());
            this.steps.remove(key);
            final var intent = this.breakIntents.get(key);
            if (step.stage() == Stage.BREAK && intent != null && intent.request().value().equals(step.request())
                && this.failedBreak(intent)) {
                this.releaseBreak(key, intent.request());
            }
        }
        this.logger.info("Quarry " + step.stage().name().toLowerCase(java.util.Locale.ROOT) + " in village " + key
            + " cut short: another owner has its miner" + (finishing ? "; Core finishes the step first." : "."));
        return true;
    }

    /** @return every village's quarry by village key */
    public Map<String, VillagerQuarryStore.Quarry> quarries() {
        return this.progress.quarries();
    }

    /**
     * @param villageKey village cluster key
     * @return every quarry the village has dug, the ones it left for a new site first and its present one last
     */
    public List<VillagerQuarryStore.Quarry> quarries(final String villageKey) {
        return this.progress.all(villageKey);
    }

    /** @param resiting where a village whose quarry is spent finds its next site; none set, it waits at the spent one */
    void resiting(final VillagerQuarryResiting resiting) {
        this.resiting = Objects.requireNonNull(resiting, "resiting");
    }

    /** Settles confirmed break and pickup receipts before clearing work during a park or orderly shutdown. */
    public void stop() {
        this.steps.forEach((key, step) -> {
            if (step.stage() == Stage.APPROACH) {
                this.cancelApproach(step);
            } else {
                if (step.stage() == Stage.BREAK) {
                    this.settleBreakOnStop(key, step);
                } else if (step.stage() == Stage.PICKUP) {
                    this.settlePickup(key, step);
                }
                this.outcomes.forget(step.request());
            }
        });
        this.steps.clear();
        this.mouthArrivals.clear();
        this.deferredDrops.clear();
        this.pickupRecoveryChecked.clear();
        this.nextPickupReview.clear();
        this.recoveringDebits.clear();
        this.pickupRecoveryWindows.clear();
        this.progress.clearVeins();
        this.restUntil.clear();
        this.torchless.clear();
        this.belowIronTier.clear();
        this.explainedUntil.clear();
        this.villageExplainedUntil.clear();
        this.dug.clear();
        this.websNoted.clear();
        this.websLeft.clear();
        this.webMiner.clear();
        this.websRead.clear();
        this.nextCheckTick = Long.MIN_VALUE;
    }

    /** Adopts the exact completed cut while Core still holds its receipt, without starting a pickup. */
    private void settleBreakOnStop(final String key, final Step step) {
        final var cell = step.cell();
        final var request = new WorldActionRequestId(step.request());
        if (VillagerBreakYield.receipt(this.worldActions, request, step.miner(), step.world().getUID(),
            cell.x(), cell.y(), cell.z()).isPresent()) {
            this.finishBreak(key, step.preempt(), true, "committed", step.startedTick());
            this.logger.info("Quarry in village " + key + " settled original break " + request.value() + " while stopping.");
        }
    }

    private void work(final String key, final VillagerResidentView miner, final long currentTick) {
        final Map<ItemKey, Integer> carried = this.carried(miner.actorId());
        // A missing tread comes before the day's budget and a deposit, which would take the block it needs.
        final Optional<ItemKey> fill = VillagerMineBlocks.FILLS.stream().filter(item -> carried.getOrDefault(item, 0) > 0).findFirst();
        final Optional<VillagerQuarryProgress.Fill> hole = this.progress.missingTread(key, miner.world());
        final var rotation = hole.flatMap(missing -> this.progress.rotateAtUnsupportedWetTread(key, miner.world(), missing.cell())
            // A tread over a cavity, with no block beside or under it to place against, ends its stair the same way.
            .or(() -> this.progress.endAtUnsupportedTread(key, miner.world(), missing.cell())));
        if (rotation.isPresent()) {
            this.explain(miner, rotation.orElseThrow().reason(), currentTick);
            return;
        }
        if (hole.isPresent() && fill.isPresent()) {
            this.placeFill(key, miner, fill.orElseThrow(), hole.orElseThrow().cell(), currentTick);
            return;
        }
        if (hole.isPresent()) {
            // No block to put it back with: one is taken from the stair's wall, whatever the day's budget and the caps
            // say, since residents below a missing tread cannot climb out (live 2026-11-12: a miner starved below one).
            final Optional<VillagerQuarryLayout.Cell> wall = this.progress.fillSource(key, miner.world(), VillagerMineBlocks.pickaxeTier(carried));
            if (wall.isEmpty()) {
                this.explain(miner, "a stair tread is missing at " + hole.orElseThrow().cell().x() + "," + hole.orElseThrow().cell().y() + ","
                    + hole.orElseThrow().cell().z() + ", and it has no block to put back and finds none in the wall", currentTick);
                return;
            }
            this.dig(key, miner, carried, wall.orElseThrow(), true, currentTick);
            return;
        }
        if (this.storesOnly.test(miner.actorId())) {
            // Home from its mountain tunnel (VillagerMountainIron): it stores what it brought and digs nothing here.
            if (this.carriedMined(miner.actorId()) == 0 || !this.deposit(key, miner, carried, currentTick)) {
                this.explain(miner, "it is home from its mountain tunnel and has nothing it can store", currentTick);
            }
            return;
        }
        if (this.repairOnly.contains(miner.actorId()) || !this.mines(miner)) {
            // One that starves, or a resident standing in where no miner is free, only keeps the stair open: a stair cell
            // something fell into is dug out again, and nothing else is done here.
            this.progress.blockedStair(key, miner.world()).ifPresent(cell -> this.dig(key, miner, carried, cell, true, currentTick));
            return;
        }
        final int mined = this.carriedMined(miner.actorId());
        if (mined >= DEPOSIT_THRESHOLD || mined > 0 && this.dugToday(miner) >= this.blocksPerDay) {
            if (this.deposit(key, miner, carried, currentTick)) {
                return;
            }
        }
        if (this.dugToday(miner) >= this.blocksPerDay) {
            this.explain(miner, "its day's " + this.blocksPerDay + " blocks are dug", currentTick);
            return;
        }
        final Optional<ItemKey> light = light(carried);
        if (this.websRead.add(key)) {
            // A web beside a dug cell is never uncovered again, so after a start the dug cells are read once more for one.
            this.progress.websBesideDug(key, miner.world()).forEach(web -> {
                this.websLeft.computeIfAbsent(key, ignored -> new java.util.LinkedHashSet<>()).add(web);
                this.webMiner.put(key, miner.actorId());
            });
        }
        if (sword(carried).isPresent() && this.websLeft.containsKey(key)) {
            // The webs it left for want of a sword are cut now that it has one.
            this.websLeft.remove(key).forEach(web -> this.progress.queueWeb(key, miner.world(), web));
            this.webMiner.remove(key);
        }
        final VillagerQuarryProgress.Choice choice = this.progress.next(
            key, miner.world(), VillagerMineBlocks.pickaxeTier(carried), light.isPresent(), sword(carried).isPresent(),
            () -> this.wantsIron.test(key)
        );
        // A miner without a torch digs on past the stair's torch cells and asks for torches to light them.
        if (light.isEmpty() && this.progress.owesTorch(key, miner.world())) {
            this.torchless.add(miner.actorId());
        } else {
            this.torchless.remove(miner.actorId());
        }
        // Live 2026-11-30: Firholt's stand-in miner Rachel was given a wooden pickaxe and waited at the stair's bottom; the
        // stone one was only a want, and a village with unmet needs never reaches its wants.
        if (choice instanceof VillagerQuarryProgress.Wait wait && VillagerIronBranch.PICKAXE_WAIT.equals(wait.reason())) {
            this.belowIronTier.add(miner.actorId());
        } else {
            this.belowIronTier.remove(miner.actorId());
        }
        if (choice instanceof VillagerQuarryProgress.Torch torch) {
            this.placeTorch(key, miner, light.orElseThrow(), torch, currentTick);
            return;
        }
        if (!(choice instanceof VillagerQuarryProgress.Dig dig)) {
            if (mined > 0 && this.deposit(key, miner, carried, currentTick)) {
                return;
            }
            this.explain(miner, VillagerMineBlocks.pickaxeTier(carried) == 0 ? "it carries no pickaxe"
                : choice instanceof VillagerQuarryProgress.Wait wait ? wait.reason() : "the next cell waits", currentTick);
            return;
        }
        this.dig(key, miner, carried, dig.cell(), false, currentTick);
    }

    /** Breaks a cell and picks up what it leaves; {@code forTread} is a wall block taken for a missing tread, which no cap stops. */
    private void dig(
        final String key, final VillagerResidentView miner, final Map<ItemKey, Integer> carried, final VillagerQuarryLayout.Cell cell,
        final boolean forTread, final long currentTick
    ) {
        final String block = this.sites.ground().key(miner.world(), cell.x(), cell.y(), cell.z()).orElse("");
        // A cobweb is cut with the sword in hand, the one tool it drops string to.
        final boolean web = VillagerMineBlocks.web(block);
        final Optional<ItemKey> drop = web ? Optional.of(new ItemKey(VillagerMineBlocks.STRING)) : VillagerMineBlocks.drop(block);
        final boolean room = forTread || drop.map(item -> this.stock.accepts(key, miner.world(), item, currentTick)).orElse(false);
        if (!room && VillagerMineBlocks.oreDrops().stream().noneMatch(ore -> this.stock.accepts(key, miner.world(), ore, currentTick))) {
            this.explain(miner, "the village's chests are at their stone and ore caps", currentTick);
            return;
        }
        if (this.approachWork(key, miner, cell, currentTick)) {
            return;
        }
        final Optional<ItemKey> tool = web ? sword(carried) : carried.keySet().stream()
            .filter(item -> item.value().endsWith("_pickaxe") && carried.get(item) > 0)
            .max(Comparator.comparingInt(item -> VillagerMineBlocks.pickaxeTier(Map.of(item, 1))));
        if (tool.isPresent()) {
            final var selected = this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, miner.actorId(), tool);
            if (web && !selected.succeeded()) {
                this.explain(miner, "the miner could not hold its sword to cut the web", currentTick);
                return;
            }
        } else if (web) {
            return;
        }
        this.release.accept(miner.actorId());
        final var action = new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()), miner.actorId(), WorldActionKind.BREAK_BLOCK,
            VillagerWorldPositions.blockCenter(miner.world(), cell.x(), cell.y(), cell.z()), web ? tool : Optional.empty(), block,
            this.authorization(miner, WorldActionKind.BREAK_BLOCK),
            VillagerMutations.forAction(WorldActionKind.BREAK_BLOCK, block),
            true, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()
        );
        final var cursor = this.progress.layoutCut(key, cell);
        if (cursor.isPresent() && !this.rememberBreak(key, cursor.orElseThrow(), action, cell)) {
            this.explain(miner, "the original cut could not be recorded", currentTick);
            return;
        }
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(action.withTrackedBreakDrops());
        if (cursor.isPresent() && submitted.value().isEmpty() && !this.releaseBreak(key, action.requestId())) {
            return;
        }
        final String what = "Miner " + miner.resident().identityName() + " digs " + block + " at "
            + cell.x() + "," + cell.y() + "," + cell.z() + " (" + (forTread && cell.part() == VillagerQuarryLayout.Part.STAIR ? "a stair cell closed again"
                : forTread ? "a wall block to put a missing stair tread back with"
                : cell.part().name().toLowerCase(java.util.Locale.ROOT)) + ")";
        this.started(key, miner, submitted.value().map(WorldActionRequestId::value), submitted.code(), what,
            new Step(miner.actorId(), miner.world(), null, Stage.BREAK, cell, drop.orElse(null), currentTick, false), currentTick);
    }

    /** @param drivenBy which owner drives a resident, by name, so a miner's idle line names it (live 2026-11-15: miners idle unexplained) */
    void drivenBy(final java.util.function.Function<ActorId, Optional<String>> drivenBy) {
        this.drivenBy = java.util.Objects.requireNonNull(drivenBy, "drivenBy");
    }

    /** Why a village's miner is not chosen to work. */
    private String view(final VillagerResidentView miner, final Set<ActorId> busy) {
        return miner.phase() != VillagerDailyPhase.ACTIVE ? "it is not awake"
            : miner.onDuty() ? "it is on duty"
            : busy.contains(miner.actorId()) ? "another owner drives it" + this.drivenBy.apply(miner.actorId()).map(name -> " (" + name + ")").orElse("")
            : this.repairOnly.contains(miner.actorId()) ? "it starves with nothing to eat, and the stair needs no mending"
            : !this.available(miner.actorId()) ? "Core's block breaking or pickup is off for it"
            : "its day's " + this.blocksPerDay + " blocks are dug";
    }

    private void explainVillage(final String key, final String why, final long tick) {
        if (tick >= this.villageExplainedUntil.getOrDefault(key, Long.MIN_VALUE)) {
            this.villageExplainedUntil.put(key, tick + EXPLAIN_TICKS);
            final var quarry = this.progress.quarries().get(key);
            final String cursor = quarry == null ? "" : " at layout cut " + quarry.next();
            this.logger.info("Village " + key + " quarry waits" + cursor + ": " + why + ".");
        }
    }

    /** Logs, at most every {@link #EXPLAIN_TICKS} per miner, why a village's miner digs nothing. */
    private void explain(final VillagerResidentView miner, final String why, final long currentTick) {
        if (currentTick < this.explainedUntil.getOrDefault(miner.actorId(), Long.MIN_VALUE)) {
            return;
        }
        this.explainedUntil.put(miner.actorId(), currentTick + EXPLAIN_TICKS);
        this.logger.info("Miner " + miner.resident().identityName() + " digs nothing: " + why + ".");
    }

    /**
     * Reports a miner's needs: torches while its stair owes a torch it does not carry, a sword for a web it left, a
     * pickaxe for a stand-in that carries none, and a pickaxe of stone or better while its iron branch waits for one.
     *
     * @param actorId a resident
     * @return the miner's needs, else empty
     */
    public List<ai.epic.villagers.api.VillagerWish> wishes(final ActorId actorId) {
        final List<ai.epic.villagers.api.VillagerWish> wishes = new java.util.ArrayList<>();
        if (this.torchless.contains(actorId)) {
            wishes.add(new ai.epic.villagers.api.VillagerWish(
                ai.epic.villagers.api.VillagerWishKind.NEED, ai.epic.villagers.api.VillagerWishPurpose.LIGHT,
                List.of(TORCH), TORCHES_WANTED, 0, "a miner needs torches to light the mine"));
        }
        // One sword, for the miner that left a web for want of one, while its village needs more string for a workshop order
        // (Minds, as director, 2026-11-14): a crafter makes it as any tool, from what the village has.
        this.webMiner.entrySet().stream()
            .filter(entry -> entry.getValue().equals(actorId) && this.websLeft.containsKey(entry.getKey()) && this.wantsString.test(entry.getKey()))
            .findFirst()
            // Held, it is still listed until the webs are cut, so no hand-over takes it as spare first.
            .ifPresent(entry -> wishes.add(new ai.epic.villagers.api.VillagerWish(
                ai.epic.villagers.api.VillagerWishKind.NEED, ai.epic.villagers.api.VillagerWishPurpose.TOOL,
                List.of(new ItemKey("minecraft:stone_sword"), new ItemKey("minecraft:wooden_sword")), 1,
                sword(this.counts(actorId)).isPresent() ? 1 : 0,
                "a miner needs a sword to cut an uncovered quarry cobweb for string")));
        if (this.belowIronTier.contains(actorId)) {
            // A need, not the stone-for-wood want: the iron it digs is what the village's other unmet needs wait on.
            wishes.add(new ai.epic.villagers.api.VillagerWish(
                ai.epic.villagers.api.VillagerWishKind.NEED, ai.epic.villagers.api.VillagerWishPurpose.TOOL,
                ai.epic.villagers.role.VillagerWorkTool.PICKAXE.family().stream()
                    .filter(item -> VillagerMineBlocks.pickaxeTier(Map.of(item, 1)) >= VillagerIronBranch.IRON_TIER).toList(),
                1, 0, "a miner needs a pickaxe of stone or better to dig for iron"));
        } else if (this.standIns.contains(actorId) && VillagerMineBlocks.pickaxeTier(this.carried(actorId)) == 0) {
            // A stand-in miner asks for the pickaxe the miner role asks for (VillagerNeedsPolicy).
            wishes.add(new ai.epic.villagers.api.VillagerWish(
                ai.epic.villagers.api.VillagerWishKind.NEED, ai.epic.villagers.api.VillagerWishPurpose.TOOL,
                ai.epic.villagers.role.VillagerWorkTool.PICKAXE.family(), 1, 0,
                "a stand-in miner needs a pickaxe"));
        }
        return List.copyOf(wishes);
    }

    /**
     * Whether a resident mines for a village with no miner (the stand-in rule, as
     * for crafting): the civilian other than a crop farmer or a crafting role with the highest actor
     * id, so where it can it is not the village's stand-in crafter ({@code VillagerCrafting}).
     */
    static boolean standInMiner(final VillagerResidentView view, final VillagerResidentCapture capture) {
        if (!eligibleStandIn(view.professionId())) {
            return false;
        }
        final List<VillagerResidentView> village = capture.residents().stream()
            .filter(other -> other.villageKey().equals(view.villageKey()))
            .toList();
        if (village.stream().anyMatch(other -> "miner".equals(other.professionId()))) {
            return false;
        }
        return village.stream()
            .filter(other -> eligibleStandIn(other.professionId()))
            .map(other -> other.actorId().toString())
            .max(Comparator.naturalOrder())
            .map(last -> last.equals(view.actorId().toString()))
            .orElse(false);
    }

    private static boolean eligibleStandIn(final String professionId) {
        return !ai.epic.villagers.behavior.VillagerRolePolicyCatalog.isGuardRole(professionId)
            && !ai.epic.villagers.behavior.VillagerRolePolicyCatalog.isCropFarmerRole(professionId)
            && !VillagerCraftingRules.CRAFTER_ROLES.contains(professionId)
            && !"miner".equals(professionId);
    }

    /** Hangs a torch where the progress chose, against the side it named. */
    private void placeTorch(
        final String key,
        final VillagerResidentView miner,
        final ItemKey torch,
        final VillagerQuarryProgress.Torch place,
        final long currentTick
    ) {
        final VillagerQuarryLayout.Cell at = place.at();
        if (this.approachWork(key, miner, at, currentTick)) {
            return;
        }
        if (!this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, miner.actorId(), Optional.of(torch)).succeeded()) {
            this.restUntil.put(key, currentTick + AFTER_FAILURE_TICKS);
            return;
        }
        this.release.accept(miner.actorId());
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()), miner.actorId(), WorldActionKind.PLACE_BLOCK,
            VillagerWorldPositions.blockCenter(miner.world(), at.x(), at.y(), at.z()), Optional.of(torch),
            this.sites.ground().key(miner.world(), at.x(), at.y(), at.z()).orElse("minecraft:air"),
            this.authorization(miner, WorldActionKind.PLACE_BLOCK),
            MutationConstraints.strictSingleBlock(), true, Optional.empty(), Optional.empty(), Optional.of(place.against()),
            Optional.empty()
        ));
        this.started(key, miner, submitted.value().map(WorldActionRequestId::value), submitted.code(),
            "Miner " + miner.resident().identityName() + " places " + torch.value() + " at " + at.x() + "," + at.y() + "," + at.z()
                + " against " + place.against().name().toLowerCase(java.util.Locale.ROOT),
            new Step(miner.actorId(), miner.world(), null, Stage.PLACE, place.cell(), null, currentTick, false), currentTick);
    }

    /** Puts a carried block into a missing stair tread's own cell, Core choosing the face it rests on. */
    private void placeFill(
        final String key, final VillagerResidentView miner, final ItemKey block, final VillagerQuarryLayout.Cell at, final long currentTick
    ) {
        if (this.approachWork(key, miner, at, currentTick)) {
            return;
        }
        if (!this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, miner.actorId(), Optional.of(block)).succeeded()) {
            this.restUntil.put(key, currentTick + AFTER_FAILURE_TICKS);
            return;
        }
        this.release.accept(miner.actorId());
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()), miner.actorId(), WorldActionKind.PLACE_BLOCK,
            VillagerWorldPositions.blockCenter(miner.world(), at.x(), at.y(), at.z()), Optional.of(block),
            this.sites.ground().key(miner.world(), at.x(), at.y(), at.z()).orElse("minecraft:air"),
            this.authorization(miner, WorldActionKind.PLACE_BLOCK), MutationConstraints.strictSingleBlock(), true,
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()
        ));
        this.started(key, miner, submitted.value().map(WorldActionRequestId::value), submitted.code(),
            "Miner " + miner.resident().identityName() + " puts back the stair's tread at " + at.x() + "," + at.y() + "," + at.z()
                + " with " + block.value(),
            new Step(miner.actorId(), miner.world(), null, Stage.FILL, at, null, currentTick, false), currentTick);
    }

    private WorldActionAuthorization authorization(final VillagerResidentView miner, final WorldActionKind kind) {
        return new WorldActionAuthorization(
            VillagerOwnership.PLUGIN_KEY, miner.resident().owner().ownerKey(), Set.of(kind),
            PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)
        );
    }

    /** The first light a miner carries. */
    private static Optional<ItemKey> light(final Map<ItemKey, Integer> carried) {
        return ai.epic.villagers.role.VillagerGuardKit.LIGHTS.stream().filter(item -> carried.getOrDefault(item, 0) > 0).findFirst();
    }

    /** Starts storing one carried mined item, preferring storage in the village's normal work band. */
    private boolean deposit(final String key, final VillagerResidentView miner, final Map<ItemKey, Integer> carried, final long currentTick) {
        final int villageY = miner.villageCenter().getBlockY();
        final Optional<VillagerVillageFeatureCatalog.Feature> chest = this.catalog.features(key, VillagerVillageFeatureKind.STORAGE).stream()
            .filter(found -> found.worldId().equals(miner.world().getUID()) && !this.catalog.passedOver(found))
            .min(Comparator.comparing((VillagerVillageFeatureCatalog.Feature found) ->
                    Math.abs(found.y() - villageY) > VillagerFarmSites.MAX_CLIMB)
                .thenComparingDouble(found -> found.target().distanceSquared(miner.position())));
        if (chest.isEmpty()) {
            if (this.chestsFull.contains(key) && this.keepsSaid.add(miner.actorId())) {
                this.logger.warning("Miner " + miner.resident().identityName() + " keeps what it carries: no chest of village " + key
                    + " has room.");
            }
            return false;
        }
        for (Map.Entry<ItemKey, Integer> entry : carried.entrySet()) {
            if (!VillagerMineBlocks.drops().contains(entry.getKey()) || entry.getValue() <= 0) {
                continue;
            }
            // Caps stop the digging, not the storing: what is over a cap goes into the chests too and is spent first.
            final int amount = entry.getValue();
            this.release.accept(miner.actorId());
            final VillagerVillageFeatureCatalog.Feature found = chest.orElseThrow();
            this.depositChest.put(key, found);
            final ApiResult<ContainerTransferRequestId> submitted = this.inventory.submitContainerTransfer(new ContainerTransferRequest(
                VillagerOwnership.PLUGIN_KEY, miner.actorId(),
                VillagerWorldPositions.blockCenter(miner.world(), found.x(), found.y(), found.z()),
                ContainerTransferDirection.DEPOSIT, entry.getKey(), amount,
                java.util.Optional.empty(), java.util.Optional.empty(), java.util.Optional.empty()
            ));
            this.started(key, miner, submitted.value().map(ContainerTransferRequestId::value), submitted.code(),
                "Miner " + miner.resident().identityName() + " stores " + entry.getKey().value() + " x" + amount
                    + " at " + found.x() + "," + found.y() + "," + found.z(),
                new Step(miner.actorId(), miner.world(), null, Stage.DEPOSIT, null, null, currentTick, false), currentTick);
            return true;
        }
        return false;
    }

    private void started(
        final String key,
        final VillagerResidentView miner,
        final Optional<UUID> request,
        final String code,
        final String what,
        final Step step,
        final long currentTick
    ) {
        if (request.isEmpty()) {
            if (this.deferOreStance(key, step, code)) {
                return;
            }
            this.restUntil.put(key, currentTick + AFTER_FAILURE_TICKS);
            this.treadOutOfReach(key, step, code);
            final boolean passed = step.stage() == Stage.BREAK && step.cell().part() != VillagerQuarryLayout.Part.STAIR
                && CELL_REFUSALS.contains(code);
            // A torch Core will not place for the cell's own sake is left: asked again each time, it held the whole
            // quarry (live 2026-11-30 on the test server, Stonefield: 27 refusals of one torch, no stone dug).
            final boolean torchLeft = step.stage() == Stage.PLACE && !VillagerMutations.paused(code) && !VillagerMutations.notYet(code);
            if (torchLeft) {
                this.progress.torchRefused(key, step.cell());
            }
            // A chest with no place to stand by it is passed over a while, as a chest not reached is (live 2026-11-30,
            // the test server, Firholt: one chest refused the stand-in miner's deposits 22 times in two hours).
            final boolean chestPassed = step.stage() == Stage.DEPOSIT && NO_STANDPOINT.equals(code) && this.depositChest.containsKey(key);
            if (chestPassed) {
                this.catalog.unreachable(this.depositChest.get(key));
            }
            int beyond = 0;
            if (passed) {
                this.progress.pass(key, step.cell());
                // No place to stand by a branch cell means the cell before it still stands, and so for all beyond it.
                beyond = step.cell().part() == VillagerQuarryLayout.Part.BRANCH && "no_interaction_standpoint".equals(code)
                    ? this.progress.passRestOfArm(key, step.cell()) : 0;
            }
            this.logger.info(what + " refused: " + code + (passed ? "; the cell is passed" : torchLeft ? "; the torch is left"
                : chestPassed ? "; the chest is passed over a while" : "")
                + (beyond > 0 ? ", and the " + beyond + " beyond it in its branch" : "") + ".");
            return;
        }
        this.outcomes.watch(request.orElseThrow());
        this.steps.put(key, step.withRequest(request.orElseThrow()));
        this.logger.info(what + (step.stage() == Stage.BREAK
            ? " (actor=" + step.miner() + " break=" + request.orElseThrow() + ")." : "."));
    }

    /** Approaches without changing the quarry cursor. Work is selected again from live blocks after arrival. */
    private boolean approachWork(final String key, final VillagerResidentView miner,
                                       final VillagerQuarryLayout.Cell at, final long currentTick) {
        final World world = miner.world();
        final var mouth = this.progress.mouth(key);
        final var arrival = this.mouthArrivals.remove(key);
        final boolean completedMouthLeg = arrival != null && arrival.actor().equals(miner.actorId())
            && arrival.world().equals(world.getUID()) && arrival.mouth().equals(mouth) && arrival.work().equals(at);
        // Deep work is walked down to by known stair steps, a leg at a time; Core's own approach covers the last steps.
        final var quarry = this.progress.quarries().get(key);
        // After the walk to the mouth arrived the body stands at the mouth, whatever the capture says: its position is
        // read at most every reconciliation and may still lie on the way there, from where the stair has no leg down,
        // and the cut itself was then asked from the mouth (live 2026-11-29 on the test server: Robert, arrived at 769,81,489,
        // was sent straight for 769,16,424 and the walk failed its planning limit four minutes later).
        // A cell in or beside the iron branch is walked to by the stair down to its bottom step, and from there, or from
        // inside the tunnel, straight along the tunnel: a stair leg aimed past the bottom step would name no step.
        final Optional<VillagerQuarryLayout.Cell> entry = this.progress.branchEntry(key, at);
        final VillagerQuarryLayout.Cell via = entry.orElse(at);
        final boolean inTunnel = entry.isPresent() && miner.position() != null && !completedMouthLeg && this.progress.nearBranch(key,
            miner.position().getBlockX(), miner.position().getBlockY(), miner.position().getBlockZ());
        final Optional<VillagerQuarryLayout.Cell> down = miner.position() == null || quarry == null || inTunnel ? Optional.empty()
            : VillagerQuarryLayout.wayDown(quarry.x(), quarry.z(), quarry.surfaceY(), quarry.direction(),
                completedMouthLeg ? mouth.x() : miner.position().getBlockX(),
                completedMouthLeg ? mouth.y() : miner.position().getBlockY(),
                completedMouthLeg ? mouth.z() : miner.position().getBlockZ(), via,
                DOWN_LEG_STEPS, DOWN_NEAR_STEPS);
        final var goal = inTunnel ? at : down.orElseGet(() -> completedMouthLeg ? at
            : approachGoal(miner.position(), via, mouth).equals(mouth) && !via.equals(mouth) ? mouth : at);
        if (goal.equals(at) && world.isChunkLoaded(at.x() >> 4, at.z() >> 4)) {
            return false;
        }
        this.release.accept(miner.actorId());
        final var visit = VillagerNavigationRequests.visit(miner.actorId(),
            new Location(world, goal.x() + 0.5D, goal.y(), goal.z() + 0.5D), NavigationPriority.ROUTINE);
        // A walk whose goal lies below ground is asked direct. Under the surface preference of an ordinary visit, Core's
        // first step toward a goal it has not captured yet is a frontier on the surface (Core's session, 2026-11-29, from
        // the live plan of Dean's leg from the mouth: surface frontier 769/84/484; direct, stair step 8). The walk to
        // the mouth is overland and keeps the preference.
        final boolean below = down.isPresent() || goal.equals(at) && at.y() < mouth.y() - 2;
        final var submitted = this.navigation.submit(new NavigationRequest(visit.submitter(), visit.actorId(),
            visit.target(), visit.priority(), visit.mode(),
            below ? visit.constraints().withSurfaceRoutePreference(SurfaceRoutePreference.DIRECT) : visit.constraints(),
            goal.equals(at) ? WORK_APPROACH : VillagerNavigationRequests.VILLAGE_ARRIVAL, visit.groundGait()));
        if (submitted.value().isEmpty()) {
            this.restUntil.put(key, currentTick + AFTER_FAILURE_TICKS);
            this.explain(miner, "approach refused: " + submitted.code(), currentTick);
            return true;
        }
        final NavigationRequestId request = submitted.value().orElseThrow();
        this.walks.watch(request);
        this.steps.put(key, new Step(miner.actorId(), world, request.value(), Stage.APPROACH, goal, null,
            currentTick, false, null, goal.equals(at) ? null : at));
        this.logger.info("Miner " + miner.resident().identityName() + " approaches quarry work at "
            + goal.x() + "," + goal.y() + "," + goal.z()
            + (goal.equals(at) ? "" : (down.isPresent() ? " down the stair for " : " via the pit mouth for ")
                + at.x() + "," + at.y() + "," + at.z())
            + " (walk=" + request.value() + ").");
        return true;
    }

    /** A surface approach starts at the known stair mouth when the underground goal is far below it. */
    static VillagerQuarryLayout.Cell approachGoal(final Location from, final VillagerQuarryLayout.Cell work,
                                                 final VillagerQuarryLayout.Cell mouth) {
        if (from == null || work.y() >= mouth.y() - 2) {
            return work;
        }
        final double dx = from.getX() - mouth.x() - 0.5D;
        final double dz = from.getZ() - mouth.z() - 0.5D;
        if (dx * dx + dz * dz <= 4.0D && Math.abs(from.getY() - mouth.y()) <= 2.0D) {
            return work;
        }
        final int runX = work.x() - mouth.x();
        final int runZ = work.z() - mouth.z();
        final double runSquared = (double) runX * runX + (double) runZ * runZ;
        if (runSquared == 0.0D) {
            return mouth;
        }
        final double along = (dx * runX + dz * runZ) / runSquared;
        final double across = Math.hypot(dx - along * runX, dz - along * runZ);
        final double stairY = mouth.y() + along * (work.y() - mouth.y());
        // A miner standing in the column it digs next, or a step or two past it, is on the stair: after a pickup it
        // stands there (live 2026-11-29 on the test server: Dean, at 769,42,449 over its next cut 769,41,449, was sent forty
        // blocks up to the mouth).
        final double past = STAIR_END_BLOCKS / Math.sqrt(runSquared);
        return along >= -past && along <= 1.0D + past && across <= 4.0D && Math.abs(from.getY() - stairY) <= 4.0D
            ? work : mouth;
    }

    private void cancelApproach(final Step step) {
        final var id = new NavigationRequestId(step.request());
        this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, step.miner(), id);
        this.walks.forget(id);
    }

    private void endApproach(final String key, final Step step, final long currentTick) {
        final var id = new NavigationRequestId(step.request());
        final var outcome = this.walks.outcome(id);
        if (outcome.isEmpty() && currentTick < step.startedTick() + STEP_TIMEOUT_TICKS) {
            return;
        }
        this.steps.remove(key);
        if (outcome.isEmpty()) {
            this.cancelApproach(step);
        } else {
            this.walks.forget(id);
        }
        final var at = step.cell();
        if (outcome.filter(VillagerNavigationOutcomes.Outcome::arrived).isEmpty()
            || !step.world().isChunkLoaded(at.x() >> 4, at.z() >> 4)) {
            this.restUntil.put(key, currentTick + AFTER_FAILURE_TICKS);
            this.logger.info("Quarry approach in village " + key + " waits: "
                + outcome.map(result -> result.arrived() ? "target still unloaded" : result.code()).orElse("timed_out") + ".");
        } else {
            if (step.workAfterMouth() != null) {
                this.mouthArrivals.put(key, new MouthArrival(step.miner(), step.world().getUID(), at,
                    step.workAfterMouth(), currentTick + CHECK_PERIOD_TICKS));
            }
            this.nextPickupReview.remove(key);
            this.logger.info("Quarry approach in village " + key + " arrived at " + at.x() + "," + at.y() + "," + at.z()
                + " (actor=" + step.miner() + " walk=" + id.value() + ").");
        }
    }

    /** Records the original layout request before Core can admit a physical cut. */
    private boolean rememberBreak(final String key, final VillagerQuarryStore.Quarry cursor,
                                  final WorldActionRequest action, final VillagerQuarryLayout.Cell cell) {
        var intent = new VillagerQuarryStore.BreakIntent(action.requestId(), action.actorId(), action.target().worldId(),
            cursor.x(), cursor.z(), cursor.direction(), cursor.next(), new BlockCoordinate(cell.x(), cell.y(), cell.z()),
            action.expectedBlockKey());
        try {
            if (!this.store.beginBreak(key, intent)) return false;
            this.breakIntents.put(key, intent);
            return true;
        } catch (IOException failure) {
            this.breakStoreReady = false;
            this.logger.warning("Quarry break intent write failed: " + failure.getMessage());
            return false;
        }
    }

    private boolean releaseBreak(final String key, final WorldActionRequestId request) {
        try {
            if (!this.store.releaseBreak(key, request)) return false;
            this.breakIntents.remove(key);
            return true;
        } catch (IOException failure) {
            this.logger.warning("Quarry break intent release failed: " + failure.getMessage());
            return false;
        }
    }

    private boolean adoptBreak(final String key, final VillagerQuarryStore.BreakIntent intent) {
        final var cell = intent.target();
        final var receipt = VillagerBreakYield.receipt(this.worldActions, intent.request(), intent.actor(), intent.world(),
            cell.x(), cell.y(), cell.z()).filter(result -> result.beforeBlockKey().equals(intent.beforeBlock()));
        if (receipt.isEmpty()) return false;
        try {
            if (!this.store.adoptLayoutBreak(key, intent, receipt.orElseThrow().breakDrops())) return false;
            this.progress.adoptedLayoutBreak(key);
            this.breakIntents.remove(key);
            return true;
        } catch (IOException failure) {
            this.logger.warning("Quarry break adoption failed: " + failure.getMessage());
            return false;
        }
    }

    /**
     * Holds the cursor while an original layout request lacks a verified terminal result. A request Core has forgotten
     * whose block still stands is given up by {@link VillagerQuarryUnknownBreaks}, from {@link #tick}.
     */
    boolean recoverBreak(final String key, final long currentTick) {
        final var intent = this.breakIntents.get(key);
        if (intent == null) return false;
        if (this.adoptBreak(key, intent)) {
            this.pickupRecoveryChecked.remove(key);
            this.logger.info("Quarry in village " + key + " recovered original break " + intent.request().value() + ".");
            return false;
        }
        if (this.failedBreak(intent) && this.releaseBreak(key, intent.request())) {
            this.restUntil.put(key, currentTick + AFTER_FAILURE_TICKS);
            return false;
        }
        return true;
    }

    /**
     * Gives a previously unavailable original one new admission opportunity when the exact
     * loaded stack and its original free miner reappear. An already submitted review only
     * accepts its exact terminal receipt and asks Core to finish any confirmed debit. If the pickup
     * is unknown, retry uses the same ID and exact outstanding source. A review whose source is gone is retired with a
     * record by {@link VillagerQuarryLostDrops}, on its own schedule.
     * Core still verifies break provenance and performs the physical recovery.
     */
    private boolean recoverReviewedPickup(final String key, final List<VillagerResidentView> residents,
                                  final Set<ActorId> busy, final long currentTick) {
        try {
            final var retryable = new ArrayList<VillagerQuarryStore.OwedPickup>();
            for (final var owed : this.store.loadSubmittedPickupReviews(key)) {
                final var pickup = owed.pickup().orElseThrow();
                final var result = this.inventory.pickupReceipt(pickup);
                final var reconciled = debitRecoveryAvailable(result)
                    ? this.inventory.recoverTrackedPickup(VillagerOwnership.PLUGIN_KEY, pickup) : result;
                final var receipt = matchingPickup(reconciled, pickup, owed);
                if (receipt.isPresent()) {
                    this.store.settlePickup(key, receipt.orElseThrow());
                    this.nextPickupReview.put(key, currentTick + CHECK_PERIOD_TICKS);
                    return true;
                }
                if (result.code().equals("pickup_not_found")) retryable.add(owed);
            }
            retryable.addAll(this.store.loadUnsubmittedReviews(key));
            boolean held = false;
            for (final var owed : retryable) {
                final var miner = this.originalMiner(key, residents, Set.of(), owed);
                if (miner.isEmpty()) continue;
                final var source = miner.orElseThrow();
                if (busy.contains(source.actorId()) || !this.available(source.actorId())) {
                    held = true;
                    continue;
                }
                if (!(source.world().getEntity(owed.drop().entityId()) instanceof org.bukkit.entity.Item item)
                    || !item.isValid() || item.getPickupDelay() > 0) continue;
                final var at = item.getLocation();
                final var stack = item.getItemStack();
                if (!source.world().isChunkLoaded(at.getBlockX() >> 4, at.getBlockZ() >> 4)
                    || at.distanceSquared(source.position()) > PICKUP_RADIUS * PICKUP_RADIUS
                    || !owed.drop().item().value().equals(stack.getType().getKey().toString())
                    || owed.drop().amount() != stack.getAmount()) continue;
                if (this.submitRecovery(key, owed, source, currentTick)) {
                    this.pickupRecoveryChecked.remove(key);
                    return true;
                }
            }
            // A held original miner can try on its very next free check, before taking new work.
            if (!held) this.nextPickupReview.put(key, currentTick + 5 * CHECK_PERIOD_TICKS);
        } catch (IOException failure) {
            this.nextPickupReview.put(key, currentTick + 5 * CHECK_PERIOD_TICKS);
            this.logger.warning("Quarry reviewed pickup recovery failed: " + failure.getMessage());
        }
        return this.steps.containsKey(key);
    }

    private Optional<VillagerResidentView> originalMiner(final String key, final List<VillagerResidentView> residents,
                                                        final Set<ActorId> busy, final VillagerQuarryStore.OwedPickup owed) {
        return residents.stream().filter(view -> key.equals(view.villageKey())
            && view.actorId().equals(owed.actor()) && !busy.contains(view.actorId())
            && view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty() && view.position() != null
            && view.world().getUID().equals(owed.drop().worldId())
            && view.snapshot().providerKey().value().equals(owed.drop().bodyId().toString())).findFirst();
    }

    private boolean submitRecovery(final String key, final VillagerQuarryStore.OwedPickup owed,
                                   final VillagerResidentView miner, final long currentTick) throws IOException {
        final var original = new VillagerBreakYield(owed.origin(), owed.drop());
        final var previous = owed.pickup();
        final var result = previous.isPresent()
            ? this.inventory.retryTrackedPickup(VillagerOwnership.PLUGIN_KEY, previous.orElseThrow(),
                owed.actor(), owed.origin(), owed.drop(), PICKUP_RADIUS)
            : original.pickup(this.inventory, owed.actor(), PICKUP_RADIUS, "Quarry", this.logger);
        final var pickup = result.value().filter(id -> previous.isEmpty() || previous.orElseThrow().equals(id));
        if (pickup.isEmpty()) return false;
        this.followPickup(key, new Step(owed.actor(), miner.world(), null, Stage.PICKUP, null, null,
            currentTick, false), pickup.orElseThrow(), null, currentTick);
        if (previous.isEmpty()) this.store.recordPickup(key, owed.origin(), owed.drop(), pickup.orElseThrow());
        return true;
    }

    /** Gives each saved stack or partial remainder its own bounded recovery before ordinary stair work resumes. */
    boolean recoverPickup(final String key, final List<VillagerResidentView> residents,
                                  final Set<ActorId> busy, final long currentTick) {
        try {
            final var obligations = this.store.loadPickups(key);
            if (obligations.isEmpty()) {
                this.pickupRecoveryWindows.remove(key);
                return false;
            }
            final var owed = obligations.getFirst();
            final var window = this.pickupRecoveryWindows.compute(key, (village, previous) ->
                previous != null && previous.entity().equals(owed.drop().entityId()) && previous.amount() == owed.drop().amount()
                    ? previous : new PickupRecoveryWindow(owed.drop().entityId(), owed.drop().amount(), currentTick + AFTER_FAILURE_TICKS));
            final long deadline = window.deadline();
            this.explainVillage(key, "reconciling original drop " + owed.drop().entityId()
                + owed.pickup().map(id -> " with pickup " + id.value()).orElse(" before pickup submission")
                + " until tick " + deadline, currentTick);
            if (owed.pickup().isPresent()) {
                final var pickup = owed.pickup().orElseThrow();
                final var result = this.inventory.pickupReceipt(pickup);
                if (currentTick < deadline && debitRecoveryAvailable(result)) {
                    this.recoveringDebits.add(pickup);
                }
                final var reconciled = this.recoveringDebits.contains(pickup)
                    ? this.inventory.recoverTrackedPickup(VillagerOwnership.PLUGIN_KEY, pickup) : result;
                final var receipt = matchingPickup(reconciled, pickup, owed);
                if (receipt.isPresent()) {
                    this.store.settlePickup(key, receipt.orElseThrow());
                    this.recoveringDebits.remove(pickup);
                    return true;
                }
            } else {
                final var miner = this.originalMiner(key, residents, busy, owed);
                // The closing pass can be the original miner's first free turn.
                // Attempt the exact drop before treating the elapsed window as unavailable.
                if (miner.isPresent() && this.submitRecovery(key, owed, miner.orElseThrow(), currentTick)) return true;
            }
            if (currentTick >= deadline) {
                final String reason = owed.pickup().isPresent() ? "original_pickup_unconfirmed" : "original_drop_unavailable";
                this.store.reviewPickup(key, owed, reason);
                owed.pickup().ifPresent(this.recoveringDebits::remove);
                this.logger.warning("Quarry in village " + key + " retains original drop " + owed.drop().entityId()
                    + " for review: " + reason + ".");
            }
            return true;
        } catch (IOException failure) {
            this.pickupRecoveryChecked.remove(key);
            this.logger.warning("Quarry pickup recovery failed: " + failure.getMessage());
            return true;
        }
    }

    private static boolean debitRecoveryAvailable(final ApiResult<PickupReceipt> result) {
        return result.code().equals("break_pickup_credited_source_still_present")
            || result.code().equals("break_pickup_credit_and_debit_confirmed");
    }

    private static Optional<PickupReceipt> matchingPickup(final ApiResult<PickupReceipt> result,
                                                           final PickupRequestId pickup,
                                                           final VillagerQuarryStore.OwedPickup owed) {
        return result.value().filter(value ->
            value.requestId().equals(pickup) && value.actorId().equals(owed.actor())
            && value.itemEntity().equals(owed.drop().entityId()) && value.item().key().equals(owed.drop().item())
            && value.item().amount() <= owed.drop().amount());
    }

    private boolean failedBreak(final VillagerQuarryStore.BreakIntent intent) {
        return this.worldActions.status(intent.request()).value().filter(status -> status.requestId().equals(intent.request())
            && status.actorId().equals(intent.actor()) && status.state() == WorldActionState.FAILED).isPresent();
    }

    private void endStep(final String key, final Step step, final long currentTick) {
        if (step.stage() == Stage.APPROACH) {
            this.endApproach(key, step, currentTick);
            return;
        }
        final Optional<VillagerWorkOutcomes.Outcome> outcome = this.outcomes.outcome(step.request());
        if (outcome.isEmpty() && currentTick < step.startedTick() + STEP_TIMEOUT_TICKS) {
            return;
        }
        this.outcomes.forget(step.request());
        this.steps.remove(key);
        final boolean dugAnyway = outcome.isEmpty() && step.stage() == Stage.BREAK && step.world() != null
            && this.sites.ground().key(step.world(), step.cell().x(), step.cell().y(), step.cell().z())
                .map(VillagerMineBlocks::kind).orElse(VillagerMineBlocks.Kind.STOP) == VillagerMineBlocks.Kind.OPEN;
        final boolean completed = outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(dugAnyway);
        if (step.preempted() && !completed && step.stage() != Stage.BREAK) {
            // Cut short by another owner, not by the cell or chest: nothing is passed, rested, or marked.
            return;
        }
        if (step.stage() == Stage.FILL) {
            if (!completed) {
                this.restUntil.put(key, currentTick + AFTER_FAILURE_TICKS);
                this.logger.warning("Quarry tread at " + step.cell().x() + "," + step.cell().y() + "," + step.cell().z() + " in village "
                    + key + " was not put back: " + outcome.map(VillagerWorkOutcomes.Outcome::code).orElse("timed_out") + ".");
                this.treadOutOfReach(key, step, outcome.map(VillagerWorkOutcomes.Outcome::code).orElse("timed_out"));
            } else {
                this.progress.treadPutBack(key, step.cell());
            }
            return;
        }
        if (step.stage() == Stage.PLACE) {
            if (!completed && VillagerMutations.paused(outcome.map(VillagerWorkOutcomes.Outcome::code).orElse(""))) {
                // Core's pause says nothing about the cell: the torch is tried again, the cell is not passed.
                this.restUntil.put(key, currentTick + VillagerMutations.PROVENANCE_RETRY_TICKS);
                return;
            }
            this.progress.pass(key, step.cell());
            if (!completed) {
                this.logger.info("Quarry torch at " + step.cell().x() + "," + step.cell().y() + "," + step.cell().z() + " in village "
                    + key + " was not placed: " + outcome.map(VillagerWorkOutcomes.Outcome::code).orElse("timed_out") + ".");
            }
            return;
        }
        if (step.stage() == Stage.BREAK) {
            final var intent = this.breakIntents.get(key);
            if (intent != null && !completed && !this.failedBreak(intent)) return;
            if (intent != null && !completed && !this.releaseBreak(key, intent.request())) return;
            if (!step.preempted() || completed) {
                this.finishBreak(key, step, completed, outcome.map(VillagerWorkOutcomes.Outcome::code).orElse("timed_out"), currentTick);
            }
            return;
        }
        if (step.stage() == Stage.PICKUP && completed) {
            this.settlePickup(key, step);
            // The pickup walk may have brought the miner into range of a reviewed original.
            this.nextPickupReview.remove(key);
        }
        if (step.stage() == Stage.PICKUP && step.remaining() != null && !step.preempted() && outcome.isPresent()
            && this.pickNext(key, step, step.remaining(), currentTick)) {
            return;
        }
        if (step.stage() == Stage.DEPOSIT && completed) {
            this.chestsFull.remove(key);
            this.keepsSaid.remove(step.miner());
        }
        if (!completed) {
            if (step.stage() == Stage.DEPOSIT && this.depositChest.containsKey(key)
                && !VillagerMutations.paused(outcome.map(VillagerWorkOutcomes.Outcome::code).orElse(""))) {
                // A chest the miner did not reach, or that is full, is passed over for a while; the next deposit takes another.
                this.catalog.unreachable(this.depositChest.get(key));
                if (outcome.map(VillagerWorkOutcomes.Outcome::code).orElse("").contains(CONTAINER_FULL)) {
                    this.chestsFull.add(key);
                }
            }
            this.restUntil.put(key, currentTick + AFTER_FAILURE_TICKS);
            this.logger.info("Quarry " + step.stage().name().toLowerCase(java.util.Locale.ROOT) + " in village " + key
                + " ended without success: " + outcome.map(VillagerWorkOutcomes.Outcome::code).orElse("timed_out") + ".");
        }
    }

    private boolean deferOreStance(final String key, final Step step, final String code) {
        if (step.stage() != Stage.BREAK || !code.equals("no_interaction_standpoint")
            || !this.progress.deferOreStance(key, step.cell())) {
            return false;
        }
        final var cell = step.cell();
        this.logger.info("Quarry in village " + key + " defers exposed ore at "
            + cell.x() + "," + cell.y() + "," + cell.z() + " until a nearby cut opens access.");
        return true;
    }

    /**
     * Counts a try at a missing tread that Core could bring nobody within reach of, against that tread: the fill had no
     * stand point or its approach timed out or failed, or the wall block dug for it had none. At the last try
     * {@link VillagerQuarryProgress#treadTryFailed} ends the stair, so neither is asked for ever (live 2026-11-29 on
     * the test server, Firholt: one wall block refused ninety times in a day, every fill timed out). Any other failure, a pause
     * or a cancelled walk among them, is the miner's moment and not the tread's, and is only tried again.
     */
    private void treadOutOfReach(final String key, final Step step, final String code) {
        if (VillagerMutations.paused(code) || !(code.contains("no_interaction_standpoint")
            || code.contains("approach_timed_out") || code.contains("approach_failed_"))) {
            return;
        }
        if (step.stage() == Stage.FILL) {
            this.progress.treadTryFailed(key, step.cell());
        } else if (step.stage() == Stage.BREAK) {
            this.progress.treadSourceFailed(key, step.cell());
        }
    }

    /** Retries interrupted tool selection or advances the completed work, queues ore and collects the drops. */
    private void finishBreak(final String key, final Step step, final boolean completed, final String code, final long currentTick) {
        final VillagerQuarryLayout.Cell cell = step.cell();
        if (!completed && VillagerMutations.notYet(code)) {
            // Core could not judge whose block it is yet: the cell is not passed, and the dig is tried again.
            this.restUntil.put(key, currentTick + VillagerMutations.PROVENANCE_RETRY_TICKS);
            return;
        }
        if (!completed && ("held_tool_changed".equals(code) || "world_action_failed_held_tool_changed".equals(code))) {
            // Core rejected the work before cutting. The next turn can select its tool and retry this cell.
            this.restUntil.put(key, currentTick + AFTER_FAILURE_TICKS);
            this.logger.info("Quarry dig at " + cell.x() + "," + cell.y() + "," + cell.z() + " in village " + key
                + " waits for another attempt after the miner's held tool changed.");
            return;
        }
        if (!completed && this.deferOreStance(key, step, code)) {
            return;
        }
        final var intent = this.breakIntents.get(key);
        if (intent != null) {
            if (!completed || !intent.request().value().equals(step.request()) || !this.adoptBreak(key, intent)) return;
        } else {
            this.progress.pass(key, cell);
        }
        if (!completed && VillagerMutations.playerPlaced(code)) {
            // the maintainer's rule: a player's block is not an actor's to break; the quarry digs on around it.
            this.logger.warning("Quarry in village " + key + " leaves the block at " + cell.x() + "," + cell.y() + "," + cell.z()
                + " standing: a player placed it; the cell is passed.");
            return;
        }
        if (!completed) {
            if (step.stage() == Stage.DEPOSIT && this.depositChest.containsKey(key)) {
                // A chest the miner did not reach is passed over for a while; the next deposit takes another.
                this.catalog.unreachable(this.depositChest.get(key));
            }
            this.restUntil.put(key, currentTick + AFTER_FAILURE_TICKS);
            this.treadOutOfReach(key, step, code);
            this.logger.info("Quarry dig at " + cell.x() + "," + cell.y() + "," + cell.z() + " in village " + key
                + " ended without success: " + code + "; the cell is passed.");
            return;
        }
        this.countDig(step.miner());
        final World world = step.world();
        // Dirt it uncovers is followed while the chests take dirt ("miners can mine dirt and bring it to
        // the surface"); stored like any block it mines, it serves plots, pits and fill.
        // A web beside it is cut by a miner with a sword (Minds, as director, 2026-11-14); one with none leaves it, said once:
        // no order makes a miner a sword, so the web waits for a miner that has one.
        final List<VillagerQuarryLayout.Cell> websLeft = this.progress.queueOres(key, world, cell,
            this.stock.accepts(key, world, VillagerDirtPit.DIRT, currentTick), sword(this.counts(step.miner())).isPresent());
        for (VillagerQuarryLayout.Cell left : websLeft) {
            this.websLeft.computeIfAbsent(key, ignored -> new java.util.LinkedHashSet<>()).add(left);
            this.webMiner.put(key, step.miner());
            if (this.websNoted.add(key + "|" + left.x() + "," + left.y() + "," + left.z())) {
                this.logger.info("Quarry in village " + key + " uncovers a cobweb at " + left.x() + "," + left.y() + "," + left.z()
                    + " and leaves it: its miner carries no sword, the one tool a web drops string to"
                    + (this.wantsString.test(key) ? "; the village needs more string, so the miner asks for a sword."
                        : "."));
            }
        }
        if (step.preempted()) {
            return;
        }
        final var origin = new WorldActionRequestId(step.request());
        if (VillagerWebString.STRING.equals(step.drop())) {
            VillagerWebString.pickup(this.worldActions, this.inventory, step.miner(), origin,
                VillagerWorldPositions.blockCenter(world, cell.x(), cell.y(), cell.z()), PICKUP_RADIUS)
                .value().ifPresent(id -> this.followPickup(key, step, id, null, currentTick));
            return;
        }
        final var attempts = new ArrayDeque<DropAttempt>();
        if (step.drop() != null) {
            VillagerBreakYield.read(this.worldActions, origin, step.miner(), world.getUID(), cell.x(), cell.y(), cell.z())
                .forEach(yield -> attempts.addLast(new DropAttempt(yield, cell)));
        }
        final List<DeferredDrop> deferred = this.deferredDrops.get(key);
        if (deferred != null && !code.equals("timed_out")) {
            deferred.removeIf(drop -> {
                if (drop.expires() <= currentTick) {
                    return true;
                }
                if (drop.openedBy(step)) {
                    attempts.addLast(new DropAttempt(drop.yield(), null));
                    return true;
                }
                return drop.source().part() == VillagerQuarryLayout.Part.STAIR;
            });
        }
        this.pickNext(key, step, attempts, currentTick);
    }

    /**
     * Asks Core for each drop in turn by its plain pickup, with no caller-chosen stance. A stance carries protected
     * ground, which is for farmland: Core then walks on ground only, with no jump and no drop past its step height, and
     * on a stair, where every move is a one-block rise or drop, that walk ends at once (live 2026-11-29 on the test server: six
     * such pickups ended {@code pickup_failed_approach_failed_first=none}, each costing the quarry its wait after a
     * failure). A drop Core refuses for where it lies is kept by {@link #retainFootingRefusal} instead.
     */
    private boolean pickNext(final String key, final Step step, final ArrayDeque<DropAttempt> remaining,
                             final long currentTick) {
        while (!remaining.isEmpty()) {
            final var attempt = remaining.removeFirst();
            if (attempt.source() != null && attempt.source().part() == VillagerQuarryLayout.Part.BRANCH) {
                final var original = attempt.yield();
                try {
                    this.store.retainBranchPickup(key, new VillagerQuarryStore.OwedPickup(
                        original.origin(), step.miner(), original.stack(), Optional.empty()));
                } catch (IOException failure) {
                    this.logger.warning("Quarry branch pickup obligation write failed: " + failure.getMessage());
                    continue;
                }
            }
            final var result = attempt.yield().pickup(this.inventory, step.miner(), PICKUP_RADIUS, "Quarry", this.logger);
            if (result.value().isPresent()) {
                final var pickup = result.value().orElseThrow();
                try {
                    this.store.recordPickup(key, attempt.yield().origin(), attempt.yield().stack(), pickup);
                } catch (IOException failure) {
                    this.logger.warning("Quarry pickup intent write failed: " + failure.getMessage());
                }
                this.followPickup(key, step, pickup, remaining, currentTick);
                return true;
            }
            final var yield = attempt.yield();
            this.logger.info("Quarry pickup refused: actor=" + step.miner() + " break=" + yield.origin().value()
                + " entity=" + yield.stack().entityId() + " item=" + yield.stack().item().value()
                + " spawned=" + yield.stack().amount() + " code=" + result.code());
            if (attempt.source() != null && result.code().equals("item_not_at_a_standing_place")) {
                this.retainFootingRefusal(key, step, attempt, currentTick);
            }
        }
        return false;
    }

    /** Retains the exact refused item and schedules an opening-cut retry where applicable. */
    private void retainFootingRefusal(final String key, final Step step, final DropAttempt attempt, final long currentTick) {
        final var part = attempt.source().part();
        final var yield = attempt.yield();
        final var owed = new VillagerQuarryStore.OwedPickup(yield.origin(), step.miner(), yield.stack(), Optional.empty());
        try {
            if (part == VillagerQuarryLayout.Part.PIT) {
                this.store.reviewPickup(key, owed, "original_drop_unavailable");
            }
        } catch (IOException failure) {
            this.logger.warning("Quarry pickup review write failed: " + failure.getMessage());
        }
        if (part == VillagerQuarryLayout.Part.STAIR || part == VillagerQuarryLayout.Part.BRANCH) {
            this.deferredDrops.computeIfAbsent(key, ignored -> new ArrayList<>())
                .add(new DeferredDrop(yield, attempt.source(), step.miner(), step.world().getUID(),
                    currentTick + DROP_WAIT_TICKS));
        }
    }

    private void settlePickup(final String key, final Step step) {
        final var request = new PickupRequestId(step.request());
        this.inventory.pickupReceipt(request).value()
            .filter(receipt -> receipt.requestId().equals(request) && receipt.actorId().equals(step.miner()))
            .ifPresent(receipt -> {
                try {
                    this.store.settlePickup(key, receipt);
                } catch (IOException failure) {
                    this.logger.warning("Quarry pickup settlement failed: " + failure.getMessage());
                }
            });
    }

    private void followPickup(final String key, final Step step, final PickupRequestId id,
                              final ArrayDeque<DropAttempt> remaining, final long currentTick) {
        this.outcomes.watch(id.value());
        this.steps.put(key, new Step(step.miner(), step.world(), id.value(), Stage.PICKUP, null, null, currentTick, false, remaining, null));
    }

    /**
     * @param wantsString whether a village, by key, needs more string for a workshop order: there a miner
     *     that left a web for want of a sword asks for one
     */
    public void swordForWebsWhere(final java.util.function.Predicate<String> wantsString) {
        this.wantsString = java.util.Objects.requireNonNull(wantsString, "wantsString");
    }

    /**
     * Sets which villages need iron their chests do not hold, where a quarry dug to its stair's bottom digs an iron
     * branch on from it ({@link VillagerIronBranch}; "Miners seek ore").
     *
     * @param wantsIron whether a village, by key, needs iron now; read once per look at a quarry's bottom
     */
    public void ironBranchWhere(final java.util.function.Predicate<String> wantsIron) {
        this.wantsIron = java.util.Objects.requireNonNull(wantsIron, "wantsIron");
    }

    /**
     * Sets which miners are home from their mountain tunnel ({@link VillagerMountainIron}): the quarry stores what such a
     * miner carries by its ordinary deposit, all of it, whatever its day's budget, and digs nothing with it meanwhile.
     *
     * @param storesOnly whether a miner only stores now
     */
    void storesOnly(final java.util.function.Predicate<ActorId> storesOnly) {
        this.storesOnly = java.util.Objects.requireNonNull(storesOnly, "storesOnly");
    }

    /** @return a sword the resident carries, or empty */
    private static Optional<ItemKey> sword(final Map<ItemKey, Integer> carried) {
        return carried.entrySet().stream().filter(entry -> entry.getKey().value().endsWith("_sword") && entry.getValue() > 0)
            .map(Map.Entry::getKey).findFirst();
    }

    private void countDig(final ActorId miner) {
        final long[] day = this.dug.computeIfAbsent(miner, ignored -> new long[] {Long.MIN_VALUE, 0L});
        day[1]++;
    }

    private int dugToday(final VillagerResidentView miner) {
        final long today = Math.floorDiv(miner.world().getFullTime(), DAY_TICKS);
        final long[] day = this.dug.computeIfAbsent(miner.actorId(), ignored -> new long[] {today, 0L});
        if (day[0] != today) {
            day[0] = today;
            day[1] = 0L;
        }
        return (int) day[1];
    }

    private boolean available(final ActorId actorId) {
        return List.of(ActorCapability.BLOCK_BREAKING, ActorCapability.ITEM_PICKUP).stream()
            .allMatch(capability -> this.capabilities.availability(actorId, capability).value()
                .map(CapabilityAvailability::available).orElse(false));
    }

    /** Quantities only, for the web-cutting sword check; an unreadable bag holds no sword. */
    private Map<ItemKey, Integer> counts(final ActorId actorId) {
        return this.inventory.aggregateCounts(actorId).value().orElse(Map.of());
    }

    private Map<ItemKey, Integer> carried(final ActorId actorId) {
        return new HashMap<>(this.inventory.snapshot(actorId).value().map(InventorySnapshot::aggregateCounts).orElse(Map.of()));
    }

    private int carriedMined(final ActorId actorId) {
        return this.carried(actorId).entrySet().stream()
            .filter(entry -> VillagerMineBlocks.drops().contains(entry.getKey()))
            .mapToInt(Map.Entry::getValue).sum();
    }

    /** What a running step does. */
    /** The current original stack's bounded boot recovery, in server ticks. */
    private record PickupRecoveryWindow(UUID entity, int amount, long deadline) { }

    /** The original cut determines how a refused stack is retained. A deferred retry has no source cell. */
    private record DropAttempt(VillagerBreakYield yield, VillagerQuarryLayout.Cell source) { }

    /**
     * Boot-local record of an exact refused drop. A stair drop waits for the next cut directly
     * below it. A side drop can wait across unrelated cuts for a nearby opening.
     */
    private record DeferredDrop(VillagerBreakYield yield, VillagerQuarryLayout.Cell source, ActorId miner,
                             UUID world, long expires) {
        boolean openedBy(Step step) {
            var cell = step.cell();
            if (!miner.equals(step.miner()) || !world.equals(step.world().getUID())) {
                return false;
            }
            if (source.part() == VillagerQuarryLayout.Part.STAIR) {
                return cell.part() == VillagerQuarryLayout.Part.STAIR
                    && cell.x() == source.x() && cell.y() == source.y() - 1 && cell.z() == source.z();
            }
            return Math.abs(cell.x() - source.x()) + Math.abs(cell.y() - source.y())
                + Math.abs(cell.z() - source.z()) <= 4;
        }
    }

    private static final long DROP_WAIT_TICKS = 200;
    private final Map<String, List<DeferredDrop>> deferredDrops = new HashMap<>();

    private enum Stage { APPROACH, BREAK, PLACE, FILL, PICKUP, DEPOSIT }

    /** One server-thread handoff to the same miner and cut after Core accepts the pit-mouth arrival. */
    private record MouthArrival(ActorId actor, UUID world, VillagerQuarryLayout.Cell mouth,
                                VillagerQuarryLayout.Cell work, long expires) {}

    /**
     * One village's step in Core: the miner and its world, the request, what it does and to which cell.
     *
     * @param preempted whether another owner has the miner and the step only finishes in Core
     * @param workAfterMouth cut to reconsider after a successful intermediate approach
     */
    private record Step(
        ActorId miner, World world, UUID request, Stage stage, VillagerQuarryLayout.Cell cell, ItemKey drop, long startedTick,
        boolean preempted, ArrayDeque<DropAttempt> remaining, VillagerQuarryLayout.Cell workAfterMouth
    ) {
        private Step(final ActorId miner, final World world, final UUID request, final Stage stage,
                     final VillagerQuarryLayout.Cell cell, final ItemKey drop, final long startedTick, final boolean preempted) {
            this(miner, world, request, stage, cell, drop, startedTick, preempted, null, null);
        }

        private Step withRequest(final UUID id) {
            return new Step(this.miner, this.world, id, this.stage, this.cell, this.drop, this.startedTick, this.preempted, this.remaining, this.workAfterMouth);
        }

        private Step preempt() {
            return new Step(this.miner, this.world, this.request, this.stage, this.cell, this.drop, this.startedTick, true, this.remaining, this.workAfterMouth);
        }
    }
}
