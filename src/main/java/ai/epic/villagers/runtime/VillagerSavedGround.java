package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiOutcome;
import ai.epic.core.api.ApiResult;
import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.core.api.world.BlockKeyFact;
import ai.epic.core.api.world.BlockKeyRead;
import ai.epic.core.api.world.BlockKeyReadId;
import ai.epic.core.api.world.BlockKeyReadRequest;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.bukkit.World;

/**
 * Ground reads for a dirt pit's siting ({@link VillagerDirtPitSites}) that reach chunks nobody has loaded, read from
 * their saves through Core without loading or generating anything (Minds, as director, 2026-11-14: Sandwall found no
 * pit site because 17 of its 24 candidates lay in chunks no body had loaded, so it never learnt it had no dirt ground
 * and never dug the sand it could frame its plots with).
 *
 * <p>A column or a block in a loaded chunk is read from Paper at once ({@code paper}). One in a chunk not loaded is
 * answered from what Core last read of it and, when nothing fresh is known, queued: {@link #tick} sends the queued
 * columns as Core ground reads ({@link WorldSurveyService#readGround}, up to {@link GroundReadRequest#MAXIMUM_COLUMNS}
 * a read) and the queued blocks as block-key reads ({@link WorldSurveyService#readBlocks}, Core API 3.3, up to
 * {@link BlockKeyReadRequest#MAXIMUM_CELLS} a read), as many as Core admits at a time and at most {@link #SENDS_PER_TICK}
 * of each a tick, and polls them on later ticks; a read Core no longer knows when polled is queued again, first.
 * Prepared pit squares retain the covered chunks' saved-data revisions and earliest expiry.
 * A loaded chunk or a changed version forces the ordinary chooser to read its terrain again.
 * A block a resident waits on ({@link #keyNow}) is queued first, read again at once when Core found no save of it, and
 * while one waits block reads are sent before ground reads, Core admitting only a few reads a plugin at a time; a batch
 * refused only for that keeps its place at the head.
 * Pit squares use {@link #readSurface} to read the height, block and missing-save state from one saved column.
 * A siting look that meets an unread place therefore answers "not loaded" this time and reads it at a later look.
 * Core's ground is turned into what Paper's {@code MOTION_BLOCKING_NO_LEAVES} top would show: the top of a trunk
 * standing on the column, else the top of a fluid standing above the ground, else the ground. A column Core reports
 * with no usable save is {@link #unsaved}: read, with no ground to dig; a block there answers {@link #UNSAVED}, a key
 * no block has, so a scan that meets it refuses the place rather than waiting for it. What was read is kept
 * {@link #FRESH_TICKS}.
 * Memory only. Server-thread only.</p>
 */
final class VillagerSavedGround implements VillagerQuarrySites.Ground {
    /** How long a read column or block answers before it is read again, in ticks. */
    static final long FRESH_TICKS = 6_000L;
    /** The most columns, or blocks, waiting to be read; more are asked again at a later look. */
    static final int MAX_QUEUED = 16_384;
    /**
     * How many reads of each kind are sent in one tick. A batch in loaded chunks finishes inside its submit and holds no
     * slot, and Core keeps only its newest 256 finished reads, evicting the oldest at each submit (Core, 2026-12-01), so
     * an unbounded tick of them could evict a finished read before it is polled.
     */
    static final int SENDS_PER_TICK = 16;
    /** How often the line on a waited-on block is said, in ticks. */
    static final long SAY_TICKS = 1_200L;
    /** The key a block answers when Core found no save of its chunk: no block has it, so it is never natural. */
    static final String UNSAVED = "epicai:unsaved";
    /** Core's refusal while the plugin's ground and block reads fill every slot it admits. */
    static final String SATURATED = "ground_reads_saturated";

    private record Column(UUID world, int x, int z) {
    }

    /** A chunk whose saved column data can change independently of other villages. */
    private record Chunk(UUID world, int x, int z) { }

    /** Stamp on a complete saved square. Loading a covered chunk puts its native terrain back in charge. */
    record SavedSquare(List<Surface> columns, java.util.function.BooleanSupplier current) { }

    private record Cell(UUID world, int x, int y, int z) {
    }

    private record Read<T>(T fact, long atTick) {
    }

    /** A read Core is making: the world and the places it reads, put back in the queue if Core no longer knows it. */
    private record Pending<T>(UUID world, List<T> places, long sentTick) {
    }

    private final WorldSurveyService survey;
    private final VillagerQuarrySites.Ground paper;
    private final Map<Column, Read<GroundColumnFact>> columns = new HashMap<>();
    private final Map<Cell, Read<Optional<String>>> cells = new HashMap<>();
    private final LinkedHashSet<Column> queuedColumns = new LinkedHashSet<>();
    private final LinkedHashSet<Cell> queuedCells = new LinkedHashSet<>();
    /** Cells a resident waits on ({@link #keyNow}) not yet answered: while any waits, block reads go before ground reads. */
    private final Set<Cell> waitedOn = new java.util.HashSet<>();
    private final Map<GroundReadId, Pending<Column>> groundReads = new HashMap<>();
    private final Map<BlockKeyReadId, Pending<Cell>> blockReads = new HashMap<>();
    private final Map<Chunk, Long> columnVersions = new HashMap<>();
    private long revision;
    private long epoch;
    private long now;
    private long purgedAt;
    private long saidAt;
    private String lastRefusal = "none";
    private java.util.function.Consumer<String> say = ignored -> { };

    /**
     * Says, at most once a minute while a resident waits on a block not read, how the reads stand: what waits, what is
     * queued, which reads run and since when, and Core's last refusal (live 2026-12-01 on the test server: Greywell's miner waited
     * on -252,52,826 through three fixes, and Core logs nothing per read).
     *
     * @param say where the line goes
     */
    void say(final java.util.function.Consumer<String> say) {
        this.say = Objects.requireNonNull(say, "say");
    }

    /** @return whether a resident waits on a block not read yet, which other block readers let go first */
    boolean waiting() {
        return !this.waitedOn.isEmpty();
    }

    /**
     * @param survey Core's world survey, read for chunks not loaded
     * @param paper the reads of loaded chunks
     */
    VillagerSavedGround(final WorldSurveyService survey, final VillagerQuarrySites.Ground paper) {
        this.survey = Objects.requireNonNull(survey, "survey");
        this.paper = Objects.requireNonNull(paper, "paper");
    }

    @Override
    public Optional<Integer> surface(final World world, final int x, final int z) {
        if (world.isChunkLoaded(x >> 4, z >> 4)) {
            return this.paper.surface(world, x, z);
        }
        return this.column(world, x, z).flatMap(VillagerSavedGround::top);
    }

    @Override
    public Surface readSurface(final World world, final int x, final int z) {
        if (world.isChunkLoaded(x >> 4, z >> 4)) {
            final Surface live = this.paper.readSurface(world, x, z);
            return live == MissingSurface.UNSAVED ? MissingSurface.UNREAD : live;
        }
        final Optional<GroundColumnFact> fact = this.column(world, x, z);
        if (fact.isEmpty()) {
            return MissingSurface.UNREAD;
        }
        return savedSurface(fact.orElseThrow());
    }

    private static Surface savedSurface(final GroundColumnFact observed) {
        if (observed.source() == GroundReadSource.UNREAD) {
            return MissingSurface.UNSAVED;
        }
        final Optional<Integer> height = top(observed);
        return height.isPresent() ? new SurfaceBlock(height.orElseThrow(), topKey(observed)) : MissingSurface.UNREAD;
    }

    /** Reads only already-present saved facts; this schedules no I/O. The freshness check is server-thread only. */
    Optional<SavedSquare> savedSquare(final World world, final int x, final int z, final int side) {
        final Map<Chunk, Long> chunks = new HashMap<>();
        final UUID worldId = world.getUID();
        for (int cx = x >> 4; cx <= (x + side - 1) >> 4; cx++) {
            for (int cz = z >> 4; cz <= (z + side - 1) >> 4; cz++) {
                if (world.isChunkLoaded(cx, cz)) return Optional.empty();
                final Chunk chunk = new Chunk(worldId, cx, cz);
                chunks.put(chunk, this.columnVersions.getOrDefault(chunk, 0L));
            }
        }
        final List<Surface> facts = new ArrayList<>(side * side);
        long expires = Long.MAX_VALUE;
        for (int dx = 0; dx < side; dx++) {
            for (int dz = 0; dz < side; dz++) {
                final Read<GroundColumnFact> read = this.columns.get(new Column(worldId, x + dx, z + dz));
                if (read == null || !this.fresh(read)) return Optional.empty();
                expires = Math.min(expires, read.atTick() + FRESH_TICKS);
                facts.add(savedSurface(read.fact()));
            }
        }
        final long deadline = expires;
        final long observedEpoch = this.epoch;
        return Optional.of(new SavedSquare(List.copyOf(facts), () -> this.epoch == observedEpoch && this.now < deadline && chunks.entrySet().stream()
            .allMatch(entry -> !world.isChunkLoaded(entry.getKey().x(), entry.getKey().z())
                && this.columnVersions.getOrDefault(entry.getKey(), 0L).equals(entry.getValue()))));
    }

    @Override
    public Optional<String> key(final World world, final int x, final int y, final int z) {
        if (world.isChunkLoaded(x >> 4, z >> 4)) {
            return this.paper.key(world, x, y, z);
        }
        final Read<GroundColumnFact> column = this.columns.get(new Column(world.getUID(), x, z));
        if (column != null && this.fresh(column) && top(column.fact()).filter(top -> top == y).isPresent()) {
            return Optional.of(topKey(column.fact()));
        }
        final Cell cell = new Cell(world.getUID(), x, y, z);
        final Read<Optional<String>> read = this.cells.get(cell);
        if (read != null && this.fresh(read)) {
            return read.fact();
        }
        queue(this.queuedCells, cell);
        return Optional.empty();
    }

    /**
     * As {@link #key}, but a block not read is put first in the queue, even a full one (live 2026-12-01 on the test server, Core's
     * check the same day: four quarries waited on their next cells for whole windows while a queue of up to
     * {@link #MAX_QUEUED} scan cells, drained {@link BlockKeyReadRequest#MAXIMUM_CELLS} a read, kept them out; Core read
     * each of those cells from its save at once).
     */
    @Override
    public Optional<String> keyNow(final World world, final int x, final int y, final int z) {
        final Optional<String> read = this.key(world, x, y, z);
        if (world.isChunkLoaded(x >> 4, z >> 4)) {
            return read;
        }
        final Cell cell = new Cell(world.getUID(), x, y, z);
        if (read.filter(UNSAVED::equals).isPresent()) {
            // A cell a resident waits on is not left on "no save" for FRESH_TICKS: it is read again at once (live
            // 2026-12-01 on the test server: Greywell's miner waited six minutes on -252,52,826 beside the cells it had just dug).
            this.cells.remove(cell);
        } else if (read.isPresent()) {
            return read;
        }
        this.queuedCells.remove(cell);
        this.queuedCells.addFirst(cell);
        this.waitedOn.add(cell);
        return read;
    }

    @Override
    public boolean unsaved(final World world, final int x, final int z) {
        if (world.isChunkLoaded(x >> 4, z >> 4)) {
            return false;
        }
        final Read<GroundColumnFact> column = this.columns.get(new Column(world.getUID(), x, z));
        return column != null && this.fresh(column) && column.fact().source() == GroundReadSource.UNREAD;
    }

    /**
     * Polls the reads Core is making and sends what is queued, as far as Core admits.
     *
     * @param currentTick the server tick
     */
    void tick(final long currentTick) {
        this.now = currentTick;
        this.pollGround();
        this.pollBlocks();
        // Core admits few reads a plugin at a time; a pit siting's column reads, asked again every look, took every slot
        // while a miner waited on its next cell (live 2026-12-01 on the test server), so a waited-on cell's read goes first.
        if (this.waitedOn.isEmpty()) {
            this.sendGround();
            this.sendBlocks();
        } else {
            this.sendBlocks();
            this.sendGround();
        }
        if (!this.waitedOn.isEmpty() && currentTick - this.saidAt >= SAY_TICKS) {
            this.saidAt = currentTick;
            final Cell first = this.waitedOn.iterator().next();
            final long oldest = this.blockReads.values().stream().mapToLong(Pending::sentTick).min().orElse(currentTick);
            this.say.accept("Saved ground: " + this.waitedOn.size() + " block(s) waited on, first " + first.x() + "," + first.y()
                + "," + first.z() + " (" + (this.queuedCells.contains(first) ? "queued at " + position(first) : "not queued")
                + "); " + this.queuedCells.size() + " blocks and " + this.queuedColumns.size() + " columns queued; "
                + this.blockReads.size() + " block and " + this.groundReads.size() + " ground reads running, the oldest block read for "
                + (currentTick - oldest) + " ticks; Core's last refusal: " + this.lastRefusal + ".");
        }
        if (currentTick - this.purgedAt >= FRESH_TICKS) {
            this.purgedAt = currentTick;
            this.columns.values().removeIf(read -> !this.fresh(read));
            this.columnVersions.clear();
            this.epoch++;
            this.cells.values().removeIf(read -> !this.fresh(read));
        }
    }

    /** Forgets what was read and what waits to be; reads Core is still making are dropped. */
    void stop() {
        this.columns.clear();
        this.columnVersions.clear();
        this.epoch++;
        this.cells.clear();
        this.queuedColumns.clear();
        this.queuedCells.clear();
        this.waitedOn.clear();
        this.groundReads.clear();
        this.blockReads.clear();
    }

    private Optional<GroundColumnFact> column(final World world, final int x, final int z) {
        final Column column = new Column(world.getUID(), x, z);
        final Read<GroundColumnFact> read = this.columns.get(column);
        if (read != null && this.fresh(read)) {
            return Optional.of(read.fact());
        }
        queue(this.queuedColumns, column);
        return Optional.empty();
    }

    /** The height Paper's top without leaves would show: a trunk's top, else a fluid's, else the ground's. */
    private static Optional<Integer> top(final GroundColumnFact fact) {
        if (fact.source() == GroundReadSource.UNREAD || fact.groundY().isEmpty()) {
            return Optional.empty();
        }
        if (fact.trunk().isPresent()) {
            return Optional.of(fact.trunk().orElseThrow().topY());
        }
        if (fact.fluid() != GroundFluid.NONE) {
            return Optional.of(Math.max(fact.groundY().getAsInt(), fact.fluidTopY().getAsInt()));
        }
        return Optional.of(fact.groundY().getAsInt());
    }

    private static String topKey(final GroundColumnFact fact) {
        if (fact.trunk().isPresent()) {
            return fact.trunk().orElseThrow().logBlock();
        }
        if (fact.fluid() != GroundFluid.NONE && fact.fluidTopY().getAsInt() > fact.groundY().getAsInt()) {
            return fact.fluid() == GroundFluid.LAVA ? "minecraft:lava" : "minecraft:water";
        }
        return fact.groundBlock().orElseThrow();
    }

    private boolean fresh(final Read<?> read) {
        return this.now - read.atTick() < FRESH_TICKS;
    }

    private static <T> void queue(final Set<T> queue, final T item) {
        if (queue.size() < MAX_QUEUED) {
            queue.add(item);
        }
    }

    private void pollGround() {
        for (Map.Entry<GroundReadId, Pending<Column>> entry : Map.copyOf(this.groundReads).entrySet()) {
            final ApiResult<GroundRead> read = this.survey.groundRead(entry.getKey());
            if (read.succeeded() && read.value().orElseThrow().state() == GroundReadState.READING) {
                continue;
            }
            this.groundReads.remove(entry.getKey());
            if (!read.succeeded()) {
                // Core no longer knows it (evicted unpolled): its columns are read again, first.
                requeueFirst(this.queuedColumns, entry.getValue().places());
            } else if (read.value().orElseThrow().state() == GroundReadState.COMPLETE) {
                final long version = ++this.revision;
                for (GroundColumnFact fact : read.value().orElseThrow().columns()) {
                    this.columns.put(new Column(entry.getValue().world(), fact.x(), fact.z()), new Read<>(fact, this.now));
                    this.columnVersions.put(new Chunk(entry.getValue().world(), fact.x() >> 4, fact.z() >> 4), version);
                }
            }
        }
    }

    private void pollBlocks() {
        for (Map.Entry<BlockKeyReadId, Pending<Cell>> entry : Map.copyOf(this.blockReads).entrySet()) {
            final ApiResult<BlockKeyRead> read = this.survey.blockKeyRead(entry.getKey());
            if (read.succeeded() && read.value().orElseThrow().state() == GroundReadState.READING) {
                continue;
            }
            this.blockReads.remove(entry.getKey());
            if (!read.succeeded()) {
                requeueFirst(this.queuedCells, entry.getValue().places());
            } else if (read.value().orElseThrow().state() == GroundReadState.COMPLETE) {
                for (BlockKeyFact fact : read.value().orElseThrow().blocks()) {
                    final BlockCoordinate at = fact.cell();
                    this.waitedOn.remove(new Cell(entry.getValue().world(), at.x(), at.y(), at.z()));
                    this.cells.put(new Cell(entry.getValue().world(), at.x(), at.y(), at.z()), new Read<>(
                        fact.source() == GroundReadSource.UNREAD ? Optional.of(UNSAVED) : fact.blockKey(), this.now));
                }
            }
        }
    }

    private void sendGround() {
        for (int sent = 0; sent < SENDS_PER_TICK && !this.queuedColumns.isEmpty(); sent++) {
            final UUID world = this.queuedColumns.iterator().next().world();
            final List<Column> batch = take(this.queuedColumns, world, GroundReadRequest.MAXIMUM_COLUMNS);
            final ApiResult<GroundReadId> submitted = this.survey.readGround(new GroundReadRequest(
                VillagerOwnership.PLUGIN_KEY, world, batch.stream().map(column -> new GroundColumn(column.x(), column.z())).toList()));
            if (!accepted(submitted)) {
                this.lastRefusal = "ground " + submitted.code();
                requeue(this.queuedColumns, batch, submitted);
                return;
            }
            this.groundReads.put(submitted.value().orElseThrow(), new Pending<>(world, batch, this.now));
        }
    }

    private void sendBlocks() {
        for (int sent = 0; sent < SENDS_PER_TICK && !this.queuedCells.isEmpty(); sent++) {
            final UUID world = this.queuedCells.iterator().next().world();
            final List<Cell> batch = take(this.queuedCells, world, BlockKeyReadRequest.MAXIMUM_CELLS);
            final ApiResult<BlockKeyReadId> submitted = this.survey.readBlocks(new BlockKeyReadRequest(
                VillagerOwnership.PLUGIN_KEY, world, batch.stream().map(cell -> new BlockCoordinate(cell.x(), cell.y(), cell.z())).toList()));
            if (!accepted(submitted)) {
                this.lastRefusal = "block " + submitted.code();
                requeue(this.queuedCells, batch, submitted);
                return;
            }
            this.blockReads.put(submitted.value().orElseThrow(), new Pending<>(world, batch, this.now));
        }
    }

    /**
     * Puts a refused batch back. Refused only because Core's read slots are busy, it goes back to the head of its queue in
     * its order. Live 2026-12-01 on the test server: put back at the tail, the cell Greywell's miner waited on, refused while the
     * slots were busy, fell behind thousands of scan cells, and the free slots went to those. Refused for any other reason,
     * it goes to the tail, so a batch Core will not read never holds up the rest.
     */
    private static <T> void requeue(final LinkedHashSet<T> queue, final List<T> batch, final ApiResult<?> refusal) {
        if (SATURATED.equals(refusal.code())) {
            requeueFirst(queue, batch);
        } else {
            queue.addAll(batch);
        }
    }

    private int position(final Cell cell) {
        int at = 0;
        for (Cell queued : this.queuedCells) {
            if (queued.equals(cell)) {
                return at;
            }
            at++;
        }
        return -1;
    }

    /** Puts places back at the head of their queue, in their order. */
    private static <T> void requeueFirst(final LinkedHashSet<T> queue, final List<T> batch) {
        for (int i = batch.size() - 1; i >= 0; i--) {
            queue.remove(batch.get(i));
            queue.addFirst(batch.get(i));
        }
    }

    private static boolean accepted(final ApiResult<?> submitted) {
        return (submitted.outcome() == ApiOutcome.ACCEPTED || submitted.succeeded()) && submitted.value().isPresent();
    }

    /** Takes up to {@code limit} queued places of one world, in the order they were queued. */
    private static <T> List<T> take(final Set<T> queue, final UUID world, final int limit) {
        final List<T> batch = new ArrayList<>();
        final Iterator<T> iterator = queue.iterator();
        while (iterator.hasNext() && batch.size() < limit) {
            final T item = iterator.next();
            final UUID of = item instanceof Column column ? column.world() : ((Cell) item).world();
            if (of.equals(world)) {
                batch.add(item);
                iterator.remove();
            }
        }
        return batch;
    }
}
