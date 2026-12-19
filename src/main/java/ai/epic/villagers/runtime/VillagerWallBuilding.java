package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.capability.ActorCapability;
import ai.epic.core.api.capability.CapabilityAvailability;
import ai.epic.core.api.capability.CapabilityService;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.behavior.VillagerRolePolicyCatalog;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.plan.VillagerPlanBlocks;
import ai.epic.villagers.plan.VillagerRepairItems;
import ai.epic.villagers.subject.VillagerOwnership;
import ai.epic.villagers.wall.VillagerWallCells;
import ai.epic.villagers.wall.VillagerWallPalette;
import ai.epic.villagers.wall.VillagerWallPlan;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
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
 * Has each village's builders build its planned wall (two blocks stacked with a
 * fence or wall on top and a light every few blocks, in the village's own blocks; trees and plants on
 * the line cleared; built section by section as stock arrives; carpenters and masons first, any idle
 * civilian when no builder is free, guards keep guarding).
 *
 * <p>The plan ({@link VillagerWallPlans}) is laid out as cells in build order
 * ({@link VillagerWallCells}). Each village reuses that ordered layout while its immutable plan and light-post cells
 * agree. A changed input starts a fresh cell scan after any previously submitted operation ends. The posts come first once
 * {@link VillagerLightPosts} knows them (three fences and the village's light, the maintainer's light posts). Every {@link #CHECK_PERIOD_TICKS} each village whose alarm is down
 * looks from its first unfinished cell on, at most {@link #SCAN_CELLS} cells a pass, past cells
 * already built (read live, loaded chunks only), and gives the first cell left to a free builder
 * ({@link VillagerRepairs#BUILDER_ROLES} first, then any idle civilian, never a guard nor a farmer,
 * herder, forester or miner, who has work of its own; {@link #producer}), one job per
 * village. A cell whose chunk is unloaded is walked to first (a routine navigation to ground beside its column's
 * foot, which loads its chunk; {@link #beside}), and again when its builder, taken elsewhere since, is no longer
 * within {@link #NEAR_BLOCKS} of it; a column whose walk is refused or fails, or that is still unloaded with its
 * builder standing by it after the walk, waits whole for {@link #SKIP_TICKS}, and its village's wall for
 * {@link #AFTER_WALK_FAILURE_TICKS}; a walk refused while Core has paused route planning only rests the
 * village's wall, and one Core ended with the typed reason {@code INCOMPLETE_WORLD_DATA} is only tried again after
 * {@link #RETRY_WALK_TICKS}; a walk still running after {@link #WALK_TIMEOUT_TICKS} is cancelled. There, what
 * stands in the cell is broken first ({@code BREAK_BLOCK} with approach) when it is a plant, leaves, a
 * log, snow or natural ground; any other block (part of a building) is left and the cell passed over, and so is a
 * log its village's plan records ({@link #recordedBlocks}), which is a house's and not a tree's.
 * A cell then empty is filled with the palette's block in its state ({@code PLACE_BLOCK} with
 * approach and {@code placedState}); a gate's opening is only cleared, and a lantern the builder does
 * not carry is a torch instead (a torch counts as the lantern built). The builder needs the block's
 * item for the cells of the same block just ahead, at most {@link #BATCH_ITEMS}, as a {@code NEED}
 * wish ({@link #wishes}, merged into its wishlist) that the storehouse, its neighbours and the crafters
 * fill. Stone and lights are never changed, but a fence, fence gate or planks may be of any wood (
 * "Any wood on hand"; {@link VillagerWallPalette#sameWoodenPiece}): the builder sets the piece in a wood it carries,
 * a cell holding it in another wood is built, and the need accepts every wood, first the one its village's chests
 * hold ({@link #villageStock}, {@link VillagerWallPalette#woodToAsk}), which is what a crafter then makes.
 * A cell whose block the builder lacks does not hold the wall (
 * "Whatever is on hand"): the builder takes the first unfinished cell it can do now with what it carries
 * ({@link #onHand}), and the blocks the others lack stay wished for. Only when no cell can be done does the job
 * wait for its items. A job that waits {@link #WAIT_TICKS} for its
 * items, or whose step is refused, fails or outlives {@link #STEP_TIMEOUT_TICKS}, ends and its cell
 * waits {@link #SKIP_TICKS}, twice as long each further time, at most {@link #SKIP_LIMIT_TICKS}, while the
 * wall goes on with its other cells; after {@link #UNREACHED_SAID_AFTER} steps in a row that could not bring a
 * builder within reach of a cell, one line says so. A
 * job's builder is chosen, and each next step submitted, only while no other owner drives it; the
 * host may {@link #preempt} a job whose builder a conversation hold takes, which cancels its walk or
 * world action. The original builder and cell remain reserved while Core settles an
 * uncancellable step, then the next scan checks the actual cell. A job with no step in Core whose builder is
 * no longer a resident of the village ends. For {@link #HOLD_TICKS} after a step that went
 * well its builder still counts as at the wall ({@link #sessionActorIds}) and is given the next cell, unless it
 * carries nothing the wall takes or another owner has it. Progress
 * is kept in memory: after a restart each village scans again from its first cell. Within a run the scan
 * never looks back by itself, so a set cell behind it that a creeper blast or an Enderman removes is handed
 * to {@link #damaged}, which moves the scan back to it. Each step, cut
 * and refusal is logged.</p>
 *
 * <p>What each read found is remembered by cell ({@link VillagerWallSurvey}), for the line {@link VillagerWallDays}
 * says each day ({@link #days}, {@link #progress}) and for {@link #reserved}: the blocks the cells not read built
 * take stay out of the own chest and the idle chest trip of whoever is the wall's builder, or was within
 * {@link #BUILDER_TICKS}. Server-thread only.</p>
 */
public final class VillagerWallBuilding {
    static final long CHECK_PERIOD_TICKS = 40L;
    static final int SCAN_CELLS = 256;
    static final int BATCH_ITEMS = 32;
    static final long WAIT_TICKS = 6_000L;
    static final long STEP_TIMEOUT_TICKS = 6_000L;
    /** How long a walk to the work may run before it is cancelled and the work tried again. */
    static final long WALK_TIMEOUT_TICKS = 2_400L;
    static final long SKIP_TICKS = 6_000L;
    /** The longest a failing cell waits, however often it failed. */
    static final long SKIP_LIMIT_TICKS = 288_000L;
    /** The four cells beside a column, where a builder may stand to work on it. */
    private static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
    /** How long a village's wall rests after a builder could not walk to it, or Core paused route planning. */
    static final long AFTER_WALK_FAILURE_TICKS = 600L;
    /** How long a walk that Core's capture could not follow yet waits before it is tried again. */
    static final long RETRY_WALK_TICKS = 100L;
    static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(10);
    static final String PURPOSE = "villagers_wall";
    /** How long a builder's wish for blocks it lacks stands after the last look that found them missing: a minute. */
    static final long WANTED_TICKS = 1_200L;
    /** How often a village whose builder carries nothing the wall can use looks over its whole wall again. */
    static final long ON_HAND_TICKS = 200L;
    /** The most cells one look for a cell to build reads. */
    static final int ON_HAND_CELLS = 4_096;
    static final ItemKey LANTERN = new ItemKey("minecraft:lantern");
    static final ItemKey TORCH = new ItemKey("minecraft:torch");
    /**
     * How long after a step that went well its builder still counts as at the wall: two checks and two host passes,
     * the most that lies between a step's end and the start of the step after it.
     */
    static final long HOLD_TICKS = 2L * CHECK_PERIOD_TICKS + 20L;
    /** How long after its last wall job a resident's wall blocks are kept from storing: a game day. */
    static final long BUILDER_TICKS = 24_000L;
    /** How far from a column, on the ground plan, its builder still stands by it, in blocks. */
    static final double NEAR_BLOCKS = 4.0D;
    /** How many steps in a row fail their approach to a cell before the wall says that nobody can reach it. */
    static final int UNREACHED_SAID_AFTER = 3;

    /** Reads cells in loaded chunks, replaceable in tests. */
    public interface Cells {
        /** @return the block data, empty when the chunk is not loaded */
        Optional<String> blockData(World world, int x, int y, int z);
    }

    /** Whether a village's recorded plan holds a block in a cell ({@link VillagerVillagePlans#records}). */
    @FunctionalInterface
    public interface Recorded {
        /** @return true when the village keeps a block of one of its buildings there */
        boolean records(String villageKey, int x, int y, int z);
    }

    private final NavigationService navigation;
    private final VillagerNavigationOutcomes walks;
    private final WorldActionService worldActions;
    private final InventoryService inventory;
    private final CapabilityService capabilities;
    private final VillagerWorkOutcomes outcomes;
    private final Function<String, Optional<VillagerWallPlan>> plans;
    private final Function<String, List<VillagerWallCells.Cell>> posts;
    private final Cells cells;
    private final Consumer<ActorId> release;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final Map<String, Layout> layouts = new HashMap<>();
    private final Map<String, Integer> cursor = new HashMap<>();
    private final Map<String, Long> skipUntil = new HashMap<>();
    /** How often each cell failed since the process started; each failure doubles its wait. */
    private final Map<String, Integer> misses = new HashMap<>();
    /** Walks started to each village's column, by village key and column: which side of it the next walk aims at. */
    private final Map<String, Integer> walkSides = new HashMap<>();
    private final Map<String, Long> restUntil = new HashMap<>();
    private final Map<String, Job> jobs = new HashMap<>();
    /** What each village's unfinished cells need that its builder does not carry, wished for while it builds what it can. */
    private final Map<String, Wanted> wanted = new HashMap<>();
    private final Map<String, Long> nextOnHandTick = new HashMap<>();
    /** Each village's builder between two steps, held for the wall until the tick given ({@link #HOLD_TICKS}). */
    private final Map<String, Hold> holds = new HashMap<>();
    /** When each resident last had a wall job, and of which village, kept for {@link #BUILDER_TICKS}. */
    private final Map<ActorId, Builder> builders = new HashMap<>();
    /** What was last read of each cell of a village's current layout; forgotten with the layout. */
    private final VillagerWallSurvey survey = new VillagerWallSurvey();
    /** How many steps in a row failed their approach to each cell. */
    private final Map<String, Integer> unreached = new HashMap<>();
    /** The logs and planks each village's chests held at the last look, read again after {@link #ON_HAND_TICKS}. */
    private final Map<String, WoodStock> woodStock = new HashMap<>();
    private Function<String, Map<ItemKey, Integer>> chests = village -> Map.of();
    private Recorded recorded = (village, x, y, z) -> false;
    private VillagerWallDays days;
    private long nextCheckTick = Long.MIN_VALUE;
    private long lastTick = Long.MIN_VALUE;
    /** Once every exact current layout cell was physically observed built, its boundary is established.
     * A plan alone, skipped/unread cells, or a changed same-size layout never certifies completion. */
    Optional<VillagerWallPlan> observedBuiltBoundary(String village) {
        final Layout layout = this.layouts.get(village);
        if (layout == null || layout.cells().isEmpty() || this.cursor.getOrDefault(village, 0) < layout.cells().size()) {
            return Optional.empty();
        }
        return this.plans.apply(village).filter(plan -> layout.matches(plan, this.posts.apply(village)));
    }

    /**
     * Creates the owner.
     *
     * @param navigation Core navigation, for the walk to a far cell
     * @param walks walk ends learned from Core events
     * @param worldActions Core world actions, for clearing and placing
     * @param inventory Core inventory, for what builders carry and hold
     * @param capabilities Core capabilities, for whether placement is available
     * @param outcomes world-action ends learned from Core events
     * @param plans a village's wall plan ({@link VillagerWallPlans#plan})
     * @param posts a village's light post cells, built before the wall ({@link VillagerLightPosts#cells})
     * @param cells live block reads
     * @param release ends a builder's patrol or feature visit before a step walks it
     * @param clock wall clock for authorization expiry
     * @param logger plugin logger
     */
    public VillagerWallBuilding(
        final NavigationService navigation,
        final VillagerNavigationOutcomes walks,
        final WorldActionService worldActions,
        final InventoryService inventory,
        final CapabilityService capabilities,
        final VillagerWorkOutcomes outcomes,
        final Function<String, Optional<VillagerWallPlan>> plans,
        final Function<String, List<VillagerWallCells.Cell>> posts,
        final Cells cells,
        final Consumer<ActorId> release,
        final Supplier<Instant> clock,
        final Logger logger
    ) {
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.walks = Objects.requireNonNull(walks, "walks");
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.capabilities = Objects.requireNonNull(capabilities, "capabilities");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.plans = Objects.requireNonNull(plans, "plans");
        this.posts = Objects.requireNonNull(posts, "posts");
        this.cells = Objects.requireNonNull(cells, "cells");
        this.release = Objects.requireNonNull(release, "release");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** @return the production reader over Paper blocks in loaded chunks */
    public static Cells paper() {
        return (world, x, y, z) -> world.isChunkLoaded(x >> 4, z >> 4)
            ? Optional.of(world.getBlockAt(x, y, z).getBlockData().getAsString())
            : Optional.empty();
    }

    /**
     * @param chests what a village's storage chests hold, by item; a need for a wooden piece names first the wood
     *     they hold ({@link VillagerWallPalette#woodToAsk}). Unset, the palette's own wood is asked for.
     */
    void villageStock(final Function<String, Map<ItemKey, Integer>> chests) {
        this.chests = Objects.requireNonNull(chests, "chests");
    }

    /** @param recorded whether a village's plan records a block in a cell; a log it records is not cleared. Unset, none is. */
    void recordedBlocks(final Recorded recorded) {
        this.recorded = Objects.requireNonNull(recorded, "recorded");
    }

    /** @param days says each village's progress once a game day and counts the blocks set; unset, nothing is said */
    void days(final VillagerWallDays days) {
        this.days = Objects.requireNonNull(days, "days");
    }

    /**
     * Ends finished steps and, once a check is due, gives each village's next cell to a builder.
     *
     * @param currentTick server tick
     * @param capture the capture every coordinator reads
     * @param alarmed villages whose alarm is up
     * @param busy residents other owners drive now
     */
    public void tick(final long currentTick, final VillagerResidentCapture capture, final Set<String> alarmed, final Set<ActorId> busy) {
        this.holds.values().removeIf(hold -> hold.until() < currentTick);
        if (!capture.complete()) {
            return;
        }
        this.lastTick = currentTick;
        this.builders.values().removeIf(builder -> builder.tick() + BUILDER_TICKS < currentTick);
        this.jobs.forEach((key, job) -> this.builders.put(job.builder, new Builder(key, currentTick)));
        for (Map.Entry<String, Job> entry : Map.copyOf(this.jobs).entrySet()) {
            this.endStep(entry.getKey(), entry.getValue(), currentTick);
        }
        this.skipUntil.values().removeIf(until -> until <= currentTick);
        if (this.days != null) {
            this.days.tick(capture, this::progress);
        }
        if (currentTick < this.nextCheckTick) {
            return;
        }
        this.nextCheckTick = currentTick + CHECK_PERIOD_TICKS;
        // A builder another owner has taken since its last step is the wall's no longer.
        this.holds.values().removeIf(hold -> busy.contains(hold.builder()));
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final String key = village.key();
            final Optional<VillagerWallPlan> plan = this.plans.apply(key);
            final Job previousJob = this.jobs.get(key);
            if (plan.isEmpty() || alarmed.contains(key) || previousJob != null && previousJob.pending != null
                || currentTick < this.restUntil.getOrDefault(key, Long.MIN_VALUE)) {
                continue;
            }
            final Layout old = this.layouts.get(key);
            final Layout layout = Layout.current(old, plan.orElseThrow(), this.posts.apply(key), VillagerWallCells::cells);
            final var wall = layout.cells();
            if (old != layout) {
                this.layouts.put(key, layout);
                this.cursor.remove(key);
                this.jobs.remove(key);
                this.wanted.remove(key);
                this.survey.forget(key);
                this.holds.remove(key);
            }
            final List<VillagerResidentView> free = capture.residents().stream()
                .filter(view -> view.villageKey().equals(key) && view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty())
                .filter(view -> view.position() != null && !busy.contains(view.actorId()))
                .filter(view -> !VillagerRolePolicyCatalog.isGuardRole(view.professionId()) && !producer(view.professionId())
                    && this.canPlace(view.actorId()))
                .sorted(Comparator.comparing((VillagerResidentView view) -> VillagerRepairs.BUILDER_ROLES.contains(view.professionId()) ? 0 : 1)
                    .thenComparing(view -> view.actorId().toString()))
                .toList();
            if (previousJob != null && old == layout) {
                if (capture.byActor(previousJob.builder).filter(view -> view.villageKey().equals(key)).isEmpty()) {
                    // A job goes on only while its own builder is free, so one whose builder died or moved away while it
                    // waited for blocks would keep its village's one job, and the whole wall, for good.
                    this.jobs.remove(key);
                    this.logger.info("Wall job at " + where(previousJob.cell) + " in village " + key
                        + " ended: its builder is no longer a resident of the village; the cell is tried again.");
                }
                free.stream().filter(view -> view.actorId().equals(previousJob.builder)).findFirst()
                    .ifPresent(builder -> this.advance(key, previousJob, wall, builder, currentTick));
                continue;
            }
            final Optional<VillagerWallCells.Cell> next = this.next(key, village.world(), wall);
            if (next.isEmpty()) {
                this.holds.remove(key);
            } else if (!free.isEmpty()) {
                // The builder between two steps goes on with the wall; with none, the first free one starts.
                final Hold hold = this.holds.get(key);
                final VillagerResidentView first = free.stream()
                    .filter(view -> hold != null && view.actorId().equals(hold.builder())).findFirst().orElse(free.getFirst());
                final Job started = new Job(first.actorId(), next.orElseThrow(), currentTick);
                this.jobs.put(key, started);
                this.builders.put(first.actorId(), new Builder(key, currentTick));
                this.advance(key, started, wall, first, currentTick);
            }
        }
    }

    /**
     * Reports a builder's need for the wall's blocks.
     *
     * @param actorId a resident
     * @return the need, while its job waits for the items
     */
    public List<VillagerWish> wishes(final ActorId actorId) {
        final List<VillagerWish> waiting = this.jobs.entrySet().stream()
            .filter(entry -> entry.getValue().builder.equals(actorId) && entry.getValue().pending == null && entry.getValue().needed != null)
            .map(entry -> this.wish(actorId, this.accepted(entry.getKey(), entry.getValue().needed), entry.getValue().amount))
            .toList();
        // The blocks the cells ahead lack stay wished for while the builder builds what it carries.
        final List<VillagerWish> ahead = this.wanted.entrySet().stream()
            .filter(want -> want.getValue().builder().equals(actorId) && this.lastTick <= want.getValue().tick() + WANTED_TICKS)
            .flatMap(want -> want.getValue().items().entrySet().stream()
                .filter(item -> waiting.stream().noneMatch(wish -> wish.accepted().contains(item.getKey())))
                .map(item -> this.wish(actorId, this.accepted(want.getKey(), item.getKey()), item.getValue())))
            .toList();
        return java.util.stream.Stream.concat(waiting.stream(), ahead.stream()).toList();
    }

    /** One need for a wall block: any of {@code accepted} fills it, and the first is the one named and asked for. */
    private VillagerWish wish(final ActorId actorId, final List<ItemKey> accepted, final int amount) {
        return new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.BUILDING, accepted, amount,
            Math.min(amount - 1, this.carried(actorId, accepted)), "a builder needs " + accepted.getFirst().value() + " for the wall");
    }

    /**
     * The items that fill a cell's need: its block alone, or for a wooden piece the piece in every wood (the maintainer,
     * 2026-11-30, "Any wood on hand"), first the wood a crafter is to make it of: the palette's own while the village's
     * chests hold it, otherwise the wood they hold most of (live on the test server: Stonefield's crafters dropped every oak
     * fence order, "its materials are not in the village", beside chests of acacia and jungle logs).
     */
    private List<ItemKey> accepted(final String village, final ItemKey wanted) {
        final List<String> any = VillagerWallPalette.inAnyWood(wanted.value());
        if (any.size() == 1) {
            return List.of(wanted);
        }
        WoodStock known = this.woodStock.get(village);
        if (known == null || this.lastTick < known.tick() || this.lastTick >= known.tick() + ON_HAND_TICKS) {
            final Map<String, Integer> held = new HashMap<>();
            this.chests.apply(village).forEach((item, amount) -> held.put(item.value(), amount));
            known = new WoodStock(held, this.lastTick);
            this.woodStock.put(village, known);
        }
        final String ask = VillagerWallPalette.woodToAsk(wanted.value(), known.held());
        return java.util.stream.Stream.concat(java.util.stream.Stream.of(ask), any.stream().filter(key -> !key.equals(ask)))
            .map(ItemKey::new).toList();
    }

    /** Reads the exact pending physical step for a village on the server thread. */
    Optional<UUID> pendingStep(final String village) {
        final Job job = this.jobs.get(village);
        return job == null || job.walking ? Optional.empty() : Optional.ofNullable(job.pending);
    }

    /** @return builders whose step runs in Core */
    public Set<ActorId> activeActorIds() {
        return this.jobs.values().stream().filter(job -> job.pending != null).map(job -> job.builder)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /**
     * The builders between two wall steps: one whose last step went well within {@link #HOLD_TICKS}, who carries a
     * block the wall takes or has just walked to its column, and whom no other owner had at the last check. Every
     * owner that leaves a builder at a step alone leaves these alone too, so the next step can start (live 2026-11-30
     * on the test server: Oren set a block at 21:20:00 and his own chest had him before the wall's next check, so the job stood
     * until a chat cut it short at 21:21:14; Faye, sent to the wall then, was at her growing field by 21:22:06; a
     * crafting order and a cooking order took builders the same way, and Stonefield set 8 pieces in two hours). A
     * {@link #preempt} ends the hold.
     *
     * @return those builders, as of the last pass
     */
    public Set<ActorId> sessionActorIds() {
        return this.holds.values().stream().map(Hold::builder).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /**
     * Lists the wall blocks a builder keeps in its pockets: what the cells of its village's wall not read built
     * take, a wooden piece in every wood and a lantern's torch with it, while the resident has a wall job and for
     * {@link #BUILDER_TICKS} after its last (live 2026-11-30 on the test server: Oren was handed 15 cobblestone for the wall
     * at 21:19:35, set one, and put the other 14 into his own home chest at 21:21:13; no piece was set after).
     *
     * @param actorId a resident
     * @return those items, empty for one who was no wall builder within that time
     */
    public Set<ItemKey> reserved(final ActorId actorId) {
        final Builder builder = this.builders.get(actorId);
        return builder == null || builder.tick() + BUILDER_TICKS < this.lastTick ? Set.of() : this.open(builder.village());
    }

    /** The items the cells of a village's wall not read built take ({@link VillagerWallSurvey#open}). */
    private Set<ItemKey> open(final String village) {
        final Layout layout = this.layouts.get(village);
        return layout == null ? Set.of() : this.survey.open(village, layout.cells());
    }

    /**
     * @param village village cluster key
     * @return what the reads so far found of its wall, for its daily line; {@link VillagerWallSurvey.Progress#NONE}
     *     before its layout is installed
     */
    VillagerWallSurvey.Progress progress(final String village) {
        final Layout layout = this.layouts.get(village);
        return layout == null ? VillagerWallSurvey.Progress.NONE : this.survey.progress(village, layout.cells());
    }

    /**
     * Ends a builder's wall job because another owner, such as a conversation hold, now has it. Its
     * walk to the wall is cancelled through navigation, its clearing or placing through world
     * actions (API 2.102). A committing step keeps the builder until its original request ends; a job
     * waiting for items ends and its need with it. The cell is not passed over and the scan's place
     * is kept, so the village takes the same cell up again at its next check. A builder held between two
     * steps ({@link #sessionActorIds}) is let go.
     *
     * @param actorId the builder
     * @param currentTick server tick, for the common preempt contract; nothing here waits on it
     * @return true when a job was found and interrupted
     */
    public boolean preempt(final ActorId actorId, final long currentTick) {
        this.holds.values().removeIf(hold -> hold.builder().equals(actorId));
        final Optional<Map.Entry<String, Job>> held = this.jobs.entrySet().stream()
            .filter(entry -> entry.getValue().builder.equals(actorId)).findFirst();
        if (held.isEmpty()) {
            return false;
        }
        final String key = held.orElseThrow().getKey();
        final Job job = held.orElseThrow().getValue();
        if (job.pending != null && job.walking) {
            final NavigationRequestId walk = new NavigationRequestId(job.pending);
            this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, job.builder, walk);
            this.walks.forget(walk);
        } else if (job.pending != null) {
            job.interrupted = true;
            this.endStep(key, job, currentTick);
            return true;
        }
        this.jobs.remove(key);
        this.logger.info("Wall job at " + where(job.cell) + " in village " + key
            + " cut short: another owner has its builder; the cell is tried again.");
        return true;
    }

    /** Forgets every job; a step already submitted finishes in Core. */
    public void stop() {
        this.jobs.values().stream().filter(job -> job.pending != null).forEach(job -> {
            this.outcomes.forget(job.pending);
            this.walks.forget(new NavigationRequestId(job.pending));
        });
        this.jobs.clear();
        this.wanted.clear();
        this.nextOnHandTick.clear();
        this.layouts.clear();
        this.cursor.clear();
        this.skipUntil.clear();
        this.misses.clear();
        this.walkSides.clear();
        this.restUntil.clear();
        this.holds.clear();
        this.builders.clear();
        this.survey.clear();
        this.unreached.clear();
        this.woodStock.clear();
        this.nextCheckTick = Long.MIN_VALUE;
    }

    /**
     * Takes the blocks a creeper blast or an Enderman removed in a village's world and moves the village's scan back to
     * the first cell among them that it had passed as built, so the ordinary wall work sets it again with the wall's own
     * blocks ("All the village built": "built wall pieces"). {@link #next} only moves forward, so
     * without this a breach behind it stays open until a restart scans from the first cell again. Only a removed block
     * that was that cell's own block counts ({@link #built}): another block in the wall line was never the wall's. A
     * cell the scan has not passed is read when the scan comes to it. A light post's cells are wall cells here. Said
     * once for each blast.
     *
     * @param key village cluster key
     * @param removed the blocks removed, with their block data before the event
     */
    void damaged(final String key, final List<VillagerVillagePlans.Missing> removed) {
        final Layout layout = this.layouts.get(key);
        final int passed = Math.min(this.cursor.getOrDefault(key, 0), layout == null ? 0 : layout.cells().size());
        if (passed == 0 || removed.isEmpty()) {
            return;
        }
        final Map<String, String> gone = new HashMap<>();
        removed.forEach(block -> gone.put(block.x() + "," + block.y() + "," + block.z(), block.blockData()));
        for (int at = 0; at < passed; at++) {
            final VillagerWallCells.Cell cell = layout.cells().get(at);
            final String was = gone.get(where(cell));
            if (was != null && !cell.clearOnly() && built(cell, was)) {
                this.cursor.put(key, at);
                this.logger.info("The wall of village " + key + " lost a set block at " + where(cell)
                    + " to a mob; its builders look over the wall again from there.");
                return;
            }
        }
    }

    /** One village's immutable plan and ordered post snapshot with its compiled cells.
     * Only the production work pass installs a changed layout or advances its scan cursor; {@link #damaged} moves it back. */
    record Layout(VillagerWallPlan plan, List<VillagerWallCells.Cell> posts, List<VillagerWallCells.Cell> cells) {
        Layout {
            posts = List.copyOf(posts);
            cells = List.copyOf(cells);
        }

        boolean matches(VillagerWallPlan current, List<VillagerWallCells.Cell> currentPosts) {
            return plan.equals(current) && posts.equals(currentPosts);
        }

        static Layout current(Layout old, VillagerWallPlan plan, List<VillagerWallCells.Cell> posts,
                              Function<VillagerWallPlan, List<VillagerWallCells.Cell>> wallCells) {
            if (old != null && old.matches(plan, posts)) return old;
            final var cells = new ArrayList<>(posts);
            cells.addAll(wallCells.apply(plan));
            return new Layout(plan, posts, cells);
        }
    }

    /** The first cell from the village's cursor that is not built and not waiting, moving the cursor past built ones. */
    private Optional<VillagerWallCells.Cell> next(final String key, final World world, final List<VillagerWallCells.Cell> wall) {
        int at = this.cursor.getOrDefault(key, 0);
        for (int scanned = 0; at < wall.size() && scanned < SCAN_CELLS; scanned++) {
            final VillagerWallCells.Cell cell = wall.get(at);
            final Optional<String> now = this.cells.blockData(world, cell.x(), cell.y(), cell.z());
            this.note(key, at, cell, now);
            if (now.isPresent() && built(cell, now.orElseThrow())) {
                if (at == this.cursor.getOrDefault(key, 0)) {
                    this.cursor.put(key, at + 1);
                }
                at++;
                continue;
            }
            if (!this.skipUntil.containsKey(spot(key, cell))) {
                return Optional.of(cell);
            }
            at++;
        }
        return Optional.empty();
    }

    private void advance(
        final String key,
        final Job job,
        final List<VillagerWallCells.Cell> wall,
        final VillagerResidentView builder,
        final long currentTick
    ) {
        final VillagerWallCells.Cell cell = job.cell;
        final String who = "Builder " + builder.resident().identityName();
        final Optional<String> read = this.cells.blockData(builder.world(), cell.x(), cell.y(), cell.z());
        this.note(key, wall.indexOf(cell), cell, read);
        // The builder walks to the level of the column's foot, the lowest cell it fills; a cell
        // higher up has no ground under it (live 2026-10-27: walks to them all ended no_route).
        final int footY = wall.stream().filter(other -> other.column() == cell.column()).mapToInt(VillagerWallCells.Cell::y).min()
            .orElse(cell.y());
        if (read.isEmpty()) {
            // Only an unloaded cell needs the walk, which loads it; Core's approach brings the builder in reach
            // for the action itself (live 2026-10-27: a builder on a ridge above its cell walked again and again).
            // A walk that ended is no arrival that lasts: another owner may have had the builder since (live 2026-11-30 on
            // the test server: a column was benched "still not loaded after the walk" eight times in two hours, Faye's 24 seconds
            // after she was sent on to her field). Only a builder standing by the column shows the walk does not load it.
            final Location at = builder.position();
            if (job.walked && at != null && Math.hypot(cell.x() + 0.5D - at.getX(), cell.z() + 0.5D - at.getZ()) <= NEAR_BLOCKS) {
                this.waitColumn(key, job, currentTick, "the wall at " + where(cell) + " is still not loaded after the walk");
            } else {
                this.walk(key, job, builder, this.beside(key, wall, cell, footY, builder), who, currentTick);
            }
            return;
        }
        final String now = read.orElseThrow();
        if (built(cell, now)) {
            this.jobs.remove(key);
            return;
        }
        if (!VillagerPlanBlocks.gone(now)) {
            if (clearable(now) && !this.ofABuilding(key, cell, now)) {
                this.act(key, job, builder, WorldActionKind.BREAK_BLOCK, Optional.empty(), VillagerPlanBlocks.key(now), Optional.empty(),
                    who + " clears " + VillagerPlanBlocks.key(now) + " from the wall line at " + where(cell), currentTick);
            } else {
                this.pass(key, job, currentTick, VillagerPlanBlocks.key(now) + " stands in the wall line at " + where(cell));
            }
            return;
        }
        if (cell.clearOnly()) {
            this.jobs.remove(key);
            return;
        }
        final ItemKey planned = VillagerRepairItems.item(cell.blockData()).orElseThrow();
        final Map<ItemKey, Integer> pockets = this.inventory.aggregateCounts(job.builder).value().orElse(Map.of());
        // A lantern takes iron no village smelts yet; a torch lights the same post (live 2026-10-28).
        final boolean torchInstead = LANTERN.equals(planned) && pockets.getOrDefault(LANTERN, 0) < 1;
        final ItemKey wanted = torchInstead ? TORCH : planned;
        // "Any wood on hand": a wooden piece is set in whichever wood the builder carries, the palette's first.
        final Optional<ItemKey> carried = inAnyWood(wanted).stream().filter(piece -> pockets.getOrDefault(piece, 0) > 0).findFirst();
        if (carried.isEmpty()) {
            // "Whatever is on hand": a cell whose block the builder lacks does not hold the wall while
            // another cell can be built with what it carries (live on the test server: each torchless light post held it five minutes).
            final Optional<VillagerWallCells.Cell> doable = this.onHand(key, builder, wall, currentTick);
            if (doable.isPresent()) {
                final Job switched = new Job(job.builder, doable.orElseThrow(), currentTick);
                this.jobs.put(key, switched);
                this.advance(key, switched, wall, builder, currentTick);
                return;
            }
            // It waits for its blocks: the storehouse, its neighbours and every other owner may have it meanwhile.
            this.holds.remove(key);
            if (currentTick >= job.startedTick + WAIT_TICKS) {
                this.pass(key, job, currentTick, who + " waited too long for " + wanted.value() + " for the wall");
                return;
            }
            final int ahead = (int) wall.stream().skip(wall.indexOf(cell)).limit(BATCH_ITEMS * 2L)
                .filter(other -> !other.clearOnly() && VillagerRepairItems.item(other.blockData()).filter(wanted::equals).isPresent())
                .count();
            job.needed = wanted;
            job.amount = Math.max(1, Math.min(BATCH_ITEMS, ahead));
            return;
        }
        job.needed = null;
        final ItemKey item = carried.orElseThrow();
        // The cell's own states (a gate's facing) go with the wood that is set.
        final String state = torchInstead ? TORCH.value() : VillagerRepairItems.placedState(cell.blockData());
        final String placed = item.value() + state.substring(VillagerPlanBlocks.key(state).length());
        if (!this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, job.builder, Optional.of(item)).succeeded()) {
            this.pass(key, job, currentTick, who + " could not take " + item.value() + " in hand");
            return;
        }
        this.act(key, job, builder, WorldActionKind.PLACE_BLOCK, Optional.of(item), VillagerPlanBlocks.key(now),
            Optional.of(placed), who + " builds the wall at " + where(cell)
                + " with " + item.value(), currentTick);
    }

    /**
     * Looks over a village's unfinished cells for one its builder can do now, and notes what the others lack.
     *
     * <p>A cell can be done now when its chunk is loaded, it is not waiting, no unbuilt cell of its own column lies
     * below it (a fence is not hung over a missing base), and either something clearable stands in it or the builder
     * carries its block. Every other empty cell's block the builder lacks is counted into the village's
     * {@link Wanted}, at most {@link #BATCH_ITEMS} of each, which {@link #wishes} reports. A look that finds nothing is
     * not repeated for {@link #ON_HAND_TICKS}. A wooden piece is carried when the builder has it in any wood.</p>
     *
     * @return the first such cell in build order, empty when there is none or the look is not due
     */
    private Optional<VillagerWallCells.Cell> onHand(
        final String key, final VillagerResidentView builder, final List<VillagerWallCells.Cell> wall, final long currentTick
    ) {
        if (currentTick < this.nextOnHandTick.getOrDefault(key, Long.MIN_VALUE)) {
            return Optional.empty();
        }
        final Map<ItemKey, Integer> carried = this.inventory.aggregateCounts(builder.actorId()).value().orElse(Map.of());
        final List<VillagerWallCells.Cell> unbuilt = new ArrayList<>();
        final Map<VillagerWallCells.Cell, String> standing = new HashMap<>();
        final Map<String, Integer> lowest = new HashMap<>();
        final int from = this.cursor.getOrDefault(key, 0);
        for (int at = from; at < wall.size() && at < from + ON_HAND_CELLS; at++) {
            final VillagerWallCells.Cell cell = wall.get(at);
            final Optional<String> now = this.cells.blockData(builder.world(), cell.x(), cell.y(), cell.z());
            this.note(key, at, cell, now);
            if (now.isPresent() && built(cell, now.orElseThrow())) {
                continue;
            }
            lowest.merge(cell.x() + "," + cell.z(), cell.y(), Math::min);
            if (now.isPresent() && !this.skipUntil.containsKey(spot(key, cell))) {
                unbuilt.add(cell);
                standing.put(cell, now.orElseThrow());
            }
        }
        final Map<ItemKey, Integer> missing = new java.util.LinkedHashMap<>();
        Optional<VillagerWallCells.Cell> found = Optional.empty();
        for (VillagerWallCells.Cell cell : unbuilt) {
            final String now = standing.get(cell);
            if (!VillagerPlanBlocks.gone(now)) {
                if (found.isEmpty() && clearable(now) && !this.ofABuilding(key, cell, now)) {
                    found = Optional.of(cell);
                }
                continue;
            }
            if (cell.clearOnly()) {
                continue;
            }
            final ItemKey planned = VillagerRepairItems.item(cell.blockData()).orElseThrow();
            final ItemKey item = LANTERN.equals(planned) && carried.getOrDefault(LANTERN, 0) < 1 ? TORCH : planned;
            if (inAnyWood(item).stream().noneMatch(piece -> carried.getOrDefault(piece, 0) > 0)) {
                missing.merge(item, 1, (had, one) -> Math.min(BATCH_ITEMS, had + one));
            } else if (found.isEmpty() && lowest.get(cell.x() + "," + cell.z()) == cell.y()) {
                found = Optional.of(cell);
            }
        }
        this.wanted.put(key, new Wanted(builder.actorId(), missing, currentTick));
        if (found.isEmpty()) {
            this.nextOnHandTick.put(key, currentTick + ON_HAND_TICKS);
        }
        return found;
    }

    /**
     * Where a builder walks to load a column: ground beside its foot and off the wall's own line, the side nearest the
     * builder first and the next side round on each later walk to that column. The foot itself is no goal: once the
     * base is built it is inside the wall, and Core takes no goal whose column holds no stance (live 2026-11-29: 14
     * walks to built columns ended {@code goal_column_holds_no_stance}). The ground beside it is not read, its chunk
     * being unloaded, so the walk's arrival takes a stance up to two blocks above or below that level
     * ({@link VillagerNavigationRequests#beside}). A column walled in on all four sides keeps its foot.
     */
    private Location beside(final String key, final List<VillagerWallCells.Cell> wall, final VillagerWallCells.Cell cell,
        final int footY, final VillagerResidentView builder) {
        final List<int[]> sides = new ArrayList<>();
        for (int[] side : SIDES) {
            final int x = cell.x() + side[0];
            final int z = cell.z() + side[1];
            if (wall.stream().noneMatch(other -> other.x() == x && other.z() == z)) {
                sides.add(new int[] {x, z});
            }
        }
        if (sides.isEmpty()) {
            return new Location(builder.world(), cell.x() + 0.5D, footY, cell.z() + 0.5D);
        }
        final Location from = builder.position();
        if (from != null) {
            sides.sort(Comparator.comparingDouble(side -> Math.hypot(side[0] + 0.5D - from.getX(), side[1] + 0.5D - from.getZ())));
        }
        final int[] side = sides.get((this.walkSides.merge(key + "/" + cell.column(), 1, Integer::sum) - 1) % sides.size());
        return new Location(builder.world(), side[0] + 0.5D, footY, side[1] + 0.5D);
    }

    private void walk(final String key, final Job job, final VillagerResidentView builder, final Location at, final String who, final long currentTick) {
        this.release.accept(job.builder);
        final ApiResult<NavigationRequestId> submitted = this.navigation.submit(
            VillagerNavigationRequests.beside(job.builder, at, NavigationPriority.ROUTINE)
        );
        if (submitted.value().isEmpty()) {
            final String why = who + "'s walk to the wall at " + where(job.cell) + " refused: " + submitted.code();
            if (VillagerMutations.paused(submitted.code())) {
                // Core holds every route while the server is pressed; the whole village waits, not cell by cell.
                this.jobs.remove(key);
                this.restUntil.put(key, currentTick + AFTER_WALK_FAILURE_TICKS);
                this.logger.info(why + "; the wall rests.");
            } else {
                this.waitColumn(key, job, currentTick, why);
            }
            return;
        }
        this.walks.watch(submitted.value().orElseThrow());
        job.pending = submitted.value().orElseThrow().value();
        job.walking = true;
        job.walked = true;
        job.stepTick = currentTick;
        this.logger.info(who + " walks to the wall at " + where(job.cell) + ".");
    }

    private void act(
        final String key,
        final Job job,
        final VillagerResidentView builder,
        final WorldActionKind kind,
        final Optional<ItemKey> item,
        final String expected,
        final Optional<String> placedState,
        final String what,
        final long currentTick
    ) {
        this.release.accept(job.builder);
        final VillagerWallCells.Cell cell = job.cell;
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()), job.builder, kind,
            VillagerWorldPositions.blockCenter(builder.world(), cell.x(), cell.y(), cell.z()), item, expected,
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, builder.resident().owner().ownerKey(), Set.of(kind),
                PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)),
            VillagerMutations.forAction(kind, expected), true, Optional.empty(), Optional.empty(), Optional.empty(), placedState
        ));
        if (submitted.value().isEmpty() && VillagerMutations.paused(submitted.code())) {
            // Core's pause says nothing about the cell: it is asked again shortly and its misses do not grow.
            this.jobs.remove(key);
            this.skipUntil.put(spot(key, job.cell), currentTick + VillagerMutations.PROVENANCE_RETRY_TICKS);
            return;
        }
        if (submitted.value().isEmpty()) {
            this.pass(key, job, currentTick, what + " refused: " + submitted.code());
            return;
        }
        this.outcomes.watch(submitted.value().orElseThrow().value());
        job.pending = submitted.value().orElseThrow().value();
        job.walking = false;
        job.placing = kind == WorldActionKind.PLACE_BLOCK;
        job.standing = expected;
        job.stepTick = currentTick;
        this.logger.info(what + ".");
    }

    private void endStep(final String key, final Job job, final long currentTick) {
        if (job.pending == null) {
            return;
        }
        final boolean done;
        final String code;
        boolean worldNotReady = false;
        if (job.walking) {
            final NavigationRequestId walk = new NavigationRequestId(job.pending);
            final Optional<VillagerNavigationOutcomes.Outcome> outcome = this.walks.outcome(walk);
            if (outcome.isEmpty() && currentTick < job.stepTick + WALK_TIMEOUT_TICKS) {
                return;
            }
            if (outcome.isEmpty()) {
                // Core keeps walking a request nobody follows, holding the resident's one route (live 2026-10-28:
                // a farmer walked 25 minutes after the plot gave its walk up); an overdue walk is cancelled.
                this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, job.builder, walk);
            }
            this.walks.forget(walk);
            done = outcome.map(VillagerNavigationOutcomes.Outcome::arrived).orElse(false);
            code = outcome.map(VillagerNavigationOutcomes.Outcome::code).orElse("timed_out");
            // Core's typed reason, never its detail text (core-opus, 2026-11-15: the detail moves; a skipped goal search
            // now reads goal_not_searched).
            worldNotReady = outcome.flatMap(VillagerNavigationOutcomes.Outcome::failure)
                .filter(ai.epic.core.api.navigation.NavigationFailureReason.INCOMPLETE_WORLD_DATA::equals).isPresent();
        } else {
            final var outcome = this.outcomes.outcome(job.pending).or(() -> this.cancelStep(job, currentTick));
            if (outcome.isEmpty()) return;
            this.outcomes.forget(job.pending);
            if (job.interrupted) {
                this.jobs.remove(key);
                return;
            }
            done = outcome.orElseThrow().completed();
            code = outcome.orElseThrow().code();
        }
        job.pending = null;
        if (done) {
            this.wentWell(key, job, currentTick);
        }
        if (!done && job.walking && worldNotReady) {
            // Core's capture had not caught up with the walk yet; worth a retry a moment later (Core, 2026-10-27).
            this.jobs.remove(key);
            this.restUntil.put(key, currentTick + RETRY_WALK_TICKS);
        } else if (!done && job.walking) {
            this.waitColumn(key, job, currentTick, "Wall walk to " + where(job.cell) + " ended without success: " + code);
        } else if (!done && VillagerMutations.playerPlaced(code)) {
            // the maintainer's rule: a player's block is not an actor's to break; the wall leaves that cell to the player.
            this.jobs.remove(key);
            this.skipUntil.put(spot(key, job.cell), currentTick + VillagerMutations.PLAYER_PLACED_REST_TICKS);
            this.logger.warning("The wall of village " + key + " leaves the cell at " + where(job.cell)
                + " alone: a player placed what stands there.");
        } else if (!done && VillagerMutations.notYet(code)) {
            this.jobs.remove(key);
            this.skipUntil.put(spot(key, job.cell), currentTick + VillagerMutations.PROVENANCE_RETRY_TICKS);
        } else if (!done) {
            this.pass(key, job, currentTick, "Wall step at " + where(job.cell) + " ended without success: " + code);
            this.unreached(key, job, code);
        }
    }

    /**
     * Counts a block just set and keeps the builder for its next step, which starts at a later check: after a walk
     * always, after a block cleared or set only while it carries a block the wall still takes, so that one with
     * nothing to build with is free at once for the storehouse and its neighbours ({@link #sessionActorIds}).
     */
    private void wentWell(final String key, final Job job, final long currentTick) {
        if (!job.walking && job.placing && this.days != null) {
            this.days.set(key);
        }
        final Set<ItemKey> open = this.open(key);
        if (job.walking || this.inventory.aggregateCounts(job.builder).value().orElse(Map.of()).entrySet().stream()
            .anyMatch(carried -> carried.getValue() > 0 && open.contains(carried.getKey()))) {
            this.holds.put(key, new Hold(job.builder, currentTick + HOLD_TICKS));
        } else {
            this.holds.remove(key);
        }
    }

    /**
     * Says once that nobody can come within reach of a cell, when {@link #UNREACHED_SAID_AFTER} steps in a row failed
     * their approach to it (live 2026-11-30 on the test server: four of Firholt's builders spent three minutes each, five
     * times, on a log in a house's roof ridge at 650,69,-1037, six blocks over the ground, and each try said only
     * its code). The cell's wait is {@link #pass}'s, which already doubles; this adds no wait of its own.
     */
    private void unreached(final String key, final Job job, final String code) {
        final String spot = spot(key, job.cell);
        if (!VillagerStorehouse.approachEnded(code)) {
            this.unreached.remove(spot);
        } else if (this.unreached.merge(spot, 1, Integer::sum) == UNREACHED_SAID_AFTER) {
            this.logger.warning("No builder of village " + key + " can come within reach of the wall cell at " + where(job.cell) + " to "
                + (job.placing ? "build it" : "clear " + job.standing + " from it") + ": " + UNREACHED_SAID_AFTER
                + " steps in a row ended " + code + ". It waits twice as long after each further try, at most "
                + SKIP_LIMIT_TICKS / 24_000L + " game days, and the wall is built on without it.");
        }
    }

    private Optional<VillagerWorkOutcomes.Outcome> cancelStep(final Job job, final long currentTick) {
        if ((!job.interrupted && currentTick < job.stepTick + STEP_TIMEOUT_TICKS)
            || currentTick < job.nextCancelTick) return Optional.empty();
        job.nextCancelTick = currentTick + CHECK_PERIOD_TICKS;
        return VillagerCoreCancels.terminalWorldAction(this.worldActions, this.outcomes, job.builder, job.pending);
    }

    /** A column the builder cannot reach waits whole, so its cells are not tried one by one, and its village rests. */
    private void waitColumn(final String key, final Job job, final long currentTick, final String why) {
        this.jobs.remove(key);
        this.layouts.get(key).cells().stream().filter(other -> other.column() == job.cell.column())
            .forEach(other -> this.skipUntil.put(spot(key, other), currentTick + SKIP_TICKS));
        this.restUntil.put(key, currentTick + AFTER_WALK_FAILURE_TICKS);
        this.logger.info(why + "; its column waits.");
    }

    /**
     * Passes a cell over for {@link #SKIP_TICKS}, twice as long each further time it failed, at most
     * {@link #SKIP_LIMIT_TICKS} (live 2026-10-28: a fill cell under water kept its builder in the
     * water every five minutes, its approach timing out, until the builder drowned).
     */
    private void pass(final String key, final Job job, final long currentTick, final String why) {
        this.jobs.remove(key);
        final String spot = spot(key, job.cell);
        final int misses = this.misses.merge(spot, 1, Integer::sum);
        this.skipUntil.put(spot, currentTick + Math.min(SKIP_LIMIT_TICKS, SKIP_TICKS << Math.min(misses - 1, 10)));
        this.logger.info(why + "; the cell waits.");
    }

    /**
     * Whether the cell holds what the plan puts there: its block, a wooden piece in any wood ("Any
     * wood on hand"), a torch for a lantern, or nothing in a gate's opening.
     */
    static boolean built(final VillagerWallCells.Cell cell, final String now) {
        final String planned = VillagerPlanBlocks.key(cell.blockData());
        return cell.clearOnly() ? VillagerPlanBlocks.gone(now) || !VillagerPlanBlocks.recorded(now) && !clearable(now)
            : VillagerPlanBlocks.key(now).equals(planned)
                || planned.equals(LANTERN.value()) && VillagerPlanBlocks.key(now).equals(TORCH.value())
                || VillagerWallPalette.sameWoodenPiece(planned, VillagerPlanBlocks.key(now));
    }

    /** Plants, leaves, logs, snow and natural ground on the wall line are cleared; anything else is part of a building. */
    static boolean clearable(final String now) {
        final String key = VillagerPlanBlocks.key(now);
        return !VillagerPlanBlocks.gone(now) && (!VillagerPlanBlocks.recorded(now) || key.endsWith("_log") || key.endsWith("_wood"));
    }

    /** A role with work of its own, which is not idle (live 2026-10-27: a farmer with ripe crops built the wall). */
    static boolean producer(final String professionId) {
        return VillagerRolePolicyCatalog.isFarmerRole(professionId) || VillagerRolePolicyCatalog.isForesterRole(professionId)
            || "miner".equals(professionId);
    }

    private boolean canPlace(final ActorId actorId) {
        return this.capabilities.availability(actorId, ActorCapability.BLOCK_PLACEMENT).value()
            .map(CapabilityAvailability::available).orElse(false);
    }

    /**
     * A log or wood block its village's plan records is a building's, such as a roof ridge, and is left like any
     * other block of one; only the plan tells it from a tree (live 2026-11-30 on the test server: Firholt's wall line crosses
     * a house, and its builders were sent to break the spruce log of the roof at 650,69,-1037, which repairs put back).
     */
    private boolean ofABuilding(final String key, final VillagerWallCells.Cell cell, final String now) {
        return VillagerPlanBlocks.recorded(now) && this.recorded.records(key, cell.x(), cell.y(), cell.z());
    }

    /** Remembers what a read found of the cell at an index of its village's layout; an unloaded cell tells nothing. */
    private void note(final String key, final int index, final VillagerWallCells.Cell cell, final Optional<String> now) {
        if (now.isPresent() && index >= 0) {
            this.survey.note(key, index, built(cell, now.orElseThrow()));
        }
    }

    /** A block's item, or for a wooden piece its item in every wood, the given one first. */
    private static List<ItemKey> inAnyWood(final ItemKey item) {
        return VillagerWallPalette.inAnyWood(item.value()).stream().map(ItemKey::new).toList();
    }

    private int carried(final ActorId actorId, final List<ItemKey> items) {
        final Map<ItemKey, Integer> pockets = this.inventory.aggregateCounts(actorId).value().orElse(Map.of());
        return items.stream().mapToInt(item -> pockets.getOrDefault(item, 0)).sum();
    }

    private static String spot(final String key, final VillagerWallCells.Cell cell) {
        return key + "|" + where(cell);
    }

    private static String where(final VillagerWallCells.Cell cell) {
        return cell.x() + "," + cell.y() + "," + cell.z();
    }

    /** One village's wall job: its builder, its cell, what it needs and the step running in Core. */
    /** The blocks a village's unfinished cells need and its builder lacked at the look made at {@code tick}. */
    private record Wanted(ActorId builder, Map<ItemKey, Integer> items, long tick) {
        Wanted {
            items = Map.copyOf(items);
        }
    }

    /** A village's builder between two steps, the wall's until the tick given. */
    private record Hold(ActorId builder, long until) {
    }

    /** The village a resident last had a wall job of, and when. */
    private record Builder(String village, long tick) {
    }

    /** What a village's chests held at the look made at {@code tick}, by item key. */
    private record WoodStock(Map<String, Integer> held, long tick) {
    }

    private static final class Job {
        private final ActorId builder;
        private final VillagerWallCells.Cell cell;
        private final long startedTick;
        private ItemKey needed;
        private int amount;
        private UUID pending;
        private boolean walking;
        private boolean walked;
        /** Whether the step in Core, or the last one, places the cell's block; false for a clearing or a walk. */
        private boolean placing;
        /** What stood in the cell when that step was asked. */
        private String standing;
        private boolean interrupted;
        private long stepTick;
        private long nextCancelTick;

        private Job(final ActorId builder, final VillagerWallCells.Cell cell, final long startedTick) {
            this.builder = builder;
            this.cell = cell;
            this.startedTick = startedTick;
        }
    }
}
