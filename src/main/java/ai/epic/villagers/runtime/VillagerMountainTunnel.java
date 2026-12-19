package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.actor.ActorId;
import ai.epic.core.api.inventory.InventoryService;
import ai.epic.core.api.inventory.InventorySnapshot;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.core.api.inventory.PickupRequestId;
import ai.epic.core.api.world.BlockSide;
import ai.epic.core.api.world.MutationConstraints;
import ai.epic.core.api.world.WorldActionAuthorization;
import ai.epic.core.api.world.WorldActionKind;
import ai.epic.core.api.world.WorldActionRequest;
import ai.epic.core.api.world.WorldActionRequestId;
import ai.epic.core.api.world.WorldActionService;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.mining.VillagerMineBlocks;
import ai.epic.villagers.mining.VillagerMountainTripStore;
import ai.epic.villagers.mining.VillagerQuarryLayout;
import ai.epic.villagers.subject.VillagerOwnership;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import org.bukkit.World;

/**
 * The Core work a miner does at its village's mountain tunnel ({@link VillagerMountainIron}; "Tunnel
 * into the side"): the tunnel's cells, the iron ore beside them, its torches, and shutting its mouth for the night and
 * opening it in the morning ("Mine underground safe over night"). The trip's stages, walks and logs are
 * {@link VillagerMountainIron}'s; this owner holds one Core world action or pickup at a time for each village.
 *
 * <p>{@link #dig} chooses, in order: a queued vein ore the miner's pickaxe harvests (the quarry's ordinary vein rule,
 * {@link VillagerQuarryProgress#beside}, with no dirt and no cobwebs: an ore with open space above it, or beside water or
 * lava, is dropped), then the tunnel's next cell by the shared tunnel rule ({@link VillagerTunnelRule}, the y 16 branch's:
 * one wide and two high, a torch every ten blocks lit by a miner that carries one, ended at water or lava beside it, a
 * cave, an open floor, a block a miner may not take or needs a better pickaxe for, a cell standing after
 * {@link VillagerTunnelRule#TRIES} digs, or its 48th block). Where it ends at a cave, the miner visits it
 * ({@link VillagerCaveVisit}: down by a safe drop of placed blocks ({@link Descend}), a torch, the ore seen from the
 * landing; attacked, back ({@link Retreat}) and the cave's start blocked), and the ore the cave shows
 * ({@link VillagerCaveScan}) is dug first, each by the same break with approach ("Caves can be a very
 * fast way to find the ore they need so should not be ignored"); its cell is remembered ({@link #cave}). Each cell is broken through Core ({@code BREAK_BLOCK} with
 * approach, the best pickaxe in hand, natural blocks only) and what it drops is picked up by its exact original stacks.
 * A miner digs {@code blocksPerDay} blocks a game day, as at the quarry, except the first two columns, its shelter for the
 * night ({@link #SHELTER_CELLS}). {@link #seal} digs that shelter if it stands, then, from a stand inside it the caller
 * walks the miner to ({@link WalkIn}), puts a carried full block ({@link VillagerMineBlocks#FILLS}) into the mouth's feet
 * cell and then its head cell with {@code PLACE_BLOCK} and no approach, so Core never walks the miner out to place them;
 * {@link #open} breaks both again in the morning with approach, the miner inside. A failed break of the tunnel's present
 * cell counts a dig; a failed placement counts toward {@link #SEAL_TRIES}, after which the mouth stays open that night.
 * A step Core does not end within {@link #STEP_TIMEOUT_TICKS} is cancelled. The vein, the dig counts and the tries are
 * memory only; the cursor goes back to the caller in each {@link Turn}, which saves it. Server-thread only.</p>
 */
final class VillagerMountainTunnel {
    static final long STEP_TIMEOUT_TICKS = 1_200L;
    static final long AFTER_FAILURE_TICKS = 600L;
    static final double PICKUP_RADIUS = 6.0D;
    /** The cells of the tunnel's first two columns, the night's shelter, dug whatever the day's budget says. */
    static final int SHELTER_CELLS = 4;
    /** Failed placements at the mouth before the miner leaves it open for the night. */
    static final int SEAL_TRIES = 3;
    /** Refused starts on one cave ore before it is passed over. */
    static final int CAVE_ORE_TRIES = 3;
    static final String PURPOSE = "villagers_mountain_iron";
    /** Why a miner leaves the mouth open: it carries no block to shut it with. */
    static final String NO_BLOCK = "it carries no cobblestone or other full block to shut the mouth with";
    /** Why a miner leaves the mouth open: Core refused the placement too often. */
    static final String CANNOT_SHUT = "Core refused to place the blocks at the mouth " + SEAL_TRIES + " times";
    private static final Duration AUTHORIZATION_LIFETIME = Duration.ofMinutes(10);
    private static final long DAY_TICKS = 24_000L;

    /** What a turn did. */
    sealed interface Done permits Started, Wait, Ended, WalkIn, Shut, Opened, Descend, Retreat {
    }

    /** The miner is to walk down into the cave the tunnel met, to this landing, placing blocks for a safe drop ({@link VillagerCaveVisit}). */
    record Descend(VillagerQuarryLayout.Cell landing) implements Done {
    }

    /** The miner, attacked in the cave, is to walk back into the tunnel before it blocks the cave's start. */
    record Retreat() implements Done {
    }

    /** A Core step began. */
    record Started(String what) implements Done {
    }

    /** Nothing to do now, and why. */
    record Wait(String why) implements Done {
    }

    /** The tunnel ended for good, and why. */
    record Ended(String why) implements Done {
    }

    /** The miner is to walk to this cell inside the tunnel before it shuts the mouth. */
    record WalkIn(VillagerQuarryLayout.Cell cell) implements Done {
    }

    /** Both cells of the mouth hold a block. */
    record Shut() implements Done {
    }

    /** Both cells of the mouth are open. */
    record Opened() implements Done {
    }

    /**
     * A turn's result.
     *
     * @param trip the village's work, its cursor moved past what the turn passed
     * @param done what the turn did
     */
    record Turn(VillagerMountainTripStore.Trip trip, Done done) {
    }

    private enum Kind { BREAK, OPEN, TORCH, SEAL, PICKUP }

    /** A Core step under way: the cell it is on and the drops still to pick up after it. */
    private record Action(ActorId miner, World world, UUID request, Kind kind, VillagerQuarryLayout.Cell cell, long started,
        Deque<VillagerBreakYield> drops) {
    }

    private final WorldActionService worldActions;
    private final InventoryService inventory;
    private final VillagerWorkOutcomes outcomes;
    private final VillagerQuarrySites.Ground ground;
    private final int blocksPerDay;
    private final Supplier<Instant> clock;
    private final Logger logger;
    private final Map<String, Action> actions = new HashMap<>();
    private final Map<String, Deque<VillagerQuarryLayout.Cell>> veins = new HashMap<>();
    /** The ore a cave the tunnel met shows, read once ({@link VillagerCaveScan}), dug before the tunnel ends. */
    private final Map<String, Deque<VillagerQuarryLayout.Cell>> caveOres = new HashMap<>();
    /** Where each village's tunnel met a cave. */
    private final Map<String, VillagerQuarryLayout.Cell> caves = new HashMap<>();
    private final Map<String, Integer> tries = new HashMap<>();
    /** Refused starts on each cave ore, by village and cell; a cave ore refused {@link #CAVE_ORE_TRIES} times is passed over. */
    private final Map<String, Integer> caveOreRefusals = new HashMap<>();
    /** Caves whose visit was given up and said so, by village and opening. */
    private final java.util.Set<String> givenUpSaid = new java.util.HashSet<>();
    private final Map<String, Integer> sealTries = new HashMap<>();
    private final Map<String, Long> restUntil = new HashMap<>();
    private final Map<ActorId, long[]> dug = new HashMap<>();
    /** Each village's visit to the cave its tunnel met. */
    private final VillagerCaveVisit visits = new VillagerCaveVisit();
    /** Villages whose cave ore was looked for again from the landing. */
    private final java.util.Set<String> explored = new java.util.HashSet<>();

    VillagerMountainTunnel(final WorldActionService worldActions, final InventoryService inventory, final VillagerWorkOutcomes outcomes,
        final VillagerQuarrySites.Ground ground, final int blocksPerDay, final Supplier<Instant> clock, final Logger logger) {
        this.worldActions = Objects.requireNonNull(worldActions, "worldActions");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.outcomes = Objects.requireNonNull(outcomes, "outcomes");
        this.ground = Objects.requireNonNull(ground, "ground");
        if (blocksPerDay < 1) {
            throw new IllegalArgumentException("A miner digs at least one block a day.");
        }
        this.blocksPerDay = blocksPerDay;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** @return whether a Core step of the village's tunnel runs, or it waits after a failure */
    boolean held(final String key, final long tick) {
        return this.actions.containsKey(key) || tick < this.restUntil.getOrDefault(key, Long.MIN_VALUE);
    }

    /** @return the miners whose Core step runs */
    Set<ActorId> actors() {
        return this.actions.values().stream().map(Action::miner).collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Digs on: a vein ore, else the tunnel's next cell or torch.
     *
     * @param key village cluster key
     * @param trip the village's work, with a site whose tunnel has not ended
     * @param miner the miner, at the tunnel
     * @param tick server tick
     * @return the turn
     */
    Turn dig(final String key, final VillagerMountainTripStore.Trip trip, final VillagerResidentView miner, final long tick) {
        final Map<ItemKey, Integer> carried = this.carried(miner.actorId());
        final int tier = VillagerMineBlocks.pickaxeTier(carried);
        if (tier < VillagerIronBranch.IRON_TIER) {
            return new Turn(trip, new Wait(VillagerIronBranch.PICKAXE_WAIT));
        }
        final boolean spent = this.dugToday(miner) >= this.blocksPerDay;
        if (!spent) {
            final Optional<VillagerQuarryLayout.Cell> ore = this.veinOre(key, miner.world(), tier);
            if (ore.isPresent()) {
                return new Turn(trip, this.breakCell(key, miner, carried, ore.orElseThrow(), Kind.BREAK, tick));
            }
        }
        final VillagerMountainTripStore.Site site = trip.site().orElseThrow();
        final List<VillagerQuarryLayout.Cell> cells = site.cells();
        final VillagerTunnelRule.Look look = VillagerTunnelRule.look(this.ground, miner.world(), cells, trip.next(),
            this.tries.getOrDefault(key, 0), tier, light(carried).isPresent(), outside(site));
        VillagerMountainTripStore.Trip moved = trip;
        if (look.cursor() != trip.next()) {
            moved = trip.at(look.cursor());
            this.tries.remove(key);
        }
        return switch (look.next()) {
            case VillagerTunnelRule.End end -> this.atCave(key, moved, miner, carried, end, tier, spent, tick);
            case VillagerTunnelRule.Unread unread -> new Turn(moved, new Wait("the tunnel's next cell at " + id(unread.cell())
                + " is not read yet"));
            case VillagerTunnelRule.Light light -> spent ? new Turn(moved, new Wait(this.spentWhy()))
                : new Turn(moved, this.torch(key, miner, light(carried).orElseThrow(), site, light.cell(), tick));
            case VillagerTunnelRule.Dig dig -> spent && look.cursor() >= SHELTER_CELLS ? new Turn(moved, new Wait(this.spentWhy()))
                : new Turn(moved, this.breakCell(key, miner, carried, dig.cell(), Kind.BREAK, tick));
        };
    }

    /**
     * Where the tunnel ends: at a cave, the miner visits it first ({@link #visit}, {@link VillagerCaveVisit}): it climbs
     * down, lights it and digs the ore it shows, each reached by Core's approach ("Caves can be a very
     * fast way to find the ore they need so should not be ignored"), or, attacked there, runs back and blocks the cave's
     * start; otherwise, and once that ore is dug or could not be, the tunnel ends.
     */
    private Turn atCave(final String key, final VillagerMountainTripStore.Trip trip, final VillagerResidentView miner,
        final Map<ItemKey, Integer> carried, final VillagerTunnelRule.End end, final int tier, final boolean spent, final long tick) {
        if (end.cave().isPresent()) {
            final VillagerQuarryLayout.Cell opening = end.cave().orElseThrow();
            this.caves.putIfAbsent(key, opening);
            final Optional<Turn> visit = this.visit(key, trip, miner, carried, opening, tier, spent, tick);
            if (visit.isPresent()) {
                return visit.orElseThrow();
            }
            final Deque<VillagerQuarryLayout.Cell> ores = this.caveOres.computeIfAbsent(key, ignored -> {
                final List<VillagerQuarryLayout.Cell> seen = VillagerCaveScan.ores(this.ground, miner.world(), opening, tier);
                this.logger.info("Miner " + miner.resident().identityName() + " finds a cave at " + id(opening) + " showing "
                    + seen.size() + " ore it can dig" + (seen.isEmpty() ? "" : ", nearest at " + id(seen.getFirst())) + ".");
                return new ArrayDeque<>(seen);
            });
            for (var pending = ores.iterator(); pending.hasNext();) {
                final VillagerQuarryLayout.Cell ore = pending.next();
                final String block = this.ground.key(miner.world(), ore.x(), ore.y(), ore.z()).orElse("");
                if (VillagerMineBlocks.kind(block) != VillagerMineBlocks.Kind.ORE || VillagerMineBlocks.tier(block) > tier) {
                    pending.remove();
                    continue;
                }
                if (spent) {
                    return new Turn(trip, new Wait(this.spentWhy()));
                }
                final Done done = this.breakCell(key, miner, carried, ore, Kind.BREAK, tick);
                // An ore Core refuses to start on, as one with no place to stand in reach, is passed over after a few tries:
                // live on the test server 2026-12-03 Caleb asked for coal six blocks over a cave floor every 30 s for half an hour.
                if (!this.actions.containsKey(key) && this.caveOreRefusals.merge(key + "|" + id(ore), 1, Integer::sum) >= CAVE_ORE_TRIES) {
                    pending.remove();
                    this.logger.info("Miner " + miner.resident().identityName() + " passes over the ore at " + id(ore) + ": Core refused it "
                        + CAVE_ORE_TRIES + " times.");
                }
                return new Turn(trip, done);
            }
        }
        return new Turn(trip.tunnelEnded(), new Ended(end.why()));
    }

    /**
     * The cave visit's step ("place blocks for a safe drop into the cave, run back out and block the tunnel
     * at the start of the cave if attacked, and explore and light up the cave if not attacked"): empty when the ore the cave
     * shows is to be dug as before, from the opening or, once explored, from the landing.
     */
    private Optional<Turn> visit(final String key, final VillagerMountainTripStore.Trip trip, final VillagerResidentView miner,
        final Map<ItemKey, Integer> carried, final VillagerQuarryLayout.Cell opening, final int tier, final boolean spent, final long tick) {
        final World world = miner.world();
        final List<VillagerQuarryLayout.Cell> own = trip.site().orElseThrow().cells();
        return switch (this.visits.next(key, this.ground, world, opening, cell -> own.stream()
            .anyMatch(other -> other.x() == cell.x() && other.y() == cell.y() && other.z() == cell.z()))) {
            case VillagerCaveVisit.Step.Descend descend -> Optional.of(new Turn(trip, new Descend(descend.landing())));
            case VillagerCaveVisit.Step.Retreat retreat -> Optional.of(new Turn(trip, new Retreat()));
            case VillagerCaveVisit.Step.Seal seal -> Optional.of(seal.cells().isEmpty()
                ? new Turn(trip.tunnelEnded(), new Ended("its miner was attacked in the cave at " + id(opening)
                    + ", ran back and blocked the tunnel at the cave's start"))
                : new Turn(trip, this.blockCave(key, miner, seal.cells().getFirst(), tick)));
            case VillagerCaveVisit.Step.Light lit -> light(carried).filter(torch -> !spent)
                .map(torch -> new Turn(trip, this.torch(key, miner, torch, trip.site().orElseThrow(), lit.landing(), tick)));
            case VillagerCaveVisit.Step.Explore explore -> {
                if (this.explored.add(key)) {
                    final Deque<VillagerQuarryLayout.Cell> ores = this.caveOres.computeIfAbsent(key, ignored -> new ArrayDeque<>());
                    final List<VillagerQuarryLayout.Cell> seen = VillagerCaveScan.ores(this.ground, world, explore.landing(), tier).stream()
                        .filter(ore -> !ores.contains(ore)).toList();
                    ores.addAll(seen);
                    this.logger.info("Miner " + miner.resident().identityName() + " explores the cave at " + id(explore.landing())
                        + " and finds " + seen.size() + " more ore it can dig.");
                }
                yield Optional.empty();
            }
            case VillagerCaveVisit.Step.GivenUp givenUp -> {
                if (this.givenUpSaid.add(key + "|" + id(opening))) {
                    this.logger.info("Miner " + miner.resident().identityName() + " does not go down into the cave at " + id(opening)
                        + ": no floor was found under or beside it within " + VillagerCaveVisit.FLOOR_SCAN_BLOCKS
                        + " blocks clear of water and lava, or its descents failed; the ore it shows is reached from the tunnel.");
                }
                yield Optional.empty();
            }
        };
    }

    /** Places a carried full block in one open cell at the cave's start, reached from the tunnel side by Core's approach. */
    private Done blockCave(final String key, final VillagerResidentView miner, final VillagerQuarryLayout.Cell cell, final long tick) {
        final World world = miner.world();
        final Map<ItemKey, Integer> carried = this.carried(miner.actorId());
        final Optional<ItemKey> block = VillagerMineBlocks.FILLS.stream().filter(item -> carried.getOrDefault(item, 0) > 0).findFirst();
        if (block.isEmpty()) {
            return new Wait(NO_BLOCK);
        }
        if (!this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, miner.actorId(), block).succeeded()) {
            return new Wait("it could not hold " + block.orElseThrow().value());
        }
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()), miner.actorId(), WorldActionKind.PLACE_BLOCK,
            VillagerWorldPositions.blockCenter(world, cell.x(), cell.y(), cell.z()), block,
            this.ground.key(world, cell.x(), cell.y(), cell.z()).orElse("minecraft:air"),
            this.authorization(miner, WorldActionKind.PLACE_BLOCK), MutationConstraints.strictSingleBlock(), true,
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()));
        return this.started(key, miner, submitted, Kind.SEAL, cell, tick, "Miner " + miner.resident().identityName()
            + " blocks the tunnel at the cave's start at " + id(cell) + " with " + block.orElseThrow().value());
    }

    /** @return the village's cave visit, for the walks it asks */
    VillagerCaveVisit visits() {
        return this.visits;
    }

    /** @return where the village's tunnel met a cave, if it did */
    Optional<VillagerQuarryLayout.Cell> cave(final String key) {
        return Optional.ofNullable(this.caves.get(key));
    }

    /**
     * Shuts the mouth for the night: digs the shelter if it still stands, then places a carried block in the mouth's
     * feet cell and then its head cell from inside.
     *
     * @param key village cluster key
     * @param trip the village's work
     * @param miner the miner, at the tunnel
     * @param inside whether the miner stands inside the shelter, within reach of the mouth
     * @param tick server tick
     * @return the turn: {@link Shut} once both cells hold a block
     */
    Turn seal(final String key, final VillagerMountainTripStore.Trip trip, final VillagerResidentView miner, final boolean inside,
        final long tick) {
        final VillagerMountainTripStore.Site site = trip.site().orElseThrow();
        final List<VillagerQuarryLayout.Cell> cells = site.cells();
        final World world = miner.world();
        // The cursor past the first two columns says they were dug: a mouth's cells read closed both before and after it is shut.
        if (trip.next() < SHELTER_CELLS) {
            if (trip.ended()) {
                return new Turn(trip, new Wait("its tunnel ended before its shelter was dug"));
            }
            return this.dig(key, trip, miner, tick);
        }
        final List<VillagerQuarryLayout.Cell> mouth = mouth(site);
        if (mouth.stream().noneMatch(cell -> VillagerTunnelRule.open(this.ground, world, cell.x(), cell.y(), cell.z()))) {
            this.sealTries.remove(key);
            return new Turn(trip, new Shut());
        }
        if (this.sealTries.getOrDefault(key, 0) >= SEAL_TRIES) {
            return new Turn(trip, new Wait(CANNOT_SHUT));
        }
        final Map<ItemKey, Integer> carried = this.carried(miner.actorId());
        final Optional<ItemKey> block = VillagerMineBlocks.FILLS.stream().filter(item -> carried.getOrDefault(item, 0) > 0).findFirst();
        if (block.isEmpty()) {
            return new Turn(trip, new Wait(NO_BLOCK));
        }
        if (!inside) {
            return new Turn(trip, new WalkIn(cells.get(SHELTER_CELLS - 1)));
        }
        final VillagerQuarryLayout.Cell at = mouth.stream()
            .filter(cell -> VillagerTunnelRule.open(this.ground, world, cell.x(), cell.y(), cell.z())).findFirst().orElseThrow();
        if (!this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, miner.actorId(), block).succeeded()) {
            return new Turn(trip, new Wait("it could not hold " + block.orElseThrow().value()));
        }
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()), miner.actorId(), WorldActionKind.PLACE_BLOCK,
            VillagerWorldPositions.blockCenter(world, at.x(), at.y(), at.z()), block,
            this.ground.key(world, at.x(), at.y(), at.z()).orElse("minecraft:air"),
            this.authorization(miner, WorldActionKind.PLACE_BLOCK), MutationConstraints.strictSingleBlock(), false,
            Optional.empty(), Optional.empty(), Optional.of(BlockSide.DOWN), Optional.empty()));
        return new Turn(trip, this.started(key, miner, submitted, Kind.SEAL, at, tick,
            "Miner " + miner.resident().identityName() + " puts " + block.orElseThrow().value() + " in its tunnel's mouth at " + id(at)));
    }

    /**
     * Opens the mouth in the morning: breaks the blocks the miner put there, head first, and picks them up.
     *
     * @param key village cluster key
     * @param trip the village's work
     * @param miner the miner, inside
     * @param tick server tick
     * @return the turn: {@link Opened} once both cells are open
     */
    Turn open(final String key, final VillagerMountainTripStore.Trip trip, final VillagerResidentView miner, final long tick) {
        final World world = miner.world();
        for (VillagerQuarryLayout.Cell cell : mouth(trip.site().orElseThrow()).reversed()) {
            if (!VillagerTunnelRule.open(this.ground, world, cell.x(), cell.y(), cell.z())) {
                return new Turn(trip, this.breakCell(key, miner, this.carried(miner.actorId()), cell, Kind.OPEN, tick));
            }
        }
        return new Turn(trip, new Opened());
    }

    /**
     * Ends the village's Core step once Core has, or once it is overdue, and goes on to its next drop.
     *
     * @param key village cluster key
     * @param trip the village's work
     * @param tick server tick
     * @return the work, its cursor past a torch cell whose step ended
     */
    VillagerMountainTripStore.Trip settle(final String key, final VillagerMountainTripStore.Trip trip, final long tick) {
        final Action action = this.actions.get(key);
        if (action == null) {
            return trip;
        }
        final Optional<VillagerWorkOutcomes.Outcome> outcome = this.outcomes.outcome(action.request());
        if (outcome.isEmpty() && tick < action.started() + STEP_TIMEOUT_TICKS) {
            return trip;
        }
        this.actions.remove(key);
        if (outcome.isEmpty()) {
            this.cancel(action);
        }
        this.outcomes.forget(action.request());
        final boolean completed = outcome.map(VillagerWorkOutcomes.Outcome::completed).orElse(false);
        final String code = outcome.map(VillagerWorkOutcomes.Outcome::code).orElse("timed_out");
        final List<VillagerQuarryLayout.Cell> cells = trip.site().map(VillagerMountainTripStore.Site::cells).orElse(List.of());
        final boolean present = trip.next() < cells.size() && cells.get(trip.next()).equals(action.cell());
        switch (action.kind()) {
            case TORCH -> {
                if (present) {
                    this.tries.remove(key);
                    return trip.at(trip.next() + 1);
                }
            }
            case SEAL -> {
                if (!completed) {
                    this.sealTries.merge(key, 1, Integer::sum);
                    this.rest(key, tick, code);
                }
            }
            case PICKUP -> this.pickNext(key, action, tick);
            case BREAK, OPEN -> {
                if (!completed) {
                    if (action.kind() == Kind.BREAK && present) {
                        this.tries.merge(key, 1, Integer::sum);
                    }
                    this.veins.getOrDefault(key, new ArrayDeque<>()).remove(action.cell());
                    this.caveOres.getOrDefault(key, new ArrayDeque<>()).remove(action.cell());
                    this.rest(key, tick, code);
                    this.logger.info("Mountain tunnel dig at " + id(action.cell()) + " in village " + key + " ended without success: "
                        + code + ".");
                    return trip;
                }
                if (action.kind() == Kind.BREAK) {
                    this.countDig(action.miner(), action.world());
                    this.veins.getOrDefault(key, new ArrayDeque<>()).remove(action.cell());
                    this.caveOres.getOrDefault(key, new ArrayDeque<>()).remove(action.cell());
                    trip.site().ifPresent(site -> this.queueVein(key, action.world(), site, action.cell()));
                }
                this.pickNext(key, new Action(action.miner(), action.world(), action.request(), Kind.PICKUP, action.cell(), tick,
                    new ArrayDeque<>(VillagerBreakYield.read(this.worldActions, new WorldActionRequestId(action.request()),
                        action.miner(), action.world().getUID(), action.cell().x(), action.cell().y(), action.cell().z()))), tick);
            }
            default -> throw new IllegalStateException("Unknown mountain tunnel step");
        }
        return trip;
    }

    /**
     * Cancels the step of a miner another owner now has; the cell is left for the next turn.
     *
     * @param actorId the miner
     * @return whether it had one
     */
    boolean preempt(final ActorId actorId) {
        final Optional<Map.Entry<String, Action>> found = this.actions.entrySet().stream()
            .filter(entry -> entry.getValue().miner().equals(actorId)).findFirst();
        found.ifPresent(entry -> {
            this.cancel(entry.getValue());
            this.outcomes.forget(entry.getValue().request());
            this.actions.remove(entry.getKey());
        });
        return found.isPresent();
    }

    /** Cancels every step and forgets what is kept in memory. */
    void stop() {
        this.actions.values().forEach(action -> {
            this.cancel(action);
            this.outcomes.forget(action.request());
        });
        this.actions.clear();
        this.veins.clear();
        this.caveOres.clear();
        this.caves.clear();
        this.tries.clear();
        this.sealTries.clear();
        this.caveOreRefusals.clear();
        this.restUntil.clear();
        this.dug.clear();
    }

    /** Forgets a village's vein and tries, once its tunnel ends or gives way to another site. */
    void forget(final String key) {
        this.veins.remove(key);
        this.caveOres.remove(key);
        this.caves.remove(key);
        this.tries.remove(key);
        this.sealTries.remove(key);
        this.caveOreRefusals.keySet().removeIf(cell -> cell.startsWith(key + "|"));
        this.visits.forget(key);
        this.explored.remove(key);
    }

    /** @return the mouth's two cells, the first column's feet then head */
    static List<VillagerQuarryLayout.Cell> mouth(final VillagerMountainTripStore.Site site) {
        final List<VillagerQuarryLayout.Cell> cells = site.cells();
        return List.of(cells.get(1), cells.get(0));
    }

    /** The open cells outside the mouth, the stand's column, which are the tunnel's way in and no cave. */
    static VillagerTunnelRule.Outside outside(final VillagerMountainTripStore.Site site) {
        return (x, y, z) -> x == site.standX() && z == site.standZ() && y >= site.feetY() && y <= site.feetY() + 2;
    }

    private Optional<VillagerQuarryLayout.Cell> veinOre(final String key, final World world, final int tier) {
        final Deque<VillagerQuarryLayout.Cell> vein = this.veins.getOrDefault(key, new ArrayDeque<>());
        for (var pending = vein.iterator(); pending.hasNext();) {
            final VillagerQuarryLayout.Cell ore = pending.next();
            final String block = this.ground.key(world, ore.x(), ore.y(), ore.z()).orElse("");
            if (VillagerMineBlocks.kind(block) != VillagerMineBlocks.Kind.ORE || VillagerTunnelRule.besideFluid(this.ground, world, ore)
                || VillagerTunnelRule.open(this.ground, world, ore.x(), ore.y() + 1, ore.z())) {
                pending.remove();
            } else if (VillagerMineBlocks.tier(block) <= tier) {
                return Optional.of(ore);
            }
        }
        return Optional.empty();
    }

    private void queueVein(final String key, final World world, final VillagerMountainTripStore.Site site,
        final VillagerQuarryLayout.Cell cell) {
        final List<VillagerQuarryLayout.Cell> cells = site.cells();
        final Set<String> kept = cells.stream().map(VillagerMountainTunnel::id).collect(Collectors.toSet());
        VillagerQuarryLayout.floors(cells).forEach(floor -> kept.add(id(floor)));
        final Deque<VillagerQuarryLayout.Cell> vein = this.veins.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        for (VillagerQuarryLayout.Cell joined : VillagerQuarryProgress.beside(this.ground, world, cell, false, false,
            other -> kept.contains(id(other))).vein()) {
            if (vein.size() < VillagerQuarryProgress.MAXIMUM_VEIN && !vein.contains(joined)) {
                vein.addLast(joined);
            }
        }
    }

    private Done breakCell(final String key, final VillagerResidentView miner, final Map<ItemKey, Integer> carried,
        final VillagerQuarryLayout.Cell cell, final Kind kind, final long tick) {
        final World world = miner.world();
        final Optional<String> read = this.ground.key(world, cell.x(), cell.y(), cell.z());
        if (read.isEmpty()) {
            // Live 2026-12-03 on the test server: a mouth cell not loaded yet went to Core with no expected block, which Core refuses
            // by throwing, and the whole coordination pass failed.
            return new Wait("the cell at " + id(cell) + " is not read yet");
        }
        final String block = read.orElseThrow();
        carried.keySet().stream().filter(item -> item.value().endsWith("_pickaxe") && carried.get(item) > 0)
            .max(Comparator.comparingInt(item -> VillagerMineBlocks.pickaxeTier(Map.of(item, 1))))
            .ifPresent(pickaxe -> this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, miner.actorId(), Optional.of(pickaxe)));
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()), miner.actorId(), WorldActionKind.BREAK_BLOCK,
            VillagerWorldPositions.blockCenter(world, cell.x(), cell.y(), cell.z()), Optional.empty(), block,
            this.authorization(miner, WorldActionKind.BREAK_BLOCK),
            // The miner's own blocks in the mouth are its own on record; the rock it digs is taken as natural only.
            kind == Kind.OPEN ? VillagerMutations.forOwnPlacement(WorldActionKind.BREAK_BLOCK, block)
                : VillagerMutations.forAction(WorldActionKind.BREAK_BLOCK, block),
            true, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()).withTrackedBreakDrops());
        return this.started(key, miner, submitted, kind, cell, tick, "Miner " + miner.resident().identityName()
            + (kind == Kind.OPEN ? " breaks its tunnel's mouth open at " : " digs " + block + " at ") + id(cell)
            + (kind == Kind.OPEN ? "" : " (mountain tunnel)"));
    }

    private Done torch(final String key, final VillagerResidentView miner, final ItemKey light, final VillagerMountainTripStore.Site site,
        final VillagerQuarryLayout.Cell cell, final long tick) {
        final World world = miner.world();
        final VillagerQuarryProgress.Torch place = VillagerTunnelRule.torch(this.ground, world, site.direction(), cell);
        if (!this.inventory.selectHeldItem(VillagerOwnership.PLUGIN_KEY, miner.actorId(), Optional.of(light)).succeeded()) {
            return new Wait("it could not hold its torch");
        }
        final var at = place.at();
        final ApiResult<WorldActionRequestId> submitted = this.worldActions.submit(new WorldActionRequest(
            new WorldActionRequestId(UUID.randomUUID()), miner.actorId(), WorldActionKind.PLACE_BLOCK,
            VillagerWorldPositions.blockCenter(world, at.x(), at.y(), at.z()), Optional.of(light),
            this.ground.key(world, at.x(), at.y(), at.z()).orElse("minecraft:air"),
            this.authorization(miner, WorldActionKind.PLACE_BLOCK), MutationConstraints.strictSingleBlock(), true,
            Optional.empty(), Optional.empty(), Optional.of(place.against()), Optional.empty()));
        return this.started(key, miner, submitted, Kind.TORCH, cell, tick,
            "Miner " + miner.resident().identityName() + " places " + light.value() + " in its mountain tunnel at " + id(at));
    }

    private Done started(final String key, final VillagerResidentView miner, final ApiResult<WorldActionRequestId> submitted,
        final Kind kind, final VillagerQuarryLayout.Cell cell, final long tick, final String what) {
        if (submitted.value().isEmpty()) {
            if (kind == Kind.SEAL && !VillagerMutations.notYet(submitted.code())) {
                this.sealTries.merge(key, 1, Integer::sum);
            }
            if (kind == Kind.TORCH) {
                // A torch Core will not place is left, as at the quarry: asked again each time, it would hold the tunnel.
                return new Wait("its torch was refused: " + submitted.code());
            }
            this.rest(key, tick, submitted.code());
            this.logger.info(what + " refused: " + submitted.code() + ".");
            return new Wait(what + " was refused: " + submitted.code());
        }
        final UUID request = submitted.value().orElseThrow().value();
        this.outcomes.watch(request);
        this.actions.put(key, new Action(miner.actorId(), miner.world(), request, kind, cell, tick, new ArrayDeque<>()));
        this.logger.info(what + ".");
        return new Started(what);
    }

    /** Asks Core for the next of a break's drops by its exact original stack. */
    private void pickNext(final String key, final Action after, final long tick) {
        while (!after.drops().isEmpty()) {
            final VillagerBreakYield drop = after.drops().removeFirst();
            final ApiResult<PickupRequestId> result = drop.pickup(this.inventory, after.miner(), PICKUP_RADIUS, "Mountain tunnel", this.logger);
            if (result.value().isPresent()) {
                final UUID request = result.value().orElseThrow().value();
                this.outcomes.watch(request);
                this.actions.put(key, new Action(after.miner(), after.world(), request, Kind.PICKUP, after.cell(), tick, after.drops()));
                return;
            }
        }
    }

    private void cancel(final Action action) {
        if (action.kind() == Kind.PICKUP) {
            VillagerCoreCancels.pickup(this.inventory, action.request());
        } else {
            VillagerCoreCancels.worldAction(this.worldActions, action.request());
        }
    }

    private void rest(final String key, final long tick, final String code) {
        this.restUntil.put(key, tick + (VillagerMutations.notYet(code) ? VillagerMutations.PROVENANCE_RETRY_TICKS : AFTER_FAILURE_TICKS));
    }

    private String spentWhy() {
        return "its day's " + this.blocksPerDay + " blocks are dug";
    }

    private WorldActionAuthorization authorization(final VillagerResidentView miner, final WorldActionKind kind) {
        return new WorldActionAuthorization(VillagerOwnership.PLUGIN_KEY, miner.resident().owner().ownerKey(), Set.of(kind),
            PURPOSE, this.clock.get().plus(AUTHORIZATION_LIFETIME));
    }

    private void countDig(final ActorId miner, final World world) {
        final long today = Math.floorDiv(world.getFullTime(), DAY_TICKS);
        final long[] day = this.dug.computeIfAbsent(miner, ignored -> new long[] {today, 0L});
        if (day[0] != today) {
            day[0] = today;
            day[1] = 0L;
        }
        day[1]++;
    }

    private int dugToday(final VillagerResidentView miner) {
        final long today = Math.floorDiv(miner.world().getFullTime(), DAY_TICKS);
        final long[] day = this.dug.get(miner.actorId());
        return day == null || day[0] != today ? 0 : (int) day[1];
    }

    private Map<ItemKey, Integer> carried(final ActorId actorId) {
        return new HashMap<>(this.inventory.snapshot(actorId).value().map(InventorySnapshot::aggregateCounts).orElse(Map.of()));
    }

    private static Optional<ItemKey> light(final Map<ItemKey, Integer> carried) {
        return ai.epic.villagers.role.VillagerGuardKit.LIGHTS.stream().filter(item -> carried.getOrDefault(item, 0) > 0).findFirst();
    }

    private static String id(final VillagerQuarryLayout.Cell cell) {
        return cell.x() + "," + cell.y() + "," + cell.z();
    }
}
