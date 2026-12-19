package ai.epic.villagers.runtime;

import ai.epic.core.api.world.BlockSide;
import ai.epic.villagers.mining.VillagerMineBlocks;
import ai.epic.villagers.mining.VillagerQuarryLayout;
import ai.epic.villagers.mining.VillagerQuarryStore;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Keeps how far each village's quarry is dug and chooses what its miner does to it next (the maintainer,
 * 2026-10-23: a pit, then a stair mine; every ore met is followed along its vein; the mine is lit).
 *
 * <p>Each village's {@link VillagerQuarryStore.Quarry} is read from and saved to
 * {@link VillagerQuarryStore} whenever it moves on, so a restart neither moves a quarry nor digs it
 * again. {@link #next} reads the ground in loaded chunks ({@link VillagerQuarrySites.Ground}) and
 * answers, in order: a queued vein ore the miner's pickaxe can harvest, or a thin cover the dig
 * met. The store retains queued side ores across restarts and stair turns for a miner with the
 * right tier. A stance refusal waits for a nearby successful quarry cut before retrying in that
 * boot. Coordinates are checked against the current layout and terrain before use; for a miner with a torch, the earliest loaded, empty torch cell behind the next cell
 * ({@link #owesTorch}: a miner without one digs on past a torch cell, the maintainer, 2026-10-28); snow, grass or carpet lying on a pit cell, broken first, since Core's standpoint needs a
 * clear line to the cell's open face as a player's crosshair does (live 2026-10-23); the layout's
 * next {@link VillagerQuarryLayout.Part#TORCH} cell, once the stair reaches it, lit by a miner with a
 * torch and passed, owed, by one without; or the layout's next cell to dig. For a stair or branch,
 * the earliest eligible stair cell still standing takes precedence, so a skipped cut can be retried
 * before opening the branch or digging deeper. Open cells and, in the pit or a branch,
 * cells a miner must not take are passed; the stair ends for good at water or lava beside a cell,
 * an opening into a cave, a block a miner must not take, a step whose tread is already open (read before any cell
 * of the step is dug, so no miner stands over a hole), or the layout's last cell, and a new stair then begins from the pit's next side
 * ({@link #newStair}); once every side is spent the quarry is {@link #spent} and the caller moves the village to a new
 * one ({@link #replace}), the old one kept among {@link #all}. A cell needing a better pickaxe waits. After a
 * branch cell is refused for want of a place to stand, {@link #passRestOfArm} passes the rest of its arm with it.
 * {@link #queueOres} queues every ore beside a dug cell that the layout does not dig itself and that
 * is not a dug column's floor ({@link VillagerQuarryLayout#floors}), at most {@link #MAXIMUM_VEIN},
 * and a queued ore with open space above it, the floor of something, is never dug. Dirt the dig uncovers is queued
 * the same way while the village's chests take dirt ("miners can mine dirt and bring it to the
 * surface", for a village with no dirt ground to dig a pit in), and dug by hand like any soil. A cobweb the dig
 * uncovers, or meets in its way, is cut by a miner carrying a sword, for its string; one with no sword leaves it standing
 * and the caller notes it.
 * Once the stair is dug to its bottom, while the village wants iron, {@link VillagerIronBranch} digs a straight iron
 * branch tunnel on from its bottom step before the stair may end there ("Miners seek ore"); the
 * vein rule leaves that tunnel's cells and floor to it, {@link #pass} and {@link #torchRefused} move its cursor, and a
 * new stair or site ends it. The vein rule itself ({@link #beside}) and the torch's wall ({@link VillagerTunnelRule#torch})
 * are shared with the miner's mountain tunnel ({@link VillagerMountainIron}), which keeps its own vein.
 * A stair's first step waits for the pit's mouth ({@code VillagerQuarryLayout.mouth}), dug first where it stands, so the
 * step's stance is one below the pit floor (Minds, as director, 2026-11-15: Sandwall's Valerie was trapped two below it).
 * {@link #missingTread} finds a dug stair step whose tread is open and names the tread's own cell
 * ({@link Fill}), however deep the hole under it is: the block is put back from the stair above, and nobody is sent
 * below the broken step. A fully observed wet hole without a placement face ends its stair and uses the
 * ordinary alternate-side policy, as does a tread with no block beside or under it to place against
 * ({@link #endAtUnsupportedTread}) and one whose fill, or the wall block for it, failed {@link #TREAD_TRIES} times
 * ({@link #treadTryFailed}); a tread given up so is no longer reported.
 * Otherwise a step that a vein or anything else took is put back (live 2026-11-06: two
 * treads miners took sealed residents in the stair below them, two of whom starved), and
 * {@link #fillSource} a wall block for a miner that carries none to put it back with (live 2026-11-12:
 * a two-deep hole was filled one block and left, a two-block rise no body climbs, and a miner starved
 * below it). Server-thread only.</p>
 */
final class VillagerQuarryProgress {
    static final int MAXIMUM_VEIN = 16;
    /**
     * Failed tries at one missing tread, the fill or the wall block for it, before its stair is given up. Live
     * 2026-11-29 on the test server, Firholt's stair had opened into a cave: one wall block was refused
     * {@code no_interaction_standpoint} ninety times in a day, and each fill timed out on its approach.
     */
    static final int TREAD_TRIES = 3;
    private static final int[][] SIDES = {{1, 0}, {0, 1}, {-1, 0}, {0, -1}};
    /** Ticks in a game day, for the one new stair a day. */
    static final long TICKS_PER_DAY = 24_000L;
    private static final int[][] FACES = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};

    /** What a miner does next. */
    sealed interface Choice permits Dig, Torch, Wait {
    }

    /** Break a cell. */
    record Dig(VillagerQuarryLayout.Cell cell) implements Choice {
    }

    /** Place a torch in a cell, against a side. */
    record Torch(VillagerQuarryLayout.Cell cell, VillagerQuarryLayout.Cell at, BlockSide against) implements Choice {
    }

    /** A stair step's missing tread, the cell to place a carried block in: the tread's own, whatever lies open under it. */
    record Fill(VillagerQuarryLayout.Cell cell) {
    }

    /**
     * Nothing to do now, and why, for the miner's idle line (live 2026-11-15: miners stood idle on "the next cell waits",
     * and which of its causes held them could not be told).
     *
     * @param reason why
     */
    record Wait(String reason) implements Choice {
    }

    private final VillagerQuarryStore store;
    private final VillagerQuarrySites.Ground ground;
    private final Logger logger;
    private final Map<String, VillagerQuarryStore.Quarry> quarries = new LinkedHashMap<>();
    /** The quarries each village left for a new site, oldest first. */
    private final Map<String, List<VillagerQuarryStore.Quarry>> retired = new HashMap<>();
    private final Map<String, List<VillagerQuarryLayout.Cell>> layouts = new HashMap<>();
    private final Map<String, Set<String>> planned = new HashMap<>();
    private final Map<String, Set<String>> floors = new HashMap<>();
    private final Map<String, Deque<VillagerQuarryLayout.Cell>> veins = new HashMap<>();
    private final Map<String, Set<VillagerQuarryLayout.Cell>> keptOres = new HashMap<>();
    private final Map<String, Set<VillagerQuarryLayout.Cell>> blockedOreStances = new HashMap<>();
    /**
     * The failed tries at each village's missing treads, by {@link #id}: one at {@link #TREAD_TRIES} is given up and
     * reported no more. Memory only, so after a restart a tread still missing is tried afresh.
     */
    private final Map<String, Map<String, Integer>> treadTries = new HashMap<>();
    /** Torch cells Core refused a torch at, by quarry site; memory only, so a restart asks once more. */
    private final Map<String, Set<String>> refusedTorches = new HashMap<>();
    /** The wall block last offered for each village's missing tread, so a failed dig of it counts ({@link #treadSourceFailed}). */
    private final Map<String, TreadSource> treadSources = new HashMap<>();
    /** Each village's iron branch from its stair's bottom, dug while the village wants iron. */
    private final VillagerIronBranch branches;

    /** A wall block offered to put a missing tread back with, and that tread. */
    private record TreadSource(VillagerQuarryLayout.Cell wall, VillagerQuarryLayout.Cell tread) {
    }

    VillagerQuarryProgress(final VillagerQuarryStore store, final VillagerQuarrySites.Ground ground, final Logger logger) {
        this.store = Objects.requireNonNull(store, "store");
        this.ground = Objects.requireNonNull(ground, "ground");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.branches = new VillagerIronBranch(store.branches(), ground, this.quarries::get, logger);
        try {
            this.quarries.putAll(store.load());
            store.loadOres().forEach((key, ores) -> {
                this.veins.put(key, new ArrayDeque<>(ores));
                this.keptOres.put(key, new HashSet<>(ores));
            });
            store.loadRetired().forEach((key, left) -> this.retired.put(key, new java.util.ArrayList<>(left)));
        } catch (IOException failure) {
            logger.warning("Village quarries not kept (" + failure.getMessage() + "); villages choose their quarries again.");
        }
    }

    /**
     * Whether a village's quarry is spent and may move: its stair has ended, every side of its pit has had one, and no new
     * stair began today (Minds, as director, 2026-11-15: then a new site, at most one new stair or site a game day).
     */
    boolean spent(final String key, final World world) {
        final VillagerQuarryStore.Quarry quarry = this.quarries.get(key);
        return quarry != null && quarry.stairEnded() && nextSide(quarry).isEmpty()
            && (quarry.begunDay() < 0L || day(world) > quarry.begunDay());
    }

    /**
     * Moves a village to a new quarry: the old one is kept as retired, for its pit's keep-clear and its stairs' way up.
     *
     * @param key village cluster key
     * @param quarry the new quarry, nothing dug
     */
    void replace(final String key, final VillagerQuarryStore.Quarry quarry) {
        final VillagerQuarryStore.Quarry old = this.quarries.get(key);
        if (old != null) {
            try {
                this.store.retire(key, old);
            } catch (IOException failure) {
                this.logger.warning("Could not keep village " + key + "'s old quarry: " + failure.getMessage());
            }
            this.retired.computeIfAbsent(key, ignored -> new java.util.ArrayList<>()).add(old);
        }
        this.layouts.remove(key);
        this.planned.remove(key);
        this.floors.remove(key);
        this.veins.remove(key);
        this.keptOres.remove(key);
        this.blockedOreStances.remove(key);
        this.treadTries.remove(key);
        this.treadSources.remove(key);
        this.branches.stairGone(key);
        this.begin(key, quarry);
    }

    /** @return every quarry of a village, retired ones first and the present one last */
    List<VillagerQuarryStore.Quarry> all(final String key) {
        final List<VillagerQuarryStore.Quarry> all = new java.util.ArrayList<>(this.retired.getOrDefault(key, List.of()));
        Optional.ofNullable(this.quarries.get(key)).ifPresent(all::add);
        return List.copyOf(all);
    }

    boolean has(final String key) {
        return this.quarries.containsKey(key);
    }

    void begin(final String key, final VillagerQuarryStore.Quarry quarry) {
        this.quarries.put(key, quarry);
        this.save(key);
    }

    /** Returns the active stair's entrance from the same saved layout used for the current cut. */
    VillagerQuarryLayout.Cell mouth(final String key) {
        final var quarry = this.quarries.get(key);
        return VillagerQuarryLayout.mouth(quarry.x(), quarry.z(), quarry.surfaceY(), quarry.direction()).getFirst();
    }

    Map<String, VillagerQuarryStore.Quarry> quarries() {
        return Map.copyOf(this.quarries);
    }

    /** Forgets transient work while retaining the saved quarry and its known ore. */
    void clearVeins() {
        this.veins.forEach((key, queued) -> queued.retainAll(this.keptOres.getOrDefault(key, Set.of())));
    }

    /**
     * Chooses the miner's next job at a village's quarry.
     *
     * @param key village cluster key, with a quarry
     * @param world the village's world
     * @param tier the best pickaxe tier the miner carries
     * @param hasTorch whether the miner carries a light
     * @param hasSword whether the miner carries a sword, with which it cuts a cobweb in its way or uncovered
     * @return what to do
     */
    Choice next(final String key, final World world, final int tier, final boolean hasTorch, final boolean hasSword) {
        return this.next(key, world, tier, hasTorch, hasSword, () -> false);
    }

    /**
     * Chooses the miner's next job at a village's quarry, digging its iron branch ({@link VillagerIronBranch}) once the
     * stair is dug to its bottom while the village wants iron.
     *
     * @param key village cluster key, with a quarry
     * @param world the village's world
     * @param tier the best pickaxe tier the miner carries
     * @param hasTorch whether the miner carries a light
     * @param hasSword whether the miner carries a sword, with which it cuts a cobweb in its way or uncovered
     * @param wantsIron whether the village wants iron now ({@link VillagerIronWant}), read only at the stair's bottom
     * @return what to do
     */
    Choice next(final String key, final World world, final int tier, final boolean hasTorch, final boolean hasSword,
        final java.util.function.BooleanSupplier wantsIron) {
        final Deque<VillagerQuarryLayout.Cell> vein = this.veins.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        // A miner with a weak pick can work the layout while these ore targets wait for a better tool.
        for (final var pending = vein.iterator(); pending.hasNext();) {
            final VillagerQuarryLayout.Cell ore = pending.next();
            final String block = this.ground.key(world, ore.x(), ore.y(), ore.z()).orElse("");
            final boolean isOre = VillagerMineBlocks.kind(block) == VillagerMineBlocks.Kind.ORE;
            final boolean kept = this.keptOres.getOrDefault(key, Set.of()).contains(ore);
            if (kept && (block.isEmpty() || VillagerSavedGround.UNSAVED.equals(block))) {
                continue;
            }
            if (kept && (!isOre || this.planned(key).contains(id(ore)) || this.floorKeys(key).contains(id(ore))
                || this.branches.owns(key, ore) || this.branches.floor(key, ore))) {
                pending.remove();
                this.keepOre(key, ore, false);
                continue;
            }
            if (isOre && (VillagerMineBlocks.tier(block) > tier
                || this.blockedOreStances.getOrDefault(key, Set.of()).contains(ore))) {
                continue;
            }
            if ((isOre || dirt(block))
                && !this.besideFluid(world, ore) && (this.planned(key).contains(id(ore)) || !this.open(world, ore.x(), ore.y() + 1, ore.z()))
                || VillagerMineBlocks.cover(block) || hasSword && VillagerMineBlocks.web(block)) {
                return new Dig(ore);
            }
            pending.remove();
            this.keepOre(key, ore, false);
        }
        final List<VillagerQuarryLayout.Cell> cells = this.layout(key);
        VillagerQuarryStore.Quarry quarry = this.quarries.get(key);
        if (hasTorch) {
            final Optional<VillagerQuarryLayout.Cell> owed = this.owedTorch(world, cells, quarry, true);
            if (owed.isPresent()) {
                return this.torch(world, quarry, owed.orElseThrow());
            }
        }
        while (quarry.next() < cells.size()) {
            final VillagerQuarryLayout.Cell cell = cells.get(quarry.next());
            if (quarry.stairEnded() && cell.part() != VillagerQuarryLayout.Part.PIT) {
                return this.newStair(key, world, quarry, cells);
            }
            final Optional<String> read = this.ground.keyNow(world, cell.x(), cell.y(), cell.z());
            if (read.isEmpty() || VillagerSavedGround.UNSAVED.equals(read.orElseThrow())) {
                // Not read yet: the quarry's chunk is not loaded, and Core reads it from its save for a later look.
                return new Wait("the next cell at " + cell.x() + "," + cell.y() + "," + cell.z() + " is not read yet"
                    + (read.isPresent() ? " (Core found no save of it)" : ""));
            }
            final String block = read.orElseThrow();
            final VillagerMineBlocks.Kind kind = VillagerMineBlocks.kind(block);
            if (cell.part() == VillagerQuarryLayout.Part.TORCH) {
                if (kind != VillagerMineBlocks.Kind.OPEN || VillagerMineBlocks.cover(block)) {
                    quarry = this.advance(key, quarry);
                    continue;
                }
                if (!hasTorch) {
                    // Dig on and light it later (a torch needs coal or a furnace's
                    // charcoal, which may wait on this very mine); the cell stays owed (owesTorch).
                    quarry = this.advance(key, quarry);
                    continue;
                }
                return this.torch(world, quarry, cell);
            }
            if (cell.part() == VillagerQuarryLayout.Part.PIT) {
                final VillagerQuarryLayout.Cell above = new VillagerQuarryLayout.Cell(
                    cell.x(), cell.y() + 1, cell.z(), VillagerQuarryLayout.Part.PIT
                );
                if (this.ground.key(world, above.x(), above.y(), above.z()).map(VillagerMineBlocks::cover).orElse(false)) {
                    vein.addFirst(above);
                    return new Dig(above);
                }
            }
            if (cell.part() == VillagerQuarryLayout.Part.STAIR) {
                // The pit's mouth first: the cells the first step is entered from stand open before any step is dug, so
                // the top stance is one below the pit floor and never two (Minds, as director, 2026-11-15: Valerie dug
                // Sandwall's new stair beside a pit cell left standing and was trapped in its first step).
                for (VillagerQuarryLayout.Cell mouth : VillagerQuarryLayout.mouth(quarry.x(), quarry.z(), quarry.surfaceY(), quarry.direction())) {
                    final Optional<String> mouthRead = this.ground.keyNow(world, mouth.x(), mouth.y(), mouth.z());
                    if (mouthRead.isEmpty() || VillagerSavedGround.UNSAVED.equals(mouthRead.orElseThrow())) {
                        return new Wait("the pit's mouth at " + mouth.x() + "," + mouth.y() + "," + mouth.z() + " is not read yet");
                    }
                    final String mouthBlock = mouthRead.orElseThrow();
                    final VillagerMineBlocks.Kind mouthKind = VillagerMineBlocks.kind(mouthBlock);
                    // Native carried light occupies a block key without obstructing the entrance.
                    if (mouthKind == VillagerMineBlocks.Kind.OPEN && !VillagerMineBlocks.cover(mouthBlock)
                        || "minecraft:light".equals(mouthBlock) && !this.besideFluid(world, mouth)) {
                        continue;
                    }
                    if (mouthKind == VillagerMineBlocks.Kind.STOP || this.besideFluid(world, mouth)) {
                        this.quarries.put(key, quarry.ended());
                        this.save(key);
                        this.logger.info("Village " + key + " quarry stair ends before its first step: the pit's mouth at " + mouth.x()
                            + "," + mouth.y() + "," + mouth.z() + " holds " + mouthBlock + ", which a miner may not take.");
                        return new Wait("the stair has ended");
                    }
                    if (VillagerMineBlocks.tier(mouthBlock) > tier) {
                        return new Wait("the pit's mouth's " + mouthBlock + " needs a better pickaxe than it carries");
                    }
                    vein.addFirst(mouth);
                    return new Dig(mouth);
                }
            }
            if (cell.part() == VillagerQuarryLayout.Part.STAIR) {
                // The step's tread is read before any cell of the step is dug: over an open one the miner would stand
                // on nothing. Live 2026-11-29 on the test server, Firholt's step at 644,42,-1165 was dug over a tread already
                // open six deep, a natural cavity; the stair could not be mended from then on and a miner died there.
                final VillagerQuarryLayout.Cell tread = tread(cells, cell);
                if (this.open(world, tread.x(), tread.y(), tread.z())) {
                    this.quarries.put(key, quarry.ended());
                    this.save(key);
                    this.logger.info("Village " + key + " quarry stair ends at " + cell.x() + "," + cell.y() + "," + cell.z()
                        + ": its step's tread at " + tread.x() + "," + tread.y() + "," + tread.z() + " is open, and no step is dug over a hole.");
                    return new Wait("the stair has ended");
                }
            }
            if (cell.part() == VillagerQuarryLayout.Part.STAIR || cell.part() == VillagerQuarryLayout.Part.BRANCH) {
                // A stair cell still standing before this one is dug first, the earliest
                // first: one above it is out of sight from the step above (Core, live 2026-10-28: Mae's stair
                // cell, enclosed on every face, was refused no_interaction_standpoint 124 times while the two
                // above it stood), and one passed after a failed dig leaves a step no body can walk down
                // (Core, live 2026-10-28: a passed feet cell left a two-block drop under a head-high block).
                // Branches use the same stair access, so repair a skipped step before opening them.
                final Optional<VillagerQuarryLayout.Cell> first = this.standingBefore(world, cells, quarry.next(), tier);
                if (first.isPresent()) {
                    vein.addFirst(first.orElseThrow());
                    return new Dig(first.orElseThrow());
                }
            }
            if (hasSword && VillagerMineBlocks.web(block)) {
                // A web in the dig's way is cut for its string; what lies beyond it is judged on the next look.
                return new Dig(cell);
            }
            final boolean pit = cell.part() == VillagerQuarryLayout.Part.PIT || cell.y() >= quarry.surfaceY() - 2;
            final boolean fluid = this.besideFluid(world, cell);
            final boolean unsafe = kind == VillagerMineBlocks.Kind.STOP || fluid || kind == VillagerMineBlocks.Kind.OPEN && !pit;
            if (unsafe && cell.part() == VillagerQuarryLayout.Part.STAIR) {
                this.quarries.put(key, quarry.ended());
                this.save(key);
                this.logger.info("Village " + key + " quarry stair ends at " + cell.x() + "," + cell.y() + "," + cell.z()
                    + " (" + block + (fluid ? " beside water or lava" : "") + ").");
                return new Wait("the stair has ended");
            }
            if (unsafe || kind == VillagerMineBlocks.Kind.OPEN) {
                quarry = this.advance(key, quarry);
                continue;
            }
            return VillagerMineBlocks.tier(block) > tier
                ? new Wait("the next cell's " + block + " needs a better pickaxe than it carries") : new Dig(cell);
        }
        // Past the layout's last cell the stair is dug to its bottom, which ends it like any other end: a new stair
        // from the pit's next side, then a new site. Live 2026-11-29 on the test server, Stonefield's stair reached cut 422 of
        // 422 and its miner said "the quarry is dug out" from then on: nothing had ended the stair, which both a new
        // stair and a new site wait for. While the village wants iron the stair goes on as an iron branch, which holds
        // the stair while it is paused.
        if (!quarry.stairEnded()) {
            final VillagerQuarryStore.Quarry bottom = quarry;
            final Optional<Choice> branch = this.branches.next(key, world, quarry, tier, hasTorch, wantsIron,
                cell -> this.torch(world, bottom, cell));
            if (branch.isPresent()) {
                return branch.orElseThrow();
            }
            quarry = quarry.ended();
            this.quarries.put(key, quarry);
            this.save(key);
            this.logger.info("Village " + key + " quarry stair ends at its last cell: it is dug to its bottom at y "
                + quarry.bottomY() + ".");
        }
        return this.newStair(key, world, quarry, cells);
    }

    /** The block a stair cell's step stands on: under the lowest stair cell of the cell's column. */
    private static VillagerQuarryLayout.Cell tread(final List<VillagerQuarryLayout.Cell> cells, final VillagerQuarryLayout.Cell cell) {
        int feet = cell.y();
        for (VillagerQuarryLayout.Cell other : cells) {
            if (other.part() == VillagerQuarryLayout.Part.STAIR && other.x() == cell.x() && other.z() == cell.z()) {
                feet = Math.min(feet, other.y());
            }
        }
        return new VillagerQuarryLayout.Cell(cell.x(), feet - 1, cell.z(), VillagerQuarryLayout.Part.STAIR);
    }

    /**
     * Begins a new stair from the pit of a quarry whose stair has ended, on the pit's next side (Minds, as director,
     * 2026-11-15: Sandwall's miner stood thirty times on "the stair has ended", its village waiting on dirt): the sides
     * beside the first stair's direction, never the side toward the village, which a stair would pass under; at most
     * one new stair a game day; logged. The new stair's cells follow the pit's in the layout, so the dig goes on from
     * the pit's floor; every stair begun stays known for a body's way up ({@link VillagerQuarryStore.Quarry#stairDirections}).
     *
     * @return why the miner waits now: a new stair waits for the next day, or every side is spent
     */
    private Wait newStair(final String key, final World world, final VillagerQuarryStore.Quarry quarry,
        final List<VillagerQuarryLayout.Cell> cells) {
        final Optional<Integer> side = nextSide(quarry);
        if (side.isEmpty()) {
            return new Wait("the stair has ended and every side of its pit is spent");
        }
        final long day = day(world);
        if (quarry.begunDay() >= 0L && day <= quarry.begunDay()) {
            return new Wait("the stair has ended; a new one begins tomorrow");
        }
        final int pitCells = (int) cells.stream().filter(cell -> cell.part() == VillagerQuarryLayout.Part.PIT).count();
        this.quarries.put(key, quarry.newStair(side.orElseThrow(), pitCells, day));
        this.layouts.remove(key);
        this.planned.remove(key);
        this.floors.remove(key);
        this.treadTries.remove(key);
        this.treadSources.remove(key);
        this.branches.stairGone(key);
        final var vein = this.veins.get(key);
        if (vein != null) {
            vein.retainAll(this.keptOres.getOrDefault(key, Set.of()));
        }
        this.save(key);
        this.logger.info("Village " + key + " quarry begins a new stair leading " + "ESWN".charAt(side.orElseThrow())
            + " from its pit at " + quarry.x() + "," + quarry.z() + ", its last one having ended.");
        return new Wait("a new stair begins");
    }

    /**
     * The game day a world is on, counted on its game time, which only runs forward: a {@code /time set}, which every
     * the test server scenario runs, rewinds the day time and would hold a new stair back for days (villagers-review on 9499ffc).
     */
    static long day(final World world) {
        return world.getGameTime() / TICKS_PER_DAY;
    }

    /** The next side of a quarry's pit no stair has begun from: beside the first stair, never toward the village. */
    static Optional<Integer> nextSide(final VillagerQuarryStore.Quarry quarry) {
        for (int turn : new int[] {1, 3}) {
            final int side = Math.floorMod(quarry.firstDirection() + turn, 4);
            if ((quarry.stairs() & 1 << side) == 0) {
                return Optional.of(side);
            }
        }
        return Optional.empty();
    }

    /**
     * The earliest stair cell before a layout index, in layout order, that still stands and the
     * miner's pickaxe can dig; a cell a miner must not take (a torch hung there among them) is left,
     * and one in an unloaded chunk counts as open. The whole stair is read, since a step passed long
     * ago blocks every walk below it.
     */
    private Optional<VillagerQuarryLayout.Cell> standingBefore(
        final World world,
        final List<VillagerQuarryLayout.Cell> cells,
        final int index,
        final int tier
    ) {
        for (VillagerQuarryLayout.Cell earlier : cells.subList(0, Math.min(index, cells.size()))) {
            if (earlier.part() != VillagerQuarryLayout.Part.STAIR) {
                continue;
            }
            final String block = this.ground.key(world, earlier.x(), earlier.y(), earlier.z()).orElse("minecraft:air");
            final VillagerMineBlocks.Kind kind = VillagerMineBlocks.kind(block);
            if (kind != VillagerMineBlocks.Kind.OPEN && kind != VillagerMineBlocks.Kind.STOP && VillagerMineBlocks.tier(block) <= tier) {
                return Optional.of(earlier);
            }
        }
        return Optional.empty();
    }

    /**
     * Whether the village's stair has a torch cell behind its next cell that holds no torch, which
     * its miner lights once it carries one.
     *
     * @param key village cluster key, with a quarry
     * @param world the village's world
     * @return true while a torch is owed
     */
    boolean owesTorch(final String key, final World world) {
        final VillagerQuarryStore.Quarry quarry = this.quarries.get(key);
        return quarry != null && this.owedTorch(world, this.layout(key), quarry, false).isPresent();
    }

    /**
     * The earliest torch cell before the next cell that is still empty (a torch hung is not open). A cell with no wall
     * beside it has its torch stood on the block below instead ({@link #torch}), so one that already stands there is
     * its light and nothing is owed (live 2026-11-30 on the test server: Stonefield's new stair asked for the torch at
     * 772,79,490, where one stood, 27 times in fifty minutes, {@code target_not_replaceable}, and dug no stone). A
     * torch Core refused to place for the cell's own sake is not asked again this run ({@link #torchRefused}).
     */
    private Optional<VillagerQuarryLayout.Cell> owedTorch(
        final World world,
        final List<VillagerQuarryLayout.Cell> cells,
        final VillagerQuarryStore.Quarry quarry,
        final boolean loadedOnly
    ) {
        for (VillagerQuarryLayout.Cell cell : cells.subList(0, Math.min(quarry.next(), cells.size()))) {
            if (cell.part() != VillagerQuarryLayout.Part.TORCH
                || loadedOnly && !world.isChunkLoaded(cell.x() >> 4, cell.z() >> 4)) {
                continue;
            }
            final Optional<String> block = this.ground.key(world, cell.x(), cell.y(), cell.z());
            if (block.isPresent() && VillagerMineBlocks.kind(block.orElseThrow()) == VillagerMineBlocks.Kind.OPEN
                && !VillagerMineBlocks.cover(block.orElseThrow())
                && !this.refusedTorches.getOrDefault(quarry.x() + "," + quarry.z(), Set.of()).contains(id(cell))) {
                final VillagerQuarryLayout.Cell at = this.torch(world, quarry, cell).at();
                final Optional<String> standing = at.equals(cell) ? block : this.ground.key(world, at.x(), at.y(), at.z());
                if (standing.isPresent() && VillagerMineBlocks.kind(standing.orElseThrow()) == VillagerMineBlocks.Kind.OPEN
                    && !VillagerMineBlocks.cover(standing.orElseThrow())) {
                    return Optional.of(cell);
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Notes a torch cell whose placement Core refused for the cell's own sake, so it is not asked again this run.
     *
     * @param key village cluster key
     * @param cell the layout's torch cell
     */
    void torchRefused(final String key, final VillagerQuarryLayout.Cell cell) {
        final VillagerQuarryStore.Quarry quarry = this.quarries.get(key);
        if (this.branches.passed(key, cell)) {
            return;
        }
        if (quarry != null) {
            this.refusedTorches.computeIfAbsent(quarry.x() + "," + quarry.z(), ignored -> new HashSet<>()).add(id(cell));
        }
    }

    /** Keeps a known side ore pending until a nearby successful quarry cut can expose another stance. */
    boolean deferOreStance(final String key, final VillagerQuarryLayout.Cell cell) {
        if (!this.keptOres.getOrDefault(key, Set.of()).contains(cell)) {
            return false;
        }
        this.blockedOreStances.computeIfAbsent(key, ignored -> new HashSet<>()).add(cell);
        return true;
    }

    /** Returns the saved cursor only when the selected cut plans to advance it. */
    Optional<VillagerQuarryStore.Quarry> layoutCut(final String key, final VillagerQuarryLayout.Cell cell) {
        final var quarry = this.quarries.get(key);
        if (quarry == null || quarry.stairEnded() || this.veins.getOrDefault(key, new ArrayDeque<>()).contains(cell)) {
            return Optional.empty();
        }
        final var cells = this.layout(key);
        return quarry.next() < cells.size() && cells.get(quarry.next()).equals(cell) ? Optional.of(quarry) : Optional.empty();
    }

    /**
     * Where a walk to a cell in or beside the iron branch goes down the stair to: the stair's bottom step.
     *
     * @param key village cluster key
     * @param cell the cell to dig or light
     * @return the bottom step's feet cell, empty when the cell is not by the branch
     */
    Optional<VillagerQuarryLayout.Cell> branchEntry(final String key, final VillagerQuarryLayout.Cell cell) {
        final var quarry = this.quarries.get(key);
        return quarry == null ? Optional.empty() : this.branches.entry(key, quarry, cell);
    }

    /** @return whether a body stands in the village's iron branch or on its stair's bottom step */
    boolean nearBranch(final String key, final int x, final int y, final int z) {
        final var quarry = this.quarries.get(key);
        return quarry != null && this.branches.near(key, quarry, x, y, z);
    }

    /** Mirrors a committed cursor transaction in this runtime's existing layout state. */
    void adoptedLayoutBreak(final String key) {
        this.quarries.computeIfPresent(key, (ignored, quarry) -> quarry.advanced());
    }

    /**
     * Moves past a cell: off the vein queue, or the quarry's next index on. A wall block {@link #fillSource} offered
     * for a missing tread is neither, so a failed dig of one is told to {@link #treadSourceFailed} too.
     *
     * @param key village cluster key
     * @param cell the cell done, failed or refused
     */
    void pass(final String key, final VillagerQuarryLayout.Cell cell) {
        final Deque<VillagerQuarryLayout.Cell> vein = this.veins.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        final VillagerQuarryStore.Quarry quarry = this.quarries.get(key);
        if (vein.remove(cell)) {
            this.keepOre(key, cell, false);
            return;
        }
        if (quarry == null || this.branches.passed(key, cell)) {
            return;
        }
        final List<VillagerQuarryLayout.Cell> cells = this.layout(key);
        // An owed torch hung behind the stair leaves the next cell where it is.
        if (quarry.next() < cells.size() && cells.get(quarry.next()).equals(cell)) {
            this.advance(key, quarry);
        }
    }

    /**
     * Moves past the rest of a branch arm whose cell was left standing: every next layout cell of the same arm
     * ({@link VillagerQuarryLayout#sameArm}). Live 2026-11-29 on the test server, Stonefield's miner walked from the pit mouth
     * to each further cell of two such arms in turn, a round trip of minutes each, to be refused every time.
     *
     * @param key village cluster key
     * @param left the branch cell just passed and left standing
     * @return how many further cells were passed
     */
    int passRestOfArm(final String key, final VillagerQuarryLayout.Cell left) {
        final List<VillagerQuarryLayout.Cell> cells = this.quarries.containsKey(key) ? this.layout(key) : List.of();
        int passed = 0;
        for (VillagerQuarryStore.Quarry quarry = this.quarries.get(key); quarry != null && quarry.next() < cells.size()
            && VillagerQuarryLayout.sameArm(quarry.x(), quarry.z(), quarry.direction(), left, cells.get(quarry.next())); passed++) {
            quarry = this.advance(key, quarry);
        }
        return passed;
    }

    /**
     * Queues every ore beside a dug cell that the layout does not dig itself, and, while {@code dirtWanted}, every block
     * of dirt beside it too.
     *
     * @param key village cluster key
     * @param world the village's world
     * @param cell the dug cell
     * @param dirtWanted whether the village's chests take dirt now
     * @param cutsWebs whether the miner carries a sword, with which a cobweb beside the cell is queued to be cut
     * @return the cobwebs beside the cell left standing for want of a sword
     */
    List<VillagerQuarryLayout.Cell> queueOres(
        final String key, final World world, final VillagerQuarryLayout.Cell cell, final boolean dirtWanted, final boolean cutsWebs
    ) {
        final var blocked = this.blockedOreStances.get(key);
        if (blocked != null) {
            blocked.removeIf(ore -> Math.abs(ore.x() - cell.x()) + Math.abs(ore.y() - cell.y())
                + Math.abs(ore.z() - cell.z()) <= 4);
        }
        final Deque<VillagerQuarryLayout.Cell> vein = this.veins.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        final Set<String> layout = this.planned(key);
        final Set<String> floor = this.floorKeys(key);
        final Beside beside = beside(this.ground, world, cell, dirtWanted, cutsWebs, other -> layout.contains(id(other))
            || floor.contains(id(other)) || this.branches.owns(key, other) || this.branches.floor(key, other));
        for (VillagerQuarryLayout.Cell joined : beside.vein()) {
            if (vein.size() < MAXIMUM_VEIN && !vein.contains(joined)) {
                vein.addLast(joined);
                if (this.ground.key(world, joined.x(), joined.y(), joined.z()).map(VillagerMineBlocks::kind)
                    .orElse(VillagerMineBlocks.Kind.STOP) == VillagerMineBlocks.Kind.ORE) {
                    this.keepOre(key, joined, true);
                }
            }
        }
        return beside.websLeft();
    }

    /**
     * What lies beside a dug cell for its vein, the quarry's ordinary vein rule, which the mountain tunnel follows too
     * ({@link VillagerMountainIron}).
     *
     * @param vein the ores beside the cell, its dirt while dirt is wanted, and its cobwebs for a miner with a sword, in face
     *     order, none that the digging's own layout keeps
     * @param websLeft the cobwebs beside the cell left standing for want of a sword
     */
    record Beside(List<VillagerQuarryLayout.Cell> vein, List<VillagerQuarryLayout.Cell> websLeft) {
    }

    /**
     * Reads the blocks beside a dug cell for its vein.
     *
     * @param ground the blocks
     * @param world the cell's world
     * @param cell the dug cell
     * @param dirtWanted whether dirt beside it joins the vein
     * @param cutsWebs whether a cobweb beside it joins the vein, cut with a carried sword
     * @param kept the cells the digging's own layout digs or stands on, which no vein takes
     * @return what joins the vein and the webs left
     */
    static Beside beside(final VillagerQuarrySites.Ground ground, final World world, final VillagerQuarryLayout.Cell cell,
        final boolean dirtWanted, final boolean cutsWebs, final java.util.function.Predicate<VillagerQuarryLayout.Cell> kept) {
        final List<VillagerQuarryLayout.Cell> vein = new java.util.ArrayList<>();
        final List<VillagerQuarryLayout.Cell> websLeft = new java.util.ArrayList<>();
        for (int[] face : FACES) {
            final VillagerQuarryLayout.Cell beside = new VillagerQuarryLayout.Cell(
                cell.x() + face[0], cell.y() + face[1], cell.z() + face[2], VillagerQuarryLayout.Part.BRANCH
            );
            final String block = ground.key(world, beside.x(), beside.y(), beside.z()).orElse("");
            if (VillagerMineBlocks.web(block) && !cutsWebs) {
                websLeft.add(beside);
                continue;
            }
            if ((VillagerMineBlocks.kind(block) == VillagerMineBlocks.Kind.ORE || dirtWanted && dirt(block)
                || VillagerMineBlocks.web(block)) && !kept.test(beside)) {
                vein.add(beside);
            }
        }
        return new Beside(List.copyOf(vein), List.copyOf(websLeft));
    }

    private Set<String> floorKeys(final String key) {
        return this.floors.computeIfAbsent(key, ignored -> VillagerQuarryLayout.floors(this.layout(key)).stream()
            .map(VillagerQuarryProgress::id).collect(java.util.stream.Collectors.toUnmodifiableSet()));
    }

    private void keepOre(final String key, final VillagerQuarryLayout.Cell cell, final boolean pending) {
        final var kept = this.keptOres.computeIfAbsent(key, ignored -> new HashSet<>());
        if (!pending) {
            final var blocked = this.blockedOreStances.get(key);
            if (blocked != null) {
                blocked.remove(cell);
            }
        }
        if (pending ? kept.add(cell) : kept.remove(cell)) {
            try {
                this.store.ore(key, this.quarries.get(key), cell, pending);
            } catch (IOException failure) {
                this.logger.warning("Could not save quarry ore at " + id(cell) + " in " + key + ": " + failure.getMessage());
            }
        }
    }

    /**
     * The cobwebs beside the quarry's dug layout cells, the open cells the dig has passed: what the dig uncovered, read
     * again after a restart, which forgets the webs left for want of a sword (Minds, as director, 2026-11-14). Cells the
     * layout digs itself, and cells in chunks not loaded, are not counted.
     *
     * @param key village cluster key
     * @param world the village's world
     * @return the webs, each once
     */
    List<VillagerQuarryLayout.Cell> websBesideDug(final String key, final World world) {
        final List<VillagerQuarryLayout.Cell> cells = this.layout(key);
        final VillagerQuarryStore.Quarry quarry = this.quarries.get(key);
        if (quarry == null) {
            return List.of();
        }
        final Set<String> layout = this.planned(key);
        final java.util.LinkedHashMap<String, VillagerQuarryLayout.Cell> webs = new java.util.LinkedHashMap<>();
        for (VillagerQuarryLayout.Cell dug : cells.subList(0, Math.min(quarry.next(), cells.size()))) {
            if (!this.open(world, dug.x(), dug.y(), dug.z())) {
                continue;
            }
            for (int[] face : FACES) {
                final VillagerQuarryLayout.Cell beside = new VillagerQuarryLayout.Cell(
                    dug.x() + face[0], dug.y() + face[1], dug.z() + face[2], VillagerQuarryLayout.Part.BRANCH);
                if (!layout.contains(id(beside))
                    && this.ground.key(world, beside.x(), beside.y(), beside.z()).map(VillagerMineBlocks::web).orElse(false)) {
                    webs.putIfAbsent(id(beside), beside);
                }
            }
        }
        return List.copyOf(webs.values());
    }

    /**
     * Queues a cobweb a miner left for want of a sword, first, now that it has one; a cell that is no web any more is not.
     *
     * @param key village cluster key
     * @param world the village's world
     * @param web the web's cell
     */
    void queueWeb(final String key, final World world, final VillagerQuarryLayout.Cell web) {
        if (this.ground.key(world, web.x(), web.y(), web.z()).map(VillagerMineBlocks::web).orElse(false)) {
            final Deque<VillagerQuarryLayout.Cell> vein = this.veins.computeIfAbsent(key, ignored -> new ArrayDeque<>());
            if (!vein.contains(web)) {
                vein.addFirst(web);
            }
        }
    }

    /** @return whether a block leaves dirt when dug: dirt, grass and their kin, which a hand digs */
    static boolean dirt(final String block) {
        return ai.epic.villagers.mining.VillagerDirtPitLayout.dirt(block);
    }

    /** A torch on a side wall of the stair's head cell, or on the floor where neither side is solid ({@link VillagerTunnelRule#torch}). */
    private Torch torch(final World world, final VillagerQuarryStore.Quarry quarry, final VillagerQuarryLayout.Cell cell) {
        return VillagerTunnelRule.torch(this.ground, world, quarry.direction(), cell);
    }

    /** Every cell the village's layout digs, as {@link #id}s. */
    private Set<String> planned(final String key) {
        return this.planned.computeIfAbsent(key, ignored -> this.layout(key).stream()
            .map(VillagerQuarryProgress::id).collect(java.util.stream.Collectors.toUnmodifiableSet()));
    }

    /** Ends the current stair only after observing liquid below the hole and air on every other face. */
    Optional<Wait> rotateAtUnsupportedWetTread(final String key, final World world,
                                               final VillagerQuarryLayout.Cell hole) {
        for (int[] face : FACES) {
            final int x = hole.x() + face[0];
            final int y = hole.y() + face[1];
            final int z = hole.z() + face[2];
            if (!world.isChunkLoaded(x >> 4, z >> 4)) return Optional.empty();
            final String block = this.ground.key(world, x, y, z).orElse("");
            final boolean noSupport = face[1] == -1 ? VillagerMineBlocks.fluid(block)
                : switch (block) {
                    case "minecraft:air", "minecraft:cave_air", "minecraft:void_air" -> true;
                    default -> false;
                };
            if (!noSupport) return Optional.empty();
        }
        var quarry = this.quarries.get(key);
        if (!quarry.stairEnded()) {
            quarry = quarry.ended();
            this.quarries.put(key, quarry);
            this.save(key);
            this.logger.info("Village " + key + " quarry stair ends at unsupported wet tread "
                + hole.x() + "," + hole.y() + "," + hole.z() + ".");
        }
        return Optional.of(this.newStair(key, world, quarry, this.layout(key)));
    }

    /**
     * The tread of the first stair step the quarry has dug past whose tread is open, at its own level however deep the
     * hole under it: a block is put back there from the stair above, and nobody is sent down to a hole's floor (live
     * 2026-11-29 on the test server: the fill was aimed at a cave's floor six below Firholt's stair, every approach to it timed
     * out, and a miner died there). Empty when every dug step stands on its tread, and when the first open tread has
     * been given up ({@link #endAtUnsupportedTread}, {@link #treadTryFailed}): no resident is sent past it to one below.
     */
    Optional<Fill> missingTread(final String key, final World world) {
        final List<VillagerQuarryLayout.Cell> cells = this.layout(key);
        final List<VillagerQuarryLayout.Cell> passed = cells.subList(0, Math.min(this.quarries.get(key).next(), cells.size()));
        for (VillagerQuarryLayout.Cell tread : VillagerQuarryLayout.floors(passed)) {
            if (tread.part() != VillagerQuarryLayout.Part.STAIR || !this.open(world, tread.x(), tread.y() + 1, tread.z())
                || !this.open(world, tread.x(), tread.y(), tread.z())) {
                continue;
            }
            return this.treadTries.getOrDefault(key, Map.of()).getOrDefault(id(tread), 0) >= TREAD_TRIES
                ? Optional.empty() : Optional.of(new Fill(tread));
        }
        return Optional.empty();
    }

    /**
     * Ends the current stair at a missing tread that has nothing to place a block against: no block beside or under its
     * cell, each of those five faces read in a loaded chunk and open or liquid. A new stair then begins from the pit's
     * next side, as after {@link #rotateAtUnsupportedWetTread}.
     *
     * @param key village cluster key
     * @param world the quarry's world
     * @param tread the missing tread's cell
     * @return why the miner waits now, empty when a face holds a block or is not read
     */
    Optional<Wait> endAtUnsupportedTread(final String key, final World world, final VillagerQuarryLayout.Cell tread) {
        for (int[] face : FACES) {
            if (face[1] == 1) {
                continue;
            }
            final int x = tread.x() + face[0];
            final int y = tread.y() + face[1];
            final int z = tread.z() + face[2];
            if (!world.isChunkLoaded(x >> 4, z >> 4)) return Optional.empty();
            final String block = this.ground.key(world, x, y, z).orElse("");
            if (VillagerMineBlocks.kind(block) != VillagerMineBlocks.Kind.OPEN && !VillagerMineBlocks.fluid(block)) {
                return Optional.empty();
            }
        }
        this.giveUpTread(key, tread, "no block stands beside or under it to put one back against");
        return Optional.of(this.newStair(key, world, this.quarries.get(key), this.layout(key)));
    }

    /**
     * Counts one failed try at putting a missing tread back, the fill Core could bring nobody within reach of or the
     * wall block for it ({@link #treadSourceFailed}), and at the {@link #TREAD_TRIES}th ends its stair: the tread is
     * reported no more, and the next look begins a new stair from the pit's next side.
     *
     * @param key village cluster key
     * @param tread the missing tread's cell, as {@link #missingTread} named it
     */
    void treadTryFailed(final String key, final VillagerQuarryLayout.Cell tread) {
        final int tries = this.treadTries.computeIfAbsent(key, ignored -> new HashMap<>()).merge(id(tread), 1, Integer::sum);
        if (tries == TREAD_TRIES) {
            this.giveUpTread(key, tread, "it could not be put back in " + TREAD_TRIES + " tries");
        }
    }

    /**
     * Counts a failed or refused dig of the wall block {@link #fillSource} last offered as a try at the tread it was
     * for, so one block nobody can reach is not offered for ever; any other cell changes nothing.
     *
     * @param key village cluster key
     * @param wall the cell whose dig failed or was refused
     */
    void treadSourceFailed(final String key, final VillagerQuarryLayout.Cell wall) {
        final TreadSource source = this.treadSources.get(key);
        if (source != null && source.wall().equals(wall)) {
            this.treadTryFailed(key, source.tread());
        }
    }

    /** Forgets the tries at a tread that is back in place, so a later break of it starts its count again. */
    void treadPutBack(final String key, final VillagerQuarryLayout.Cell tread) {
        final Map<String, Integer> tries = this.treadTries.get(key);
        if (tries != null) {
            tries.remove(id(tread));
        }
        this.treadSources.remove(key);
    }

    /** Ends the stair at a missing tread nobody can put back, saved and said once, and reports the tread no more. */
    private void giveUpTread(final String key, final VillagerQuarryLayout.Cell tread, final String why) {
        this.treadTries.computeIfAbsent(key, ignored -> new HashMap<>()).put(id(tread), TREAD_TRIES);
        final VillagerQuarryStore.Quarry quarry = this.quarries.get(key);
        final boolean ends = quarry != null && !quarry.stairEnded();
        if (ends) {
            this.quarries.put(key, quarry.ended());
            this.save(key);
        }
        this.logger.info("Village " + key + (ends ? " quarry stair ends at missing tread " : " quarry leaves its ended stair's missing tread at ")
            + tread.x() + "," + tread.y() + "," + tread.z() + ": " + why + ".");
    }

    /**
     * The first stair cell the quarry has dug past that is closed again, by gravel or anything else fallen or put
     * into it, in the layout's order from the pit down; empty when the dug stair is open all the way.
     *
     * @param key village cluster key
     * @param world the quarry's world
     * @return the cell to dig open again
     */
    Optional<VillagerQuarryLayout.Cell> blockedStair(final String key, final World world) {
        final VillagerQuarryStore.Quarry quarry = this.quarries.get(key);
        if (quarry == null) {
            return Optional.empty();
        }
        final List<VillagerQuarryLayout.Cell> cells = this.layout(key);
        return cells.subList(0, Math.min(quarry.next(), cells.size())).stream()
            .filter(cell -> cell.part() == VillagerQuarryLayout.Part.STAIR)
            .filter(cell -> {
                final VillagerMineBlocks.Kind kind = this.ground.key(world, cell.x(), cell.y(), cell.z())
                    .map(VillagerMineBlocks::kind).orElse(VillagerMineBlocks.Kind.OPEN);
                return kind == VillagerMineBlocks.Kind.STONE || kind == VillagerMineBlocks.Kind.SOIL || kind == VillagerMineBlocks.Kind.ORE;
            })
            .findFirst();
    }

    /**
     * A wall block a miner may take to put a missing tread back with, when it carries none: beside the head of one of
     * the three stair steps below the broken one, stone or soil (soil only for a miner with no pickaxe, since stone
     * then drops nothing), and no cell the layout digs or stands on. Taking it leaves a niche in the wall and no hole
     * in the way. The block offered is remembered, so a failed dig of it counts against its tread
     * ({@link #treadSourceFailed}).
     *
     * @param key village cluster key
     * @param world the quarry's world
     * @param pickaxeTier the miner's pickaxe tier, 0 for none
     * @return the cell to dig, empty when no tread is missing or no such wall stands there
     */
    Optional<VillagerQuarryLayout.Cell> fillSource(final String key, final World world, final int pickaxeTier) {
        final Optional<Fill> hole = this.missingTread(key, world);
        final VillagerQuarryStore.Quarry quarry = this.quarries.get(key);
        if (hole.isEmpty() || quarry == null) {
            return Optional.empty();
        }
        final int[] ahead = SIDES[Math.floorMod(quarry.direction(), 4)];
        final int[] side = SIDES[Math.floorMod(quarry.direction() + 1, 4)];
        final Set<String> floor = this.floors.computeIfAbsent(key, ignored -> VillagerQuarryLayout.floors(this.layout(key)).stream()
            .map(VillagerQuarryProgress::id).collect(java.util.stream.Collectors.toUnmodifiableSet()));
        final int treadY = hole.orElseThrow().cell().y();
        for (int below = 1; below <= 3; below++) {
            for (int sign : new int[] {1, -1}) {
                final VillagerQuarryLayout.Cell wall = new VillagerQuarryLayout.Cell(
                    hole.orElseThrow().cell().x() + ahead[0] * below + side[0] * sign, treadY + 2 - below,
                    hole.orElseThrow().cell().z() + ahead[1] * below + side[1] * sign, VillagerQuarryLayout.Part.BRANCH);
                final VillagerMineBlocks.Kind kind = this.ground.key(world, wall.x(), wall.y(), wall.z())
                    .map(VillagerMineBlocks::kind).orElse(VillagerMineBlocks.Kind.STOP);
                if ((kind == VillagerMineBlocks.Kind.SOIL || kind == VillagerMineBlocks.Kind.STONE && pickaxeTier > 0)
                    && !this.planned(key).contains(id(wall)) && !floor.contains(id(wall))) {
                    this.treadSources.put(key, new TreadSource(wall, hole.orElseThrow().cell()));
                    return Optional.of(wall);
                }
            }
        }
        return Optional.empty();
    }

    /** Whether a loaded cell is open: an unloaded one counts as closed, so nothing is filled or dug there blind. */
    private boolean open(final World world, final int x, final int y, final int z) {
        return this.ground.key(world, x, y, z).map(VillagerMineBlocks::kind).orElse(VillagerMineBlocks.Kind.STOP)
            == VillagerMineBlocks.Kind.OPEN;
    }

    private static String id(final VillagerQuarryLayout.Cell cell) {
        return cell.x() + "," + cell.y() + "," + cell.z();
    }

    private List<VillagerQuarryLayout.Cell> layout(final String key) {
        final VillagerQuarryStore.Quarry quarry = this.quarries.get(key);
        return this.layouts.computeIfAbsent(key, ignored -> VillagerQuarryLayout.cells(
            quarry.x(), quarry.z(), quarry.surfaceY(), quarry.direction(), quarry.bottomY()
        ));
    }

    private VillagerQuarryStore.Quarry advance(final String key, final VillagerQuarryStore.Quarry quarry) {
        final VillagerQuarryStore.Quarry advanced = quarry.advanced();
        this.quarries.put(key, advanced);
        this.save(key);
        return advanced;
    }

    private boolean besideFluid(final World world, final VillagerQuarryLayout.Cell cell) {
        for (int[] face : FACES) {
            if (this.ground.key(world, cell.x() + face[0], cell.y() + face[1], cell.z() + face[2])
                .map(VillagerMineBlocks::fluid).orElse(false)) {
                return true;
            }
        }
        return false;
    }

    private void save(final String key) {
        try {
            this.store.save(key, this.quarries.get(key));
        } catch (IOException failure) {
            this.logger.warning("Could not save the village quarries: " + failure.getMessage());
        }
    }
}
