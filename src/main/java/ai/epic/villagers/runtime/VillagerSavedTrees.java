package ai.epic.villagers.runtime;

import ai.epic.core.api.ApiResult;
import ai.epic.core.api.world.GroundColumn;
import ai.epic.core.api.world.GroundColumnFact;
import ai.epic.core.api.world.GroundRead;
import ai.epic.core.api.world.GroundReadId;
import ai.epic.core.api.world.GroundReadRequest;
import ai.epic.core.api.world.GroundReadState;
import ai.epic.core.api.world.WorldSurveyService;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Keeps root-discovery hints around each village out to {@link #RADIUS_BLOCKS}, read through Core's
 * ground read (API 2.100's trunk: live in loaded chunks, from the region file otherwise, nothing
 * loaded), so foresters find wood where no player has loaded the land (live 2026-10-27, every
 * village's loaded-chunk survey found no tree at all while its saved woods held dozens).
 *
 * <p>Every column from {@link #INNER_RADIUS_BLOCKS} to {@link #RADIUS_BLOCKS} of a village's center,
 * plus a one-column margin for the neighbour checks, is read in requests of at most
 * {@link GroundReadRequest#MAXIMUM_COLUMNS}, one read at a time across villages, and the facts are
 * kept as hints by {@link VillagerTreeColumns}. A village's woods are read again {@link #REFRESH_TICKS}
 * after its last read. The normal host uses {@link #admit} to publish a completed original at
 * its usual policy phase. One later server-thread callback per ten ticks reads or submits a
 * bounded native page; ring overlaps replace the original column. Rest, park, world replacement
 * and host shutdown prevent stale adoption. A refused or failed read is tried again after {@link #RETRY_TICKS}. Each
 * village with no hints, or whose forester has an unmet mature wood bill, is read on out to {@link #WIDE_RADIUS_BLOCKS} (Minds,
 * 2026-11-12: a desert village more than 600 blocks from every other, which no trader reaches, knew none within
 * 96); one with none there either says so and waits for wood a player brings. {@link #reach} is how far a village's
 * last read went. Each
 * finished read is logged with its tree count and kept in {@link VillagerStumpStore#savedTrees}, from which a start
 * takes each village's trees until its woods are read again (live 2026-11-12: fifty-six reads in a row after every
 * start left villages with no known tree for minutes, on a day of restarts often for good); {@link #read} says
 * whether a village has trees from a read or the store. {@link #trees} is what the last finished read found;
 * {@code VillagerForestWorkCoordinator} expands each hint through public block-evidence pages; Core independently certifies the
 * complete native root graph and actual physical admission before any cut. Server-thread only.</p>
 */
public final class VillagerSavedTrees {
    /** 96 blocks: a village whose 64-block woods were thinned out kept its forester idle (live 2026-10-28). */
    static final int RADIUS_BLOCKS = 96;
    /** How far the woods of a village with no tree within {@link #RADIUS_BLOCKS} are read: about 89,000 columns more. */
    static final int WIDE_RADIUS_BLOCKS = 192;
    static final int INNER_RADIUS_BLOCKS = 12;
    /** One Minecraft day between reads of a village's woods. */
    static final long REFRESH_TICKS = 24_000L;
    static final long RETRY_TICKS = 1_200L;

    private final WorldSurveyService survey;
    private final Logger logger;
    private final Map<String, List<VillagerTree>> trees = new HashMap<>();
    private final Map<String,List<GroundColumnFact>> facts=new HashMap<>();
    List<GroundColumnFact> facts(String village){return this.facts.getOrDefault(village,List.of());}
    private final Map<String, Long> nextReadTick = new HashMap<>();
    private final java.util.Set<String> widerRequested = new java.util.HashSet<>();
    private final Map<String, Integer> reach = new HashMap<>();
    private final VillagerStumpStore store;
    private Reading reading;
    private Reading ready;
    private Runnable cancel;
    private long generation;
    private long lastStep = Long.MIN_VALUE;
    static final long PHASE_OFFSET = VillagerRuntimeHost.PERIOD_TICKS - 2;
    private Predicate<World> worldCurrent = world -> true;

    /**
     * Creates the owner.
     *
     * @param survey Core's world survey, for ground reads
     * @param logger plugin logger
     */
    public VillagerSavedTrees(final WorldSurveyService survey, final Logger logger) {
        this(survey, logger, VillagerStumpStore.none());
    }

    /**
     * Creates the owner over a store of the last reads.
     *
     * @param survey Core's world survey, for ground reads
     * @param logger plugin logger
     * @param store keeps each village's last woods read
     */
    public VillagerSavedTrees(final WorldSurveyService survey, final Logger logger, final VillagerStumpStore store) {
        this.survey = Objects.requireNonNull(survey, "survey");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.store = Objects.requireNonNull(store, "store");
        try {
            this.trees.putAll(store.load());
        } catch (java.io.IOException failure) {
            logger.warning("Villages' woods reads not kept (" + failure.getMessage() + "); they are read again.");
        }
    }

    /**
     * @param villageKey village cluster key
     * @return whether the village's woods are known, from a finished read or the store
     */
    public boolean read(final String villageKey) {
        return this.trees.containsKey(villageKey);
    }

    /** Queues one bounded wider read for a wood bill with no currently selectable matching tree. */
    void requestWiderWoods(String village) {
        if (this.reach(village) < WIDE_RADIUS_BLOCKS && this.widerRequested.add(village)) {
            this.nextReadTick.remove(village);
        }
    }

    /**
     * Advances the running read, or starts reading the village whose woods are due.
     *
     * @param currentTick server tick
     * @param capture the latest capture
     */
    public void tick(final long currentTick, final VillagerResidentCapture capture) {
        if (!capture.complete()) return;
        var villages = capture.villages();
        step(currentTick, villages);
        adopt(currentTick, villages);
    }

    /** Validates the server's current world at both observation and publication. */
    void worldCurrent(Predicate<World> current) {
        this.worldCurrent = Objects.requireNonNull(current);
    }

    /**
     * At the ordinary host's original discovery point, publish a formerly completed original if
     * its village still matches. Schedule one later server-thread discovery step for this interval.
     * A delayed callback may not catch up or run at the next host tick.
     */
    void admit(long hostTick, VillagerResidentCapture capture, LongSupplier clock, BooleanSupplier allowed,
               VillagerSurveySchedule.Later later) {
        suspend();
        if (!capture.complete() || !allowed.getAsBoolean()) return;
        var villages = capture.villages();
        adopt(hostTick, villages);
        if (villages.isEmpty()) {
            discardObsolete(villages);
            return;
        }
        long due = Math.max(hostTick + PHASE_OFFSET, this.lastStep + VillagerRuntimeHost.PERIOD_TICKS);
        if (due >= hostTick + VillagerRuntimeHost.PERIOD_TICKS) return;
        long admitted = this.generation;
        this.cancel = later.schedule(due - hostTick, () -> runScheduled(admitted, hostTick, due, villages, clock, allowed));
    }

    private void runScheduled(long admitted, long hostTick, long due, Map<String,VillagerResidentCapture.Village> villages,
                              LongSupplier clock, BooleanSupplier allowed) {
        if (admitted != this.generation) return;
        this.cancel = null;
        this.generation++;
        long tick = clock.getAsLong();
        if (tick < due || tick >= hostTick + VillagerRuntimeHost.PERIOD_TICKS || !allowed.getAsBoolean()) return;
        this.lastStep = tick;
        var event = new SavedWoodsPhase();
        if (event.isEnabled()) event.begin();
        try {
            var observed = step(tick, villages);
            if (event.isEnabled()) {
                event.hostTick = hostTick;
                event.serverTick = tick;
                event.village = observed.village();
                event.stage = observed.stage();
                event.columns = observed.columns();
                event.commit();
            }
        } catch (RuntimeException failure) {
            this.logger.log(java.util.logging.Level.WARNING, "Saved woods survey step failed; its original is abandoned.", failure);
            this.reading = null;
        }
    }

    /** Reject stale callbacks even if Paper had already queued them when the owner was suspended. */
    void suspend() {
        this.generation++;
        if (this.cancel != null) {
            this.cancel.run();
            this.cancel = null;
        }
    }

    /** Describes actual observation work in an explicitly enabled native recording. */
    @jdk.jfr.Name("ai.epic.villagers.SavedWoodsPhase")
    @jdk.jfr.Label("Villager saved woods survey phase")
    @jdk.jfr.Enabled(false)
    @jdk.jfr.StackTrace(false)
    static final class SavedWoodsPhase extends jdk.jfr.Event {
        public long hostTick, serverTick;
        public String village, stage;
        public int columns;
    }

    /** A page's factual stage and number of original Core columns consumed in this step. */
    private record Step(String village, String stage, int columns) {}

    private Step step(long tick, Map<String,VillagerResidentCapture.Village> villages) {
        discardObsolete(villages);
        if (this.reading != null) return advance();
        for (var village : villages.values()) {
            if (tick < this.nextReadTick.getOrDefault(village.key(), Long.MIN_VALUE) || !this.worldCurrent.test(village.world())) continue;
            this.nextReadTick.put(village.key(), tick + RETRY_TICKS);
            this.reading = new Reading(village);
            submit(this.reading.ring.next());
            return new Step(village.key(), this.reading == null ? "refused" : "submitted", 0);
        }
        return new Step("", "idle", 0);
    }

    private void discardObsolete(Map<String,VillagerResidentCapture.Village> villages) {
        if (this.reading != null && !current(this.reading, villages)) {
            this.nextReadTick.remove(this.reading.key);
            this.reading = null;
        }
    }

    private boolean current(Reading source, Map<String,VillagerResidentCapture.Village> villages) {
        var village = villages.get(source.key);
        return village != null && village.world() == source.world && this.worldCurrent.test(village.world())
            && Double.compare(source.centerX, village.center().getX()) == 0
            && Double.compare(source.centerZ, village.center().getZ()) == 0;
    }

    private void adopt(long tick, Map<String,VillagerResidentCapture.Village> villages) {
        var source = this.ready;
        if (source == null) return;
        this.ready = null;
        if (!current(source, villages)) {
            this.nextReadTick.remove(source.key);
            return;
        }
        var event = new SavedWoodsPhase();
        if (event.isEnabled()) event.begin();
        int reached = source.wide ? WIDE_RADIUS_BLOCKS : RADIUS_BLOCKS;
        var found = source.work.trees();
        this.reach.put(source.key, reached);
        this.trees.put(source.key, found);
        this.facts.put(source.key, source.work.facts());
        try {
            this.store.save(source.key, found);
        } catch (java.io.IOException failure) {
            this.logger.warning("Village " + source.key + "'s woods read could not be kept: " + failure.getMessage() + ".");
        }
        if (source.wide) this.widerRequested.remove(source.key);
        this.nextReadTick.put(source.key, this.widerRequested.contains(source.key) ? tick : tick + REFRESH_TICKS);
        if (event.isEnabled()) {
            event.serverTick = tick;
            event.hostTick = tick;
            event.village = source.key;
            event.stage = "adopted";
            event.columns = 0;
            event.commit();
        }
        this.logger.info("Village " + source.key + " woods read: " + found.size() + " fellable trees within " + reached + " blocks."
            + (found.isEmpty() ? " It has no wood of its own and waits for wood a player brings." : ""));
    }

    /**
     * Reports a village's trees from its last finished read.
     *
     * @param villageKey village cluster key
     * @return trees nearest the center first, empty before the first read finishes
     */
    public List<VillagerTree> trees(final String villageKey) {
        return this.trees.getOrDefault(villageKey, List.of());
    }

    /**
     * @param villageKey village cluster key
     * @return how far from the center the village's last finished read went, in blocks: {@link #RADIUS_BLOCKS}, or
     *     {@link #WIDE_RADIUS_BLOCKS} when it found no tree nearer; {@link #RADIUS_BLOCKS} before a read finishes
     */
    public int reach(final String villageKey) {
        return this.reach.getOrDefault(villageKey, RADIUS_BLOCKS);
    }

    /** Forgets the running read and when each village is due; the trees last read stay known. */
    public void stop() {
        // The trees stay known: a park and its return read them again, and until then the last read serves.
        suspend();
        this.nextReadTick.clear();
        this.widerRequested.clear();
        this.ready = null;
        this.reading = null;
    }

    /** Every column a village's woods are judged from: the ring and a one-column margin on each side. */
    static List<GroundColumn> ring(final int centerX, final int centerZ) {
        return ring(centerX, centerZ, INNER_RADIUS_BLOCKS, RADIUS_BLOCKS);
    }

    /** Every column from one radius to another of a center, with a one-column margin on each side. */
    static List<GroundColumn> ring(final int centerX, final int centerZ, final int from, final int to) {
        final List<GroundColumn> columns = new ArrayList<>();
        final int outer = (to + 1) * (to + 1);
        final int inner = (from - 1) * (from - 1);
        for (int dx = -to - 1; dx <= to + 1; dx++) {
            for (int dz = -to - 1; dz <= to + 1; dz++) {
                final int distance = dx * dx + dz * dz;
                if (distance <= outer && distance >= inner) {
                    columns.add(new GroundColumn(centerX + dx, centerZ + dz));
                }
            }
        }
        return columns;
    }

    private void submit(List<GroundColumn> batch) {
        var current = this.reading;
        var request = new GroundReadRequest(VillagerOwnership.PLUGIN_KEY, current.world.getUID(), batch);
        var submitted = this.survey.readGround(request);
        if (submitted.value().isEmpty()) {
            this.logger.info("Village " + current.key + " woods read refused: " + submitted.code() + "; retrying later.");
            this.reading = null;
            return;
        }
        current.pending = submitted.value().orElseThrow();
        current.batch = request.columns();
    }

    private Step advance() {
        var current = this.reading;
        if (current.finishing) return finish(current, 0);
        ApiResult<GroundRead> read = this.survey.groundRead(current.pending);
        if (read.value().isEmpty() || read.value().orElseThrow().state() == GroundReadState.FAILED) {
            this.logger.info("Village " + current.key + " woods read ended without a result: "
                + read.value().map(GroundRead::detail).orElse(read.code()) + "; retrying later.");
            this.reading = null;
            return new Step(current.key, "failed", 0);
        }
        var answer = read.value().orElseThrow();
        if (answer.state() == GroundReadState.READING) return new Step(current.key, "pending", 0);
        var columns = answer.columns();
        boolean original = current.pending.equals(answer.id()) && current.batch.size() == columns.size();
        for (int i = 0; original && i < columns.size(); i++) {
            var expected = current.batch.get(i);
            var fact = columns.get(i);
            original = expected.x() == fact.x() && expected.z() == fact.z();
            if (original) current.work.add(fact);
        }
        if (!original) {
            this.logger.warning("Village " + current.key + " woods read returned mismatched original columns.");
            this.reading = null;
            return new Step(current.key, "mismatch", 0);
        }
        var next = current.ring.next();
        if (next.isEmpty() && !current.wide && (!current.work.hasTrees() || this.widerRequested.contains(current.key))) {
            current.wide = true;
            current.ring = new VillagerWoodsSurveyWork.Ring((int)Math.floor(current.centerX), (int)Math.floor(current.centerZ),
                RADIUS_BLOCKS, WIDE_RADIUS_BLOCKS);
            this.logger.info("Village " + current.key + " woods read: "
                + (this.widerRequested.contains(current.key) ? "wood bill needs eligible roots beyond " : "no tree hints within ")
                + RADIUS_BLOCKS + " blocks; reading out to " + WIDE_RADIUS_BLOCKS + ".");
            next = current.ring.next();
        }
        if (next.isEmpty()) {
            current.finishing = true;
            return finish(current, columns.size());
        }
        submit(next);
        return new Step(current.key, this.reading == null ? "refused" : "page", columns.size());
    }

    private Step finish(Reading current, int columns) {
        if (!current.work.finishPage()) return new Step(current.key, "finishing", columns);
        this.ready = current;
        this.reading = null;
        return new Step(current.key, "ready", columns);
    }

    /** Owns the original village, bounded ring iterator, native request and stage-private accumulated evidence. */
    private static final class Reading {
        final String key;
        final World world;
        final double centerX, centerZ;
        final VillagerWoodsSurveyWork work;
        VillagerWoodsSurveyWork.Ring ring;
        GroundReadId pending;
        List<GroundColumn> batch;
        boolean wide, finishing;

        Reading(VillagerResidentCapture.Village village) {
            this.key = village.key();
            this.world = village.world();
            this.centerX = village.center().getX();
            this.centerZ = village.center().getZ();
            this.work = new VillagerWoodsSurveyWork(world.getUID(), centerX, centerZ);
            this.ring = new VillagerWoodsSurveyWork.Ring((int)Math.floor(centerX), (int)Math.floor(centerZ),
                INNER_RADIUS_BLOCKS, RADIUS_BLOCKS);
        }
    }
}
