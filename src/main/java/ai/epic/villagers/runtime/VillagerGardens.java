package ai.epic.villagers.runtime;

import ai.epic.villagers.farm.VillagerGardenGround;
import ai.epic.villagers.farm.VillagerGardenGround.Cell;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import org.bukkit.World;

/**
 * Reads the garden ground of a village that has no buildable farm plot near its own height, and says what it comes
 * to; it changes nothing in the world ("Small garden plots can be next to a house just don't break
 * the house or paths. Plots can be 1 block with one water if needed try to limit the placed water by maximize the
 * plots per water"; Minds: the read and its line first, the tilling on its word after).
 *
 * <p>Every {@link #CHECK_TICKS}, with no read under way, one eligible village ({@code eligible}: its ring offered nothing within reach of its
 * height) whose read is due has every column within its reach read ({@code reach}: its wall's radius or its
 * defended radius, plus {@link #BEYOND_BLOCKS}, at most {@link #MAX_REACH_BLOCKS}). A column is garden ground when
 * its top block ({@code MOTION_BLOCKING_NO_LEAVES}, so a roof or an overhang is no ground) is one of {@link #SOIL},
 * the two blocks above it are air or a plant a hoe's user clears ({@link #CLEARED}), no lava lies beside it, and the
 * host does not rule the column out ({@code blocked}: a surveyed building's bounds, the cells before a door, a bed,
 * a chest or workstation, a wall line, a farm plot, a quarry or a pit), and no door of any kind stands within
 * {@link #DOOR_CLEAR_BLOCKS} of it, so a house the survey does not see keeps its doorstep too, and no fence, wall
 * block or gate within one, so a pen, a walled yard and a ruin keep their ground. Ground right beside a house wall
 * counts.
 * Columns whose top is water are the standing water. One village is read at a time, {@link #COLUMNS_PER_PASS}
 * columns and then {@link #CELLS_PER_PASS} soil cells a pass, so that no tick carries a village's whole ground. A
 * read that meets a column in an unloaded chunk is no read: it is tried again after {@link #PART_RETRY_TICKS} and
 * said once a day. A whole read is judged by
 * {@link VillagerGardenGround#judge}, kept ({@link #judged}) and logged as one line, and read again after
 * {@link #READ_AGAIN_TICKS}. With it goes what the village would till of that ground
 * ({@link VillagerGardenGround#plan}, {@link #plan}): as many cells as its residents still need, those by standing
 * water first, only within {@code VillagerFarmSites.MAX_CLIMB} of its height and nearest its houses, with water
 * placed only for what is still short; a plan of more than {@link #MAX_WATERS_UNASKED} water cells says that
 * nothing is tilled until the count is approved. A plan is kept over a restart ({@link #keep}) and stands until
 * the ground is read again. Whether a block was placed by a player is not known here; Core answers that when a
 * block is broken.</p>
 *
 * <p>Reads only, through {@link VillagerQuarrySites.Ground}, in loaded chunks, all on the server thread. The judging
 * and the plan, which read no world, run on the common pool over the finished read and are picked up on a later
 * pass. Memory only.</p>
 */
final class VillagerGardens {
    static final long CHECK_TICKS = 200L;
    static final long READ_AGAIN_TICKS = 24_000L;
    static final long PART_RETRY_TICKS = 1_200L;
    /** Blocks beyond a village's wall or defended radius its garden ground is read. */
    static final int BEYOND_BLOCKS = 4;
    static final int MAX_REACH_BLOCKS = 64;
    /** Blocks across from any door, surveyed or not, within which no cell is garden ground. */
    static final int DOOR_CLEAR_BLOCKS = 2;
    /** Top blocks a garden cell may be tilled from. */
    static final Set<String> SOIL = Set.of("minecraft:grass_block", "minecraft:dirt", "minecraft:coarse_dirt",
        "minecraft:rooted_dirt");
    /** What may stand in the two blocks above a garden cell: nothing, or a plant cleared as the cell is tilled. */
    static final Set<String> CLEARED = Set.of("minecraft:air", "minecraft:cave_air", "minecraft:short_grass", "minecraft:fern",
        "minecraft:tall_grass", "minecraft:large_fern", "minecraft:snow");
    private static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    /** Columns read a pass of the host (every ten ticks) while a village's ground is being read: about three thousand block reads. */
    static final int COLUMNS_PER_PASS = 1_024;
    /**
     * Soil cells checked a pass for a door, a fence or lava near them: about ten thousand block reads. Halved after
     * the first live read cost a tick some 70 ms (the test server, 2026-11-13).
     */
    static final int CELLS_PER_PASS = 96;
    /** How far a walk of Villagers may drop: ground more than this above a cell cannot be dropped from onto it. */
    static final int SAFE_DROP_BLOCKS = 3;
    /** Water cells a plan may place before it tills nothing and waits for that count to be approved (Minds: it is the maintainer's). */
    static final int MAX_WATERS_UNASKED = 2;

    /** Says which columns of a village are ruled out for a garden; asked once a read. */
    @FunctionalInterface
    interface Blocked {
        /** @return for a village, whether the column at x, z is kept clear of gardens */
        java.util.function.BiPredicate<Integer, Integer> of(String villageKey);
    }

    private final VillagerQuarrySites.Ground ground;
    private final Logger logger;
    private final Map<String, Long> nextReadTick = new HashMap<>();
    private final Map<String, Long> partSaidUntil = new HashMap<>();
    private final Map<String, VillagerGardenGround.Judged> judged = new HashMap<>();
    private final Map<String, VillagerGardenGround.Plan> plans = new HashMap<>();
    private java.util.function.BiConsumer<String, VillagerGardenGround.Plan> kept = (village, plan) -> { };
    private java.util.function.ToIntFunction<String> need = village -> 0;
    private java.util.function.Function<String, java.util.List<int[]>> houses = village -> java.util.List.of();
    private long nextCheckTick = Long.MIN_VALUE;
    /** The read under way, one village at a time, a slice a pass; null with none. */
    private Reading reading;

    /**
     * Creates the reader.
     *
     * @param ground block reads in loaded chunks
     * @param logger plugin logger
     */
    VillagerGardens(final VillagerQuarrySites.Ground ground, final Logger logger) {
        this.ground = Objects.requireNonNull(ground, "ground");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Reads one eligible village's garden ground when a read is due.
     *
     * @param currentTick server tick
     * @param capture the resident capture
     * @param eligible whether a village (by key) has no buildable plot near its height
     * @param reach a village's wall radius or defended radius, in blocks
     * @param blocked the columns kept clear of gardens
     */
    void tick(
        final long currentTick,
        final VillagerResidentCapture capture,
        final Predicate<String> eligible,
        final ToDoubleFunction<VillagerResidentCapture.Village> reach,
        final Blocked blocked,
        final java.util.function.ToIntFunction<String> need,
        final java.util.function.Function<String, java.util.List<int[]>> houses
    ) {
        this.need = need;
        this.houses = houses;
        if (!capture.complete()) {
            return;
        }
        if (this.reading != null) {
            this.advance(currentTick, capture);
            return;
        }
        if (currentTick < this.nextCheckTick) {
            return;
        }
        this.nextCheckTick = currentTick + CHECK_TICKS;
        this.judged.keySet().retainAll(capture.villages().keySet());
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final String key = village.key();
            if (!eligible.test(key)) {
                this.judged.remove(key);
                continue;
            }
            if (currentTick < this.nextReadTick.getOrDefault(key, Long.MIN_VALUE)) {
                continue;
            }
            final int radius = (int) Math.min(MAX_REACH_BLOCKS, Math.ceil(reach.applyAsDouble(village)) + BEYOND_BLOCKS);
            // One village at a time, a slice a pass: a village's ground is some tens of thousands of block reads (live
            // 2026-11-13: read and judged in one tick, it held the server long enough to drop a player).
            this.reading = new Reading(key, radius, village.center().getBlockX(), village.center().getBlockZ(), blocked.of(key));
            return;
        }
    }

    /** Reads on: a slice of columns, then a slice of soil cells checked for what stands near, then the judgement. */
    private void advance(final long currentTick, final VillagerResidentCapture capture) {
        final Reading read = this.reading;
        final VillagerResidentCapture.Village village = capture.villages().get(read.key);
        if (village == null) {
            this.reading = null;
            return;
        }
        final World world = village.world();
        final int side = 2 * read.radius + 3;
        for (int done = 0; done < COLUMNS_PER_PASS && read.column < side * side; done++, read.column++) {
            final int x = read.cx - read.radius - 1 + read.column / side;
            final int z = read.cz - read.radius - 1 + read.column % side;
            final Optional<Integer> top = this.ground.surface(world, x, z);
            if (top.isEmpty()) {
                this.reading = null;
                this.nextReadTick.put(read.key, currentTick + PART_RETRY_TICKS);
                if (currentTick >= this.partSaidUntil.getOrDefault(read.key, Long.MIN_VALUE)) {
                    this.partSaidUntil.put(read.key, currentTick + READ_AGAIN_TICKS);
                    this.logger.info("Village " + read.key + "'s garden ground is not read: part of the " + read.radius
                        + " blocks round its middle is not loaded; it is read once all of it is.");
                }
                return;
            }
            final int y = top.orElseThrow();
            read.tops.put(column(x, z), y);
            final String block = this.ground.key(world, x, y, z).orElse("");
            if (block.equals("minecraft:water")) {
                read.standing.add(new Cell(x, y, z));
            } else if (SOIL.contains(block) && Math.hypot(x - read.cx, z - read.cz) <= read.radius && !read.blocked.test(x, z)
                && CLEARED.contains(this.ground.key(world, x, y + 1, z).orElse(""))
                && CLEARED.contains(this.ground.key(world, x, y + 2, z).orElse(""))) {
                read.unchecked.add(new Cell(x, y, z));
            }
        }
        if (read.column < side * side) {
            return;
        }
        for (int done = 0; done < CELLS_PER_PASS && !read.unchecked.isEmpty(); done++) {
            final Cell cell = read.unchecked.poll();
            // No door within two blocks, whatever the survey knows: a house it does not see, one barricaded at the moment
            // or one it never took for a building, keeps its doorstep (Minds, 2026-11-13). A roofed cell is no ground
            // already, its top being the roof, so the inside of such a house is safe without this. Nor a fence, wall or
            // gate within one: a pen, a walled yard and a ruin keep their ground. Nor lava beside it.
            if (!this.near(world, cell, DOOR_CLEAR_BLOCKS, kind -> kind.endsWith("_door"))
                && !this.near(world, cell, 1, kind -> kind.endsWith("_fence") || kind.endsWith("_fence_gate") || kind.endsWith("_wall"))
                && java.util.Arrays.stream(SIDES).noneMatch(beside -> this.ground.key(world, cell.x() + beside[0],
                    read.tops.getOrDefault(column(cell.x() + beside[0], cell.z() + beside[1]), cell.y()), cell.z() + beside[1])
                    .orElse("").equals("minecraft:lava"))) {
                read.soil.add(cell);
            }
        }
        if (!read.unchecked.isEmpty()) {
            return;
        }
        if (read.judging == null) {
            // The judging and the plan are pure and take a real village some hundred milliseconds (the test server, 2026-11-13:
            // the read's minute still peaked at 170 ms a tick with the slices halved), so they run off the server
            // thread on what was read; only the block under each cell, which decides whether it would hold water, is
            // read here first.
            final Set<Cell> floored = new HashSet<>();
            for (Cell cell : read.soil) {
                if (!CLEARED.contains(this.ground.key(world, cell.x(), cell.y() - 1, cell.z()).orElse("minecraft:air"))) {
                    floored.add(cell);
                }
            }
            final java.util.function.Predicate<Cell> holds = cell -> floored.contains(cell) && java.util.Arrays.stream(SIDES)
                // Dug out, it holds water when the ground on all four sides stands at least as high and is not water itself,
                // and it has a block under it.
                .allMatch(beside -> {
                    final Integer top = read.tops.get(column(cell.x() + beside[0], cell.z() + beside[1]));
                    return top != null && top >= cell.y() && !read.standing.contains(new Cell(cell.x() + beside[0], top, cell.z() + beside[1]));
                });
            final java.util.List<int[]> boxes = this.houses.apply(read.key);
            final int needed = this.need.applyAsInt(read.key);
            final int villageY = village.center().getBlockY();
            read.judging = java.util.concurrent.CompletableFuture.supplyAsync(() -> new Object[] {
                VillagerGardenGround.judge(read.soil, read.standing, holds),
                // What it would till of that: the need decides, ground by standing water first, only near its own height.
                VillagerGardenGround.plan(read.soil, read.standing, holds, needed, villageY, ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB,
                    cell -> boxes.stream().mapToDouble(box -> Math.hypot(Math.max(0, Math.max(box[0] - cell.x(), cell.x() - box[2])),
                        Math.max(0, Math.max(box[1] - cell.z(), cell.z() - box[3])))).min().orElse(0.0D),
                    cell -> level(cell, read.tops, read.standing))});
            return;
        }
        if (!read.judging.isDone()) {
            return;
        }
        this.reading = null;
        final Object[] result;
        try {
            result = read.judging.join();
        } catch (java.util.concurrent.CompletionException failure) {
            this.nextReadTick.put(read.key, currentTick + READ_AGAIN_TICKS);
            this.logger.log(java.util.logging.Level.WARNING, "Village " + read.key + "'s garden ground could not be judged; it is read again in a day.", failure);
            return;
        }
        final VillagerGardenGround.Judged judgement = (VillagerGardenGround.Judged) result[0];
        final VillagerGardenGround.Plan plan = (VillagerGardenGround.Plan) result[1];
        this.nextReadTick.put(read.key, currentTick + READ_AGAIN_TICKS);
        this.judged.put(read.key, judgement);
        this.logger.info("Village " + read.key + " garden ground: " + line(judgement));
        this.plans.put(read.key, plan);
        this.kept.accept(read.key, plan);
        this.logger.info("Village " + read.key + " gardens: " + planLine(plan));
    }

    /** The plan's text after the village: what would be tilled by which water, and whether it waits for approval. */
    static String planLine(final VillagerGardenGround.Plan plan) {
        if (plan.need() <= 0) {
            return "it needs no more field cells; nothing is tilled.";
        }
        return "it needs " + plan.need() + " more field cells within " + ai.epic.villagers.farm.VillagerFarmSites.MAX_CLIMB
            + " blocks of its height; it would till " + plan.byWater().size() + " by water already there and "
            + plan.waters().stream().mapToInt(water -> water.serves().size()).sum() + " by " + plan.waters().size() + " water cells to place"
            + (plan.waters().isEmpty() ? "" : " (" + plan.waters().stream().map(water -> water.cell().x() + "," + water.cell().y() + ","
                + water.cell().z() + " serves " + water.serves().size()).collect(Collectors.joining("; ")) + ")")
            + ", every tilled cell level all round; " + plan.waiting() + " more of the need lie on ground open to a landing and wait; "
            + plan.unmet() + " of the need is not met by its ground."
            + (plan.waters().size() > MAX_WATERS_UNASKED ? " More than " + MAX_WATERS_UNASKED
                + " water cells: nothing is tilled until that count is approved." : "");
    }

    /**
     * Whether no walk can land on a cell: the ground of all eight cells about it stands at its own height, or is
     * water, or stands more than {@link #SAFE_DROP_BLOCKS} above it (a house's roof), from which no walk drops. Ground
     * one to three higher can be dropped from, and ground lower is jumped up from.
     */
    static boolean level(final Cell cell, final Map<Long, Integer> tops, final Set<Cell> standing) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                final Integer top = tops.get(column(cell.x() + dx, cell.z() + dz));
                if ((dx != 0 || dz != 0) && (top == null || top != cell.y() && top <= cell.y() + SAFE_DROP_BLOCKS
                    && !standing.contains(new Cell(cell.x() + dx, top, cell.z() + dz)))) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Takes up the plans kept from before a restart and sets where a new plan is kept, so that a village tills on
     * without its ground being read again first (Minds, 2026-11-13: every read costs a stand by the village).
     *
     * @param stored the plans kept, by village key
     * @param keep called with a village's key and its new plan whenever one is made
     */
    void keep(final Map<String, VillagerGardenGround.Plan> stored, final java.util.function.BiConsumer<String, VillagerGardenGround.Plan> keep) {
        this.plans.putAll(stored);
        this.kept = Objects.requireNonNull(keep, "keep");
        // A plain line: it is written at start, before anybody can have switched activity lines on.
        stored.forEach((key, plan) -> VillagerActivityLogger.plain(this.logger)
            .info("Village " + key + " gardens, kept from before the restart: " + planLine(plan)));
    }

    /** @return what a village would till of its garden ground, as planned at its last whole read */
    Optional<VillagerGardenGround.Plan> plan(final String villageKey) {
        return Optional.ofNullable(this.plans.get(villageKey));
    }

    /** The line's text after the village: {@code N cells in M patches at heights y A to y B, …}. */
    static String line(final VillagerGardenGround.Judged judged) {
        final int cells = judged.soil().size() + judged.waters().size();
        if (cells == 0) {
            return "0 cells; it has no ground to till between or beside its houses.";
        }
        return cells + " cells in " + judged.patches() + " patches at heights y " + judged.lowest() + " to y " + judged.highest() + ", "
            + judged.byWater() + " already by water, " + judged.waters().size() + " water cells would serve " + judged.served() + " more"
            + (judged.waters().isEmpty() ? "" : " (each: " + judged.waters().stream().limit(24)
                .map(water -> String.valueOf(water.serves())).collect(Collectors.joining(", "))
                + (judged.waters().size() > 24 ? ", …" : "") + ")")
            + ", " + judged.dry() + " stay dry.";
    }

    /** @return a village's garden ground as last read whole, empty before that or for a village with a plot near home */
    Optional<VillagerGardenGround.Judged> judged(final String villageKey) {
        return Optional.ofNullable(this.judged.get(villageKey));
    }

    /** Whether a block of a kind stands within some blocks of a cell across, on its ground or up to two above. */
    private boolean near(final World world, final Cell cell, final int blocks, final java.util.function.Predicate<String> kind) {
        for (int dx = -blocks; dx <= blocks; dx++) {
            for (int dz = -blocks; dz <= blocks; dz++) {
                for (int dy = 0; dy <= 2; dy++) {
                    if (kind.test(this.ground.key(world, cell.x() + dx, cell.y() + dy, cell.z() + dz).orElse(""))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** A village's read under way. */
    private static final class Reading {
        private final String key;
        private final int radius;
        private final int cx;
        private final int cz;
        private final java.util.function.BiPredicate<Integer, Integer> blocked;
        private final Map<Long, Integer> tops = new HashMap<>();
        private final Set<Cell> standing = new HashSet<>();
        private final java.util.ArrayDeque<Cell> unchecked = new java.util.ArrayDeque<>();
        private final Set<Cell> soil = new HashSet<>();
        private int column;
        /** The judgement and the plan, worked out off the server thread once the read is whole; null before. */
        private java.util.concurrent.CompletableFuture<Object[]> judging;

        private Reading(final String key, final int radius, final int cx, final int cz, final java.util.function.BiPredicate<Integer, Integer> blocked) {
            this.key = key;
            this.radius = radius;
            this.cx = cx;
            this.cz = cz;
            this.blocked = blocked;
        }
    }

    /** Forgets every read. */
    void stop() {
        this.reading = null;
        this.nextReadTick.clear();
        this.partSaidUntil.clear();
        this.judged.clear();
        this.nextCheckTick = Long.MIN_VALUE;
    }

    private static long column(final int x, final int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }
}
