package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.villagers.api.VillagerDailyPhase;
import ai.epic.villagers.api.VillagerWish;
import ai.epic.villagers.api.VillagerWishKind;
import ai.epic.villagers.api.VillagerWishPurpose;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.farm.VillagerGardenGround;
import ai.epic.villagers.farm.VillagerGardenGround.Cell;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Tills the garden cells a village's plan names, one cell at a time, by its farmers' own hands (
 * "Small garden plots can be next to a house just don't break the house or paths"; Minds: level cells only, and
 * nothing while the plan would place more than {@link VillagerGardens#MAX_WATERS_UNASKED} water cells).
 *
 * <p>Every {@link #CHECK_TICKS} a village with a plan ({@code plans}) and no step running gives its next cell not
 * yet farmland to the free farmer nearest it: a plant standing on the cell is broken first (an ordinary break, only
 * as a natural block), then the cell is hoed, both with an approach walk; a block that is neither soil nor farmland
 * any more is passed. A hoe comes from the farmer's inventory; with none, the village's first farmer wishes for one
 * ({@link #wishes}); the wait and its end are each said once, as are the wait for seed and its end. A cell is hoed only while the village's farmers carry more crop seed than it has tilled garden
 * cells standing unsown, since tilled ground left bare goes back to dirt; the wait is said once. A cell found as
 * farmland is handed to the field work with wheat as its crop
 * ({@code adopt}), which harvests it from then on. A tilled cell standing bare is sown here first, before any cell is
 * hoed, by the free farmer nearest it that carries seed, wheat's when it has any (villagers-scout, 2026-11-14:
 * Greenhollow's dry-tilled cells went back to dirt and were tilled again, the field work sowing open farmland only
 * where nothing is ripe or trampled, which in a field of 122 is seldom). A cell whose chunk is not loaded is not judged from afar:
 * once every cell that can be read is done, a free farmer walks to the first that cannot, and it is read from where
 * the farmer stands, so a village tills with no player by it. Water is placed once the cells by standing water are
 * tilled ({@link #placeWater}), from a bucket a farmer carries, filled only at standing water that refills; until
 * then, and where there is none, the cells a placed water would serve are tilled dry. The cells are taken in the
 * plan's order only among those the farmer's own chunks let it read: planned cells only, those by standing water
 * first as a group, and within the group where the farmer stands (Minds, 2026-11-13: walking it to the next cell in
 * strict order would spend food on a neatness nobody sees; this is meant, not a fault). A step is followed for {@link #STEP_TIMEOUT_TICKS}; one that
 * fails, is refused or times out leaves its cell alone {@link #AFTER_FAILURE_TICKS}, a player's block
 * {@link VillagerMutations#PLAYER_PLACED_REST_TICKS}, and Core's pause or a walk still running costs no try. Each
 * village's start, every cell tilled and the end are logged. Memory only: after a restart the plan is read anew and
 * cells already farmland are simply handed over. Server-thread only.</p>
 */
final class VillagerGardenTilling {
    static final long CHECK_TICKS = 40L;
    static final long STEP_TIMEOUT_TICKS = 1_200L;
    static final long AFTER_FAILURE_TICKS = 1_200L;
    static final long RETRY_TICKS = 100L;
    static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(5);
    static final String PURPOSE = "villagers_garden";
    static final String FARMLAND = "minecraft:farmland";
    /** Blocks a hoe turns into farmland, at once or by way of dirt. */
    static final Set<String> HOED = Set.of("minecraft:grass_block", "minecraft:dirt", "minecraft:coarse_dirt", "minecraft:rooted_dirt");

    /** Block key reads in loaded chunks. */
    @FunctionalInterface
    interface Blocks {
        /** @return the block's namespaced key, empty when its chunk is not loaded */
        Optional<String> key(World world, int x, int y, int z);
    }

    private final WorldActionService worldActions;
    private final ai.epic.core.api.navigation.NavigationService navigation;
    private final VillagerNavigationOutcomes walkOutcomes;
    private final InventoryService inventory;
    private final VillagerWorkOutcomes outcomes;
    private final Blocks blocks;
    private final Consumer<ActorId> release;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final Map<String, Step> steps = new HashMap<>();
    /** Each village's walk to a cell whose chunk was not loaded. */
    private final Map<String, Walk> walks = new HashMap<>();
    private final Map<String, Long> cellRestUntil = new HashMap<>();
    private final Map<String, Long> villageRestUntil = new HashMap<>();
    private final Map<String, Integer> saidPlan = new HashMap<>();
    private final Set<String> handedOver = new HashSet<>();
    private final Map<String, ActorId> hoeWishers = new HashMap<>();
    /** Whether each village last had seed for another cell, so its wait is said once. */
    private final Map<String, Boolean> seededSaid = new HashMap<>();
    /** Blocks across from a water cell within which standing water to fill a bucket at is looked for. */
    static final int REFILL_REACH_BLOCKS = 32;
    static final long REFILL_KEPT_TICKS = 1_200L;
    private VillagerFarmPlotSteps.Cells water;
    private java.util.function.Predicate<VillagerResidentCapture.Village> means = village -> false;
    private final Map<String, ActorId> bucketWishers = new HashMap<>();
    private final Map<String, Boolean> bucketNeeded = new HashMap<>();
    private final Set<String> waterSaid = new HashSet<>();
    private final Set<String> sourceSaid = new HashSet<>();
    private final Map<String, int[]> refills = new HashMap<>();
    private final Map<String, long[]> refillTick = new HashMap<>();
    /** What each village's wait for a farmer last said. */
    private final Map<String, String> farmerSaid = new HashMap<>();
    /** Villages whose wait for a hoe was said. */
    private final Set<String> hoeSaid = new HashSet<>();
    private long nextCheckTick = Long.MIN_VALUE;

    /**
     * Creates the owner.
     *
     * @param worldActions Core world actions
     * @param navigation Core navigation, for the walk to a cell not loaded
     * @param walkOutcomes walk ends learned from Core events
     * @param inventory Core inventory, for a carried hoe
     * @param outcomes world action ends learned from Core events
     * @param blocks block key reads
     * @param release ends a farmer's patrol or stroll before its walk to a cell
     * @param clock wall clock for authorization expiry
     * @param logger plugin logger
     */
    VillagerGardenTilling(
        final WorldActionService worldActions,
        final ai.epic.core.api.navigation.NavigationService navigation,
        final VillagerNavigationOutcomes walkOutcomes,
        final InventoryService inventory,
        final VillagerWorkOutcomes outcomes,
        final Blocks blocks,
        final Consumer<ActorId> release,
        final Supplier<Instant> clock,
        final Logger logger
    ) {
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.walkOutcomes = Objects.requireNonNull(walkOutcomes, "walkOutcomes");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.blocks = Objects.requireNonNull(blocks, "blocks");
        this.release = Objects.requireNonNull(release, "release");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Ends finished steps and, once a check is due, starts each village's next.
     *
     * @param currentTick server tick
     * @param capture the resident capture
     * @param alarmed villages whose alarm is up
     * @param busy residents another owner drives
     * @param plans a village's garden plan, by key
     * @param adopt hands a tilled cell of a village to the field work
     */
    void tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Set<String> alarmed,
        final Set<ActorId> busy,
        final Function<String, Optional<VillagerGardenGround.Plan>> plans,
        final BiConsumer<VillagerResidentCapture.Village, Cell> adopt
    ) {
        if (!capture.complete()) {
            return;
        }
        for (Map.Entry<String, Step> entry : Map.copyOf(this.steps).entrySet()) {
            final Step step = entry.getValue();
            final Optional<VillagerWorkOutcomes.Outcome> outcome = this.outcomes.outcome(step.request());
            if (outcome.isEmpty() && currentTick < step.startedTick() + STEP_TIMEOUT_TICKS) {
                continue;
            }
            if (outcome.isEmpty()) {
                this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY, new WorldActionRequestId(step.request()));
            }
            this.outcomes.forget(step.request());
            this.steps.remove(entry.getKey());
            final String code = outcome.map(VillagerWorkOutcomes.Outcome::code).orElse("timed_out");
            if (!outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false)) {
                final boolean players = VillagerMutations.playerPlaced(code);
                this.cellRestUntil.put(spot(step.cell()), currentTick + (players ? VillagerMutations.PLAYER_PLACED_REST_TICKS
                    : VillagerMutations.notYet(code) ? RETRY_TICKS : AFTER_FAILURE_TICKS));
                this.logger.info(step.what() + " ended without it: " + code + (players ? "; a player placed that block, and the cell is left." : "."));
            }
        }
        for (Map.Entry<String, Walk> entry : Map.copyOf(this.walks).entrySet()) {
            final Walk walk = entry.getValue();
            final Optional<VillagerNavigationOutcomes.Outcome> outcome = this.walkOutcomes.outcome(walk.request());
            if (outcome.isEmpty() && currentTick < walk.startedTick() + STEP_TIMEOUT_TICKS) {
                continue;
            }
            if (outcome.isEmpty()) {
                this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, walk.farmer(), walk.request());
            }
            this.walkOutcomes.forget(walk.request());
            this.walks.remove(entry.getKey());
            if (!outcome.map(VillagerNavigationOutcomes.Outcome::arrived).orElse(false)) {
                // A cell nobody can walk to is left a while, so the next unread one is tried.
                this.cellRestUntil.put(spot(walk.cell()), currentTick + AFTER_FAILURE_TICKS);
                this.logger.info("The walk to the garden cell at " + spot(walk.cell()) + " ended without arriving: "
                    + outcome.map(VillagerNavigationOutcomes.Outcome::code).orElse("timed_out") + " (request " + walk.request().value() + ").");
            }
        }
        this.cellRestUntil.values().removeIf(until -> until <= currentTick);
        if (currentTick < this.nextCheckTick) {
            return;
        }
        this.nextCheckTick = currentTick + CHECK_TICKS;
        this.hoeWishers.clear();
        this.bucketWishers.clear();
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final String key = village.key();
            final Optional<VillagerGardenGround.Plan> plan = plans.apply(key);
            if (plan.isEmpty() || plan.orElseThrow().waters().size() > VillagerGardens.MAX_WATERS_UNASKED
                || this.steps.containsKey(key) || this.walks.containsKey(key) || alarmed.contains(key) || currentTick < this.villageRestUntil.getOrDefault(key, Long.MIN_VALUE)) {
                continue;
            }
            final List<Cell> cells = plan.orElseThrow().tilled();
            if (cells.isEmpty()) {
                continue;
            }
            if (!Integer.valueOf(cells.size()).equals(this.saidPlan.put(key, cells.size()))) {
                this.logger.info("Village " + key + " tills its gardens: " + cells.size() + " cells level all round, "
                    + plan.orElseThrow().byWater().size() + " of them by water already there; the rest are tilled dry until water is placed.");
            }
            if (this.water != null && this.placeWater(key, village, plan.orElseThrow(), capture, busy, currentTick)) {
                continue;
            }
            this.next(key, village, cells, capture, busy, adopt, currentTick);
        }
    }

    /**
     * Places the plan's next water cell once the cells by standing water are tilled: dug out and poured from the
     * village's own bucket, which is filled only at standing water that refills ({@link #refill}). With no bucket in a
     * farmer's hands nothing is dug, so no dry pit stands in a garden; the first farmer wishes for a bucket and the
     * cells the water would serve are tilled dry meanwhile.
     *
     * @return whether a water step was started, so that no tilling step is started in the same look
     */
    private boolean placeWater(
        final String key,
        final VillagerResidentCapture.Village village,
        final VillagerGardenGround.Plan plan,
        final VillagerResidentCapture capture,
        final Set<ActorId> busy,
        final long currentTick
    ) {
        final World world = village.world();
        // Cells by standing water come first: while one of them is still to be hoed, no water is placed.
        if (plan.byWater().stream().anyMatch(cell -> HOED.contains(this.blocks.key(world, cell.x(), cell.y(), cell.z()).orElse(""))
            && !this.cellRestUntil.containsKey(spot(cell)))) {
            return false;
        }
        for (VillagerGardenGround.Placed placed : plan.waters()) {
            final Cell cell = placed.cell();
            final Optional<String> data = this.water.blockData(world, cell.x(), cell.y(), cell.z());
            if (data.isEmpty() || this.cellRestUntil.containsKey(spot(cell))) {
                return false;
            }
            final String block = ai.epic.villagers.plan.VillagerPlanBlocks.key(data.orElseThrow());
            if (block.equals("minecraft:water")) {
                continue;
            }
            final List<VillagerResidentView> farmers = capture.residents().stream()
                .filter(view -> view.villageKey().equals(key) && VillagerFarmWorkCoordinator.farms(view, capture))
                .sorted(Comparator.comparing(view -> view.actorId().toString())).toList();
            final Optional<VillagerResidentView> carrier = farmers.stream()
                .filter(view -> view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty() && view.position() != null && !busy.contains(view.actorId()))
                .filter(view -> this.carries(view.actorId(), VillagerFarmBuilding.WATER_BUCKET) || this.carries(view.actorId(), VillagerFarmBuilding.BUCKET))
                .findFirst();
            if (carrier.isEmpty()) {
                if (farmers.stream().noneMatch(view -> this.carries(view.actorId(), VillagerFarmBuilding.WATER_BUCKET)
                    || this.carries(view.actorId(), VillagerFarmBuilding.BUCKET))) {
                    farmers.stream().findFirst().ifPresent(first -> this.bucketWishers.put(key, first.actorId()));
                    this.bucketNeeded.put(key, this.means.test(village));
                    if (this.waterSaid.add(key)) {
                        this.logger.info("Village " + key + "'s gardens wait for a bucket to place water at " + spot(cell) + " for " + placed.serves().size()
                            + " cells: nothing is dug until a farmer carries one; those cells are tilled dry meanwhile.");
                    }
                }
                return false;
            }
            this.waterSaid.remove(key);
            final VillagerResidentView farmer = carrier.orElseThrow();
            if (!this.carries(farmer.actorId(), VillagerFarmBuilding.WATER_BUCKET)) {
                final Optional<int[]> source = this.refill(key, village, cell, currentTick);
                if (source.isEmpty()) {
                    if (this.sourceSaid.add(key)) {
                        this.logger.info("Village " + key + " has a bucket, but no standing water that refills lies within "
                            + ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB + " blocks of its height and " + REFILL_REACH_BLOCKS + " of " + spot(cell)
                            + ": no water is placed, and nobody is sent farther for it.");
                    }
                    return false;
                }
                this.sourceSaid.remove(key);
                final int[] at = source.orElseThrow();
                this.submit(key, farmer, cell, new int[] {at[0], at[1], at[2]}, WorldActionKind.USE_ITEM_ON_BLOCK,
                    Optional.of(VillagerFarmBuilding.BUCKET), "minecraft:water", "fills its bucket at " + at[0] + "," + at[1] + "," + at[2]
                        + ", a source with " + at[3] + " sources beside it, which refills, for the water of", 0, plan.tilled().size(), currentTick);
                return this.steps.containsKey(key);
            }
            if (!ai.epic.villagers.plan.VillagerPlanBlocks.gone(data.orElseThrow())) {
                this.submit(key, farmer, cell, new int[] {cell.x(), cell.y(), cell.z()}, WorldActionKind.BREAK_BLOCK, Optional.empty(), block,
                    "digs out for water, to serve " + placed.serves().size() + " cells,", 0, plan.tilled().size(), currentTick);
                return this.steps.containsKey(key);
            }
            this.submit(key, farmer, cell, new int[] {cell.x(), cell.y(), cell.z()}, WorldActionKind.USE_ITEM_ON_BLOCK,
                Optional.of(VillagerFarmBuilding.WATER_BUCKET), block, "pours water into", 0, plan.tilled().size(), currentTick);
            return this.steps.containsKey(key);
        }
        return false;
    }

    private boolean carries(final ActorId actorId, final ItemKey item) {
        return this.inventory.snapshot(actorId).value().map(InventorySnapshot::aggregateCounts).orElse(Map.of()).getOrDefault(item, 0) > 0;
    }

    /**
     * Finds standing water a bucket may be filled at: a source at the top of its column, within
     * {@code VillagerFarmSites.MAX_CLIMB} of the village's height and {@link #REFILL_REACH_BLOCKS} of the water cell,
     * with at least two other sources beside it, so that the source taken forms again (Minds, 2026-11-13: never the
     * last source of a pool that waters tilled cells; a village that draws its only spring dry to make a second has
     * moved its water, not added any). The nearest to the water cell; kept {@link #REFILL_KEPT_TICKS} a village.
     *
     * @return the source's x, y, z and how many sources stand beside it
     */
    private Optional<int[]> refill(final String key, final VillagerResidentCapture.Village village, final Cell cell, final long currentTick) {
        final long[] keptAt = this.refillTick.get(key);
        if (keptAt != null && currentTick < keptAt[0] + REFILL_KEPT_TICKS) {
            return Optional.ofNullable(this.refills.get(key));
        }
        final World world = village.world();
        int[] best = null;
        double bestAway = Double.MAX_VALUE;
        for (int dx = -REFILL_REACH_BLOCKS; dx <= REFILL_REACH_BLOCKS; dx++) {
            for (int dz = -REFILL_REACH_BLOCKS; dz <= REFILL_REACH_BLOCKS; dz++) {
                final int x = cell.x() + dx;
                final int z = cell.z() + dz;
                final Optional<Integer> top = this.water.topY(world, x, z);
                if (top.isEmpty() || Math.abs(top.orElseThrow() - village.center().getBlockY()) > ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB
                    || !this.source(world, x, top.orElseThrow(), z)) {
                    continue;
                }
                final int y = top.orElseThrow();
                final int beside = (this.source(world, x + 1, y, z) ? 1 : 0) + (this.source(world, x - 1, y, z) ? 1 : 0)
                    + (this.source(world, x, y, z + 1) ? 1 : 0) + (this.source(world, x, y, z - 1) ? 1 : 0);
                final double away = Math.hypot(dx, dz);
                if (beside >= 2 && away < bestAway) {
                    bestAway = away;
                    best = new int[] {x, y, z, beside};
                }
            }
        }
        this.refillTick.put(key, new long[] {currentTick});
        if (best == null) {
            this.refills.remove(key);
        } else {
            this.refills.put(key, best);
        }
        return Optional.ofNullable(best);
    }

    private boolean source(final World world, final int x, final int y, final int z) {
        return this.water.blockData(world, x, y, z).filter(data -> data.startsWith("minecraft:water[level=0")).isPresent();
    }

    /**
     * Turns the placing of water on: without it the cells a placed water would serve are only tilled dry.
     *
     * @param water block data and column tops in loaded chunks
     * @param means whether a village's chests hold a bucket or the iron for one, so that a farmer's wish for one is a need
     */
    void placeWater(final VillagerFarmPlotSteps.Cells water, final java.util.function.Predicate<VillagerResidentCapture.Village> means) {
        this.water = Objects.requireNonNull(water, "water");
        this.means = Objects.requireNonNull(means, "means");
    }

    /** Hands over the cells already farmland and starts the step on the first cell still to do. */
    private void next(
        final String key,
        final VillagerResidentCapture.Village village,
        final List<Cell> cells,
        final VillagerResidentCapture capture,
        final Set<ActorId> busy,
        final BiConsumer<VillagerResidentCapture.Village, Cell> adopt,
        final long currentTick
    ) {
        final World world = village.world();
        final List<VillagerResidentView> farmers = capture.residents().stream()
            .filter(view -> view.villageKey().equals(key) && VillagerFarmWorkCoordinator.farms(view, capture))
            .sorted(Comparator.comparing(view -> view.actorId().toString())).toList();
        // A cell is tilled only when a seed for it is in the village's hands (Minds, 2026-11-13: tilled ground left
        // unsown goes back to dirt, and the hoe's wear and the walk are spent for nothing).
        final int seeds = farmers.stream().mapToInt(view -> this.seeds(view.actorId())).sum();
        final long unsown = cells.stream().filter(cell -> FARMLAND.equals(this.blocks.key(world, cell.x(), cell.y(), cell.z()).orElse(""))
            && this.blocks.key(world, cell.x(), cell.y() + 1, cell.z()).filter(above -> above.equals("minecraft:air")).isPresent()).count();
        final boolean seeded = seeds > unsown;
        if (!seeded && !Boolean.FALSE.equals(this.seededSaid.put(key, false))) {
            this.logger.info("Village " + key + "'s gardens wait for seed: " + unsown + " tilled cells are unsown and its farmers carry "
                + seeds + " seeds; no more is tilled until they carry more.");
        } else if (seeded && Boolean.FALSE.equals(this.seededSaid.put(key, true))) {
            this.logger.info("Village " + key + "'s gardens have seed again: its farmers carry " + seeds + " seeds for " + unsown
                + " tilled cells unsown; tilling goes on.");
        }
        for (Cell cell : cells) {
            if (FARMLAND.equals(this.blocks.key(world, cell.x(), cell.y(), cell.z()).orElse("")) && this.handedOver.add(spot(cell))) {
                adopt.accept(village, cell);
            }
        }
        if (this.sow(key, village, cells, farmers, busy, currentTick)) {
            return;
        }
        int done = 0;
        Cell unread = null;
        for (Cell cell : cells) {
            final String block = this.blocks.key(world, cell.x(), cell.y(), cell.z()).orElse("");
            if (block.isEmpty() && unread == null && !this.cellRestUntil.containsKey(spot(cell))) {
                unread = cell;
            }
            if (block.equals(FARMLAND)) {
                done++;
                if (this.handedOver.add(spot(cell))) {
                    adopt.accept(village, cell);
                }
                continue;
            }
            if (block.isEmpty() || !HOED.contains(block) || this.cellRestUntil.containsKey(spot(cell))) {
                // Not loaded, no longer soil, or left alone for now.
                continue;
            }
            if (!seeded) {
                return;
            }
            final Optional<VillagerResidentView> farmer = farmers.stream()
                .filter(view -> view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty() && view.position() != null && !busy.contains(view.actorId()))
                .min(Comparator.comparingDouble(view -> view.position().distanceSquared(
                    new org.bukkit.Location(world, cell.x() + 0.5D, cell.y() + 1.0D, cell.z() + 0.5D))));
            if (farmer.isEmpty()) {
                // Said once a state: a village with no free farmer is waiting, not stuck.
                final String waits = farmers.isEmpty() ? "it has nobody who farms" : farmers.stream()
                    .map(view -> view.resident().identityName() + " " + view.phase() + (view.onDuty() ? " on duty" : "")
                        + (busy.contains(view.actorId()) ? " busy" : "")).toList().toString();
                if (!waits.equals(this.farmerSaid.put(key, waits))) {
                    this.logger.info("Village " + key + "'s gardens wait for a farmer: " + waits + ".");
                }
                return;
            }
            this.farmerSaid.remove(key);
            final String above = this.blocks.key(world, cell.x(), cell.y() + 1, cell.z()).orElse("minecraft:air");
            if (!above.equals("minecraft:air") && !above.equals("minecraft:cave_air")) {
                this.submit(key, farmer.orElseThrow(), cell, new int[] {cell.x(), cell.y() + 1, cell.z()}, WorldActionKind.BREAK_BLOCK,
                    Optional.empty(), above, "clears " + above + " from", done, cells.size(), currentTick);
                return;
            }
            final Optional<ItemKey> hoe = this.hoe(farmer.orElseThrow().actorId());
            if (hoe.isEmpty()) {
                // Whoever of its farmers is first wishes for one; the storehouse or a crafter brings it.
                farmers.stream().findFirst().ifPresent(first -> this.hoeWishers.put(key, first.actorId()));
                final Optional<VillagerResidentView> withHoe = farmers.stream()
                    .filter(view -> view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty() && view.position() != null
                        && !busy.contains(view.actorId()) && this.hoe(view.actorId()).isPresent()).findFirst();
                if (withHoe.isEmpty()) {
                    if (this.hoeSaid.add(key)) {
                        this.logger.info("Village " + key + "'s gardens wait for a hoe: none of its free farmers carries one; "
                            + farmers.stream().findFirst().map(first -> first.resident().identityName()).orElse("nobody") + " wishes for one.");
                    }
                    return;
                }
                this.hoeFound(key, withHoe.orElseThrow());
                this.submit(key, withHoe.orElseThrow(), cell, new int[] {cell.x(), cell.y(), cell.z()}, WorldActionKind.USE_ITEM_ON_BLOCK,
                    this.hoe(withHoe.orElseThrow().actorId()), block, "tills", done, cells.size(), currentTick);
                return;
            }
            this.hoeFound(key, farmer.orElseThrow());
            this.submit(key, farmer.orElseThrow(), cell, new int[] {cell.x(), cell.y(), cell.z()}, WorldActionKind.USE_ITEM_ON_BLOCK, hoe, block,
                "tills", done, cells.size(), currentTick);
            return;
        }
        // Every cell that could be read is done or resting, and one could not be read: its chunk is not loaded, which
        // says nothing about the cell. A free farmer walks there, and where it stands the cell is loaded and judged at
        // the next look (Minds, 2026-11-13: a worker that only reads before it sends never sends).
        if (unread != null && seeded && !this.walks.containsKey(key)) {
            final Cell there = unread;
            farmers.stream()
                .filter(view -> view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty() && view.position() != null && !busy.contains(view.actorId()))
                .min(Comparator.comparingDouble(view -> view.position().distanceSquared(
                    new org.bukkit.Location(world, there.x() + 0.5D, there.y() + 1.0D, there.z() + 0.5D))))
                .ifPresent(view -> this.walkTo(key, view, there, currentTick));
        }
    }

    /**
     * Sows the first tilled cell standing bare that a free farmer with seed can reach, before any more is hoed.
     *
     * @return true when a sowing was asked for, or refused, this pass
     */
    private boolean sow(
        final String key,
        final VillagerResidentCapture.Village village,
        final List<Cell> cells,
        final List<VillagerResidentView> farmers,
        final Set<ActorId> busy,
        final long currentTick
    ) {
        final World world = village.world();
        final List<VillagerResidentView> sowers = farmers.stream()
            .filter(view -> view.phase() == VillagerDailyPhase.ACTIVE && !view.onDuty() && view.position() != null
                && !busy.contains(view.actorId()) && this.seeds(view.actorId()) > 0).toList();
        if (sowers.isEmpty()) {
            return false;
        }
        int done = 0;
        Cell bare = null;
        for (Cell cell : cells) {
            if (!FARMLAND.equals(this.blocks.key(world, cell.x(), cell.y(), cell.z()).orElse(""))) {
                continue;
            }
            done++;
            final String above = this.blocks.key(world, cell.x(), cell.y() + 1, cell.z()).orElse("");
            if (bare == null && (above.equals("minecraft:air") || above.equals("minecraft:cave_air")) && !this.cellRestUntil.containsKey(spot(cell))) {
                bare = cell;
            }
        }
        if (bare == null) {
            return false;
        }
        final Cell cell = bare;
        final VillagerResidentView sower = sowers.stream().min(Comparator.comparingDouble(view -> view.position().distanceSquared(
            new org.bukkit.Location(world, cell.x() + 0.5D, cell.y() + 1.0D, cell.z() + 0.5D)))).orElseThrow();
        final Map<ItemKey, Integer> carried = this.inventory.snapshot(sower.actorId()).value()
            .map(InventorySnapshot::aggregateCounts).orElse(Map.of());
        final Optional<ItemKey> seed = VillagerFarmProduce.chooseSeed(VillagerCropKind.WHEAT, carried);
        if (seed.isEmpty()) {
            return false;
        }
        this.submit(key, sower, cell, new int[] {cell.x(), cell.y(), cell.z()}, WorldActionKind.USE_ITEM_ON_BLOCK, seed, FARMLAND,
            "sows", done, cells.size(), currentTick);
        return true;
    }

    /** Walks a farmer to a cell whose chunk is not loaded, so that it can be read from where the farmer stands. */
    private void walkTo(final String key, final VillagerResidentView farmer, final Cell cell, final long currentTick) {
        this.release.accept(farmer.actorId());
        final ApiResult<ai.epic.core.api.navigation.NavigationRequestId> submitted = this.navigation.submit(VillagerNavigationRequests.visit(
            farmer.actorId(), new org.bukkit.Location(farmer.world(), cell.x() + 0.5D, cell.y() + 1.0D, cell.z() + 0.5D),
            ai.epic.core.api.navigation.NavigationPriority.ROUTINE));
        final String what = farmer.resident().identityName() + " walks to the garden cell at " + cell.x() + "," + cell.y() + "," + cell.z()
            + " to look at it: its chunk is not loaded";
        if (submitted.value().isEmpty()) {
            this.villageRestUntil.put(key, currentTick + RETRY_TICKS);
            this.logger.info(what + "; refused: " + submitted.code() + ".");
            return;
        }
        this.walkOutcomes.watch(submitted.value().orElseThrow());
        this.walks.put(key, new Walk(submitted.value().orElseThrow(), farmer.actorId(), cell, currentTick));
        this.logger.info(what + " (request " + submitted.value().orElseThrow().value() + ").");
    }

    private void submit(
        final String key,
        final VillagerResidentView farmer,
        final Cell cell,
        final int[] target,
        final WorldActionKind kind,
        final Optional<ItemKey> item,
        final String expected,
        final String verb,
        final int done,
        final int all,
        final long currentTick
    ) {
        final String what = farmer.resident().identityName() + " " + verb + " the garden cell at " + cell.x() + "," + cell.y() + "," + cell.z()
            + " (" + done + " of " + all + " tilled)";
        if (item.isPresent() && !this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, farmer.actorId(), item).succeeded()) {
            this.villageRestUntil.put(key, currentTick + RETRY_TICKS);
            this.logger.info(what + " refused: could not take " + item.orElseThrow().value() + " in hand.");
            return;
        }
        this.release.accept(farmer.actorId());
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()), farmer.actorId(), kind,
            VillagerWorldPositions.blockCenter(farmer.world(), target[0], target[1], target[2]), item, expected,
            new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, farmer.resident().owner().ownerKey(), Set.of(kind),
                PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME)),
            VillagerMutations.forAction(kind, expected), true,
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()
        ));
        if (submitted.value().isEmpty()) {
            // Core's pause, or a walk of the farmer's still running, costs the cell no try.
            final boolean notYet = VillagerMutations.paused(submitted.code()) || VillagerFarmSessionRunner.NAVIGATION_ACTIVE.equals(submitted.code());
            this.villageRestUntil.put(key, currentTick + RETRY_TICKS);
            if (!notYet) {
                this.cellRestUntil.put(spot(cell), currentTick + AFTER_FAILURE_TICKS);
            }
            this.logger.info(what + " refused: " + submitted.code() + ".");
            return;
        }
        final UUID request = submitted.value().orElseThrow().value();
        this.outcomes.watch(request);
        this.steps.put(key, new Step(request, farmer.actorId(), cell, what, currentTick));
        this.logger.info(what + ".");
    }

    /** Says, once, that a village's wait for a hoe is over. */
    private void hoeFound(final String key, final VillagerResidentView farmer) {
        if (this.hoeSaid.remove(key)) {
            this.logger.info("Village " + key + "'s gardens: " + farmer.resident().identityName() + " carries a hoe again; tilling goes on.");
        }
    }

    /** How many crop seeds a resident carries. */
    private int seeds(final ActorId actorId) {
        final Map<ItemKey, Integer> carried = this.inventory.snapshot(actorId).value().map(InventorySnapshot::aggregateCounts).orElse(Map.of());
        return java.util.Arrays.stream(VillagerCropKind.values()).mapToInt(kind -> carried.getOrDefault(kind.seed(), 0)).sum();
    }

    private Optional<ItemKey> hoe(final ActorId actorId) {
        final Map<ItemKey, Integer> carried = this.inventory.snapshot(actorId).value().map(InventorySnapshot::aggregateCounts).orElse(Map.of());
        return VillagerFarmBuilding.HOES.stream().filter(hoe -> carried.getOrDefault(hoe, 0) > 0).findFirst();
    }

    /**
     * Reports a farmer's wish for a hoe to till its village's gardens with.
     *
     * @param actorId a resident
     * @return the wish, empty for anyone else
     */
    List<VillagerWish> wishes(final ActorId actorId) {
        final List<VillagerWish> wishes = new java.util.ArrayList<>();
        if (this.hoeWishers.containsValue(actorId)) {
            wishes.add(new VillagerWish(VillagerWishKind.NEED, VillagerWishPurpose.TOOL, VillagerFarmBuilding.HOES, 1, 0,
                "a farmer needs a hoe to till its village's gardens"));
        }
        // A bucket for a garden's water: a need while the village has one or the iron for one, else a want nobody crafts.
        this.bucketWishers.forEach((village, wisher) -> {
            if (wisher.equals(actorId)) {
                wishes.add(new VillagerWish(this.bucketNeeded.getOrDefault(village, false) ? VillagerWishKind.NEED : VillagerWishKind.WANT,
                    VillagerWishPurpose.BUILDING, List.of(VillagerFarmBuilding.BUCKET, VillagerFarmBuilding.WATER_BUCKET), 1, 0,
                    "a farmer places water in its village's gardens with a bucket"));
            }
        });
        return List.copyOf(wishes);
    }

    /** @return farmers whose garden step runs in Core */
    Set<ActorId> activeActorIds() {
        final Set<ActorId> active = new HashSet<>();
        this.steps.values().forEach(step -> active.add(step.farmer()));
        this.walks.values().forEach(walk -> active.add(walk.farmer()));
        return Set.copyOf(active);
    }

    /**
     * Cancels a farmer's garden step because another owner has it now.
     *
     * @param actorId resident actor
     * @param currentTick server tick
     * @return true when a step was cancelled
     */
    boolean preempt(final ActorId actorId, final long currentTick) {
        boolean cancelled = false;
        for (Map.Entry<String, Step> entry : Map.copyOf(this.steps).entrySet()) {
            if (entry.getValue().farmer().equals(actorId)) {
                this.worldActions.cancel(VillagerOwnership.PLUGIN_KEY, new WorldActionRequestId(entry.getValue().request()));
                this.outcomes.forget(entry.getValue().request());
                this.steps.remove(entry.getKey());
                cancelled = true;
            }
        }
        for (Map.Entry<String, Walk> entry : Map.copyOf(this.walks).entrySet()) {
            if (entry.getValue().farmer().equals(actorId)) {
                this.navigation.cancel(VillagerOwnership.PLUGIN_KEY, actorId, entry.getValue().request());
                this.walkOutcomes.forget(entry.getValue().request());
                this.walks.remove(entry.getKey());
                cancelled = true;
            }
        }
        return cancelled;
    }

    /** Forgets every step; one already submitted finishes in Core. */
    void stop() {
        this.steps.values().forEach(step -> this.outcomes.forget(step.request()));
        this.steps.clear();
        this.walks.values().forEach(walk -> this.walkOutcomes.forget(walk.request()));
        this.walks.clear();
        this.cellRestUntil.clear();
        this.villageRestUntil.clear();
        this.saidPlan.clear();
        this.handedOver.clear();
        this.hoeWishers.clear();
        this.seededSaid.clear();
        this.hoeSaid.clear();
        this.farmerSaid.clear();
        this.bucketWishers.clear();
        this.bucketNeeded.clear();
        this.waterSaid.clear();
        this.sourceSaid.clear();
        this.refills.clear();
        this.refillTick.clear();
        this.nextCheckTick = Long.MIN_VALUE;
    }

    private static String spot(final Cell cell) {
        return cell.x() + "," + cell.y() + "," + cell.z();
    }

    private record Step(UUID request, ActorId farmer, Cell cell, String what, long startedTick) {
    }

    private record Walk(ai.epic.core.api.navigation.NavigationRequestId request, ActorId farmer, Cell cell, long startedTick) {
    }
}
