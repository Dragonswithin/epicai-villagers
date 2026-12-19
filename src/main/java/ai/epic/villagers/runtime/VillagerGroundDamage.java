package ai.epic.villagers.runtime;

import ai.epic.villagers.plan.VillagerGroundBlocks;
import ai.epic.core.api.inventory.ItemKey;
import ai.epic.villagers.plan.VillagerGroundDamageStore;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Owns the server-thread journal of positively witnessed explosion (any destructive one) and Enderman terrain removals
 * in a village's defended area. The Paper event owner supplies the original blocks and exact
 * cause. Existing plans handle their own cells, and known excavation sites are excluded.
 * {@link VillagerRepairs} reads the journal and reports settlement; village disappearance can
 * retire outstanding work. The historic mixed explosion/pit table grants no repair authority.
 *
 * <p>Genuine player edits take permanent precedence in world block coordinates across village
 * keys. {@link VillagerGroundDamageStore} persists the edit and revokes any outstanding claim
 * atomically. The corresponding typed row also holds the tick of the cell's last confirmed failed native approach or
 * refused placement and how many it has had in a row: the cell waits {@link VillagerRepairs#SKIP_TICKS} after the first
 * and twice as long after each further one, at most {@link #MAX_APPROACH_WAIT_TICKS} ({@link #approachWaitTicks}), by
 * the world's game clock, across a stop. The count ends with the row, when the cell is mended, filled or edited.
 * Each admitted removal retains its own runtime identity. Startup restores player edits before repair rows. If the veto table cannot be
 * read, no terrain is eligible. The store may be omitted for an explicitly in-memory fixture.</p>
 *
 * <p>Only the village's own ground is kept: a removal more than {@link #MAX_DEPTH_BELOW_HOMES} blocks below its
 * lowest home ({@link #villageGround}) is not, and {@link #retireDeep} withdraws such cells kept before this rule. Live
 * 2026-11-23 on the test server: a creeper blew 48 blocks out of a natural ravine wall 23 blocks below Stonefield's homes,
 * inside its defended area's 24-block height; builders sent to mend it were left on the ravine's ledges with no way
 * up, among them the crafter whose pickaxe the miner waited on.</p>
 */
public final class VillagerGroundDamage {
    /** How far below a village's lowest home blasted ground is still the village's to mend, in blocks. */
    static final int MAX_DEPTH_BELOW_HOMES = 8;
    /** Ticks a village may be missing from complete captures before its cells are dropped. */
    static final long ABSENT_TICKS = 72_000L;
    /**
     * The longest a cell waits after failures in a row, in world game ticks: four game days. Live 2026-11-29 on
     * the test server: Firholt's lowest cell 607,59,-1134 was refused {@code no_interaction_standpoint} nine times in two hours
     * and Stonefield's 796,64,597 failed its approach six times, each tried again as soon as the same
     * 6,000-tick wait ran out, ahead of every other cell of its village.
     */
    static final long MAX_APPROACH_WAIT_TICKS = 96_000L;

    /**
     * How long a cell waits after its latest failure.
     *
     * @param failures how many approaches or placements of the cell failed in a row, the latest included
     * @return {@link VillagerRepairs#SKIP_TICKS} for the first, doubled for each further one, at most
     *     {@link #MAX_APPROACH_WAIT_TICKS}
     */
    static long approachWaitTicks(final int failures) {
        return Math.min(MAX_APPROACH_WAIT_TICKS, VillagerRepairs.SKIP_TICKS << Math.min(Math.max(failures, 1) - 1, 16));
    }

    /** Whether a village's plan records a block in a cell, so the plan's repair has it. */
    @FunctionalInterface
    public interface Planned {
        /** @return true when a tracked piece of the village's plan records a block there */
        boolean records(String villageKey, int x, int y, int z);
    }

    /**
     * One block an explosion removes.
     *
     * @param x block x
     * @param y block y
     * @param z block z
     * @param blockData the block data standing there before the blast
     */
    public record Removed(int x, int y, int z, String blockData) {
    }

    private final VillagerGroundDamageStore store;
    private final Set<VillagerGroundDamageStore.Position> playerEdits = new HashSet<>();
    private final Set<VillagerGroundDamageStore.Position> uncommittedEdits = new HashSet<>();
    private boolean protectionReadable = true;
    private final Planned planned;
    private Planned ignored = (village, x, y, z) -> false;
    private final Logger logger;
    private final Map<String, Map<String, VillagerGroundDamageStore.Cell>> cells = new LinkedHashMap<>();
    /**
     * Identity of a particular admitted removal, the world game tick of its last failed approach or refused placement,
     * how many it has had in a row, and whether the wait after the last is over. A wait that is over stays, so the next
     * failure of the same claim counts on from it.
     */
    private record ApproachWait(VillagerGroundDamageStore.Cell claim, long failedAt, int failures, boolean over) { }
    private final Map<String, Map<String, ApproachWait>> approachWaits = new HashMap<>();
    private final Map<String, Journal> surveyOrders = new HashMap<>();
    private java.util.function.Predicate<String> smelts = village -> true;
    private java.util.function.Function<String, Optional<String>> filler;
    /** Read-only flexible filler policy for one village between mutations on the server thread. */
    interface Fill {
        Optional<String> chest();
        Optional<String> carried(Map<ItemKey,Integer> items);
        default Optional<String> chosen(Map<ItemKey,Integer> items) {
            return items.isEmpty() ? chest() : carried(items).or(this::chest);
        }
        int spare(ItemKey item);
        default boolean permits(ItemKey item,int amount) {
            return amount > 0 && carried(Map.of(item,amount)).filter(item.value()::equals).isPresent();
        }
    }
    private java.util.function.Function<String,Fill> fillSource;
    /** Surveyed pit holes size loads but only the bottom layer enters the placement journal. */
    final VillagerGroundRepairLoads loads = new VillagerGroundRepairLoads();
    private java.util.function.BiFunction<String, Map<ItemKey, Integer>, Optional<String>> carriedFiller;
    private java.util.function.ToIntBiFunction<String, ItemKey> spareFill;
    /** Per village since this start: cells builders mended, and cells found filled again. */
    private final Map<String, int[]> settledCounts = new java.util.HashMap<>();
    private final Map<String, Long> absentSince = new HashMap<>();

    /**
     * Creates the record and reads what is kept.
     *
     * @param store the database table, or null to keep cells in memory only
     * @param planned whether a village's plan already records a cell
     * @param logger plugin logger
     */
    public VillagerGroundDamage(final VillagerGroundDamageStore store, final Planned planned, final Logger logger) {
        this.store = store;
        this.planned = Objects.requireNonNull(planned, "planned");
        this.logger = Objects.requireNonNull(logger, "logger");
        if (store != null) {
            try {
                this.playerEdits.addAll(store.playerEdits());
            } catch (IOException failure) {
                this.protectionReadable = false;
                this.logger.warning("Player ground edits could not be restored; blocking terrain repairs ("
                    + failure.getMessage() + ").");
                return;
            }
            try {
                store.load().forEach((village, originals) -> originals.forEach(cell -> remember(village, cell)));
            } catch (IOException failure) {
                logger.warning("Ground damage not read (" + failure.getMessage() + "); earlier craters are not mended.");
            }
        }
    }

    /**
     * Names cells an explosion's record leaves out though no plan records them: a village's dirt pits
     * ({@code VillagerDirtPit#contains}), including a spent pit.
     *
     * @param ignored whether a village leaves a cell as it is
     */
    public void ignoring(final Planned ignored) {
        this.ignored = Objects.requireNonNull(ignored, "ignored");
    }

    /**
     * Keeps what one witnessed destructive creeper explosion removed inside a village.
     *
     * @param villages the villages now observed
     * @param worldId the explosion's world
     * @param removed the blocks it removes
     * @return how many cells were newly kept
     */
    public int exploded(
        final Collection<VillagerResidentCapture.Village> villages, final UUID worldId, final List<Removed> removed
    ) {
        return mobRemoved(villages, worldId, removed, VillagerGroundDamageStore.Cause.CREEPER);
    }

    /**
     * Registers only the blocks a witnessed destructive explosion or an Enderman pickup
     * removed. Callers must supply the original block data from the native event.
     * @param villages currently known villages
     * @param worldId world containing the removal
     * @param removed original blocks from the event
     * @param cause the exact admitted native cause
     * @return number of newly registered physical cells
     */
    public int mobRemoved(final Collection<VillagerResidentCapture.Village> villages, final UUID worldId,
            final List<Removed> removed, final VillagerGroundDamageStore.Cause cause) {
        Objects.requireNonNull(cause, "cause");
        final Map<String, List<VillagerGroundDamageStore.Cell>> added = new LinkedHashMap<>();
        int unplaceable = 0;
        int deep = 0;
        for (Removed block : removed) {
            if (playerProtected(worldId, block.x(), block.y(), block.z())) {
                continue;
            }
            final VillagerResidentCapture.Village village = villages.stream()
                .filter(found -> found.world().getUID().equals(worldId)
                    && found.defendedArea().contains(block.x() + 0.5D, block.y(), block.z() + 0.5D))
                .findFirst().orElse(null);
            if (village != null && !villageGround(village, block.y())) {
                deep++;
                continue;
            }
            if (village == null || this.planned.records(village.key(), block.x(), block.y(), block.z())
                || this.ignored.records(village.key(), block.x(), block.y(), block.z())) {
                continue;
            }
            if (VillagerGroundBlocks.mendAs(block.blockData()).isEmpty()) {
                unplaceable++;
                continue;
            }
            final VillagerGroundDamageStore.Cell cell = new VillagerGroundDamageStore.Cell(worldId, block.x(), block.y(), block.z(), block.blockData());
            if (!kept(village.key(), block.x(), block.y(), block.z())) {
                added.computeIfAbsent(village.key(), ignored -> new ArrayList<>()).add(cell);
            }
        }
        int kept = 0;
        for (var entry : added.entrySet()) {
            final String village = entry.getKey();
            final List<VillagerGroundDamageStore.Cell> accepted;
            try {
                accepted = this.store == null ? entry.getValue() : this.store.add(village, entry.getValue(), cause);
            } catch (IOException failure) {
                this.logger.warning("Could not register " + cause + " damage of village " + village
                    + "; skipping repair (" + failure.getMessage() + ").");
                continue;
            }
            if (accepted.isEmpty()) {
                continue;
            }
            int inserted = 0;
            for (var cell : accepted) {
                if (remember(village, cell)) {
                    inserted++;
                }
            }
            this.surveyOrders.remove(village);
            kept += inserted;
            this.logger.info("Village " + village + " registered " + inserted + " " + cause + " terrain removals.");
        }
        if (unplaceable > 0) {
            this.logger.info("A mob removed " + unplaceable + " blocks inside a village that no item places; they are not kept.");
        }
        if (deep > 0) {
            this.logger.info("A mob removed " + deep + " blocks more than " + MAX_DEPTH_BELOW_HOMES
                + " below a village's lowest home; that is not its ground to mend, so they are not kept.");
        }
        return kept;
    }

    private boolean remember(final String village, final VillagerGroundDamageStore.Cell original) {
        final var material = VillagerGroundBlocks.mendAs(original.blockData());
        if (material.isEmpty()) {
            return false;
        }
        final var repair = new VillagerGroundDamageStore.Cell(original.worldId(), original.x(), original.y(),
            original.z(), material.orElseThrow());
        final String at = index(repair.x(), repair.y(), repair.z());
        if (this.cells.computeIfAbsent(village, ignored -> new LinkedHashMap<>()).putIfAbsent(at, repair) != null) return false;
        if (original.approachFailedTick() >= 0) {
            this.approachWaits.computeIfAbsent(village, ignored -> new HashMap<>())
                .put(at, new ApproachWait(repair, original.approachFailedTick(), Math.max(1, original.approachFailures()), false));
        }
        return true;
    }

    /**
     * A pit survey or other untyped list carries no authorized native damage event.
     * @param villageKey source village
     * @param added observed cells
     * @return zero
     */
    public int keep(final String villageKey, final List<VillagerGroundDamageStore.Cell> added) {
        return 0;
    }

    /** Returns the villages with current positively witnessed, unrevoked ground repairs. */
    public Set<String> repairVillages() {
        return Set.copyOf(this.cells.keySet());
    }

    /** Tests whether an actual work record or a pending edit write concerns this physical block. */
    public boolean repairInterest(final UUID world, final int x, final int y, final int z) {
        final var at = new VillagerGroundDamageStore.Position(world, x, y, z);
        if (this.uncommittedEdits.contains(at)) {
            return true;
        }
        final String key = index(x, y, z);
        for (var village : this.cells.values()) {
            final var cell = village.get(key);
            if (cell != null && world.equals(cell.worldId())) {
                return true;
            }
        }
        return false;
    }

    /** Answers from this server-thread session; an unreadable veto table blocks every coordinate. */
    public boolean playerProtected(final UUID world, final int x, final int y, final int z) {
        return !this.protectionReadable || this.playerEdits.contains(new VillagerGroundDamageStore.Position(world, x, y, z));
    }

    /**
     * Revokes work after an observed player edit. A repeated edit retries a failed write; the
     * in-memory veto is immediate even then. The caller scopes edits to defended or repair cells.
     * @return whether the configured store recorded the veto (or the in-memory fixture accepted it)
     */
    public boolean playerEdited(final UUID world, final int x, final int y, final int z) {
        final var at = new VillagerGroundDamageStore.Position(world, x, y, z);
        if (!this.playerEdits.add(at) && !this.uncommittedEdits.contains(at)) {
            return true;
        }
        final String key = index(x, y, z);
        final var villages = this.cells.entrySet().iterator();
        while (villages.hasNext()) {
            final var village = villages.next();
            final var cell = village.getValue().get(key);
            if (cell != null && world.equals(cell.worldId())) {
                village.getValue().remove(key);
                this.forgetApproachWait(village.getKey(), key);
                this.surveyOrders.remove(village.getKey());
                if (village.getValue().isEmpty()) {
                    villages.remove();
                }
            }
        }
        if (this.store != null) {
            try {
                this.store.playerEdited(at);
            } catch (IOException failure) {
                this.uncommittedEdits.add(at);
                this.logger.warning("Player ground edit at " + at + " is protected only in memory; persistence failed ("
                    + failure.getMessage() + ").");
                return false;
            }
        }
        this.uncommittedEdits.remove(at);
        return true;
    }

    /**
     * @param villageKey village cluster key
     * @param x block x
     * @param y block y
     * @param z block z
     * @return whether the cell is still kept to be mended or filled
     */
    public boolean kept(final String villageKey, final int x, final int y, final int z) {
        return this.cells.getOrDefault(villageKey, Map.of()).containsKey(index(x, y, z));
    }

    /** Exact in-process identity of a surviving mob claim, distinct even when the same cell is damaged twice. */
    VillagerGroundDamageStore.Cell claim(String village, int x, int y, int z) {
        return this.cells.getOrDefault(village, Map.of()).get(index(x, y, z));
    }

    /**
     * Only a terminal failure or refusal belonging to the same original may start a new delay; each one in a row
     * makes the delay longer ({@link #approachWaitTicks}).
     *
     * @return true when the delay was started, false when the claim is no longer the cell's
     */
    boolean approachFailed(String village, VillagerGroundDamageStore.Cell original, long gameTick) {
        if (original == null || gameTick < 0 || claim(village, original.x(), original.y(), original.z()) != original) return false;
        final var waits = this.approachWaits.computeIfAbsent(village, ignored -> new HashMap<>());
        final String at = index(original.x(), original.y(), original.z());
        final ApproachWait before = waits.get(at);
        final int failures = before != null && before.claim() == original ? before.failures() + 1 : 1;
        waits.put(at, new ApproachWait(original, gameTick, failures, false));
        if (this.store != null) {
            try {
                this.store.approachFailed(village, original, gameTick, failures);
            } catch (IOException failure) {
                this.logger.warning("Ground approach wait for " + village + " at " + original.x() + "," + original.y() + ","
                    + original.z() + " could not be saved: " + failure.getMessage());
            }
        }
        return true;
    }

    private void forgetApproachWait(String village, String at) {
        final var waits = this.approachWaits.get(village);
        if (waits != null) {
            waits.remove(at);
            if (waits.isEmpty()) this.approachWaits.remove(village);
        }
    }

    /**
     * Ends only recorded waits against this world's monotonic game time before its next allocation. A wait that ends
     * keeps its count of failures.
     *
     * @return true when a wait ended now, so its village has a cell to offer again
     */
    boolean ageApproachWaits(VillagerResidentCapture.Village village) {
        final var waits = this.approachWaits.get(village.key());
        if (waits == null) return false;
        final long now = village.world().getGameTime();
        final var cells = this.cells.getOrDefault(village.key(), Map.of());
        boolean ready = false;
        final var entries = waits.entrySet().iterator();
        while (entries.hasNext()) {
            final var entry = entries.next();
            final var wait = entry.getValue();
            if (cells.get(entry.getKey()) != wait.claim()) {
                entries.remove();
            } else if (!wait.over() && (now < wait.failedAt() || now - wait.failedAt() >= approachWaitTicks(wait.failures()))) {
                entry.setValue(new ApproachWait(wait.claim(), wait.failedAt(), wait.failures(), true));
                ready = true;
            }
        }
        if (waits.isEmpty()) this.approachWaits.remove(village.key());
        return ready;
    }

    /** A stale failure for an earlier original at this coordinate never delays its replacement. */
    boolean approachDeferred(String village, int x, int y, int z) {
        final var waits = this.approachWaits.get(village);
        if (waits == null) return false;
        final String at = index(x, y, z);
        final var wait = waits.get(at);
        return wait != null && !wait.over() && wait.claim() == this.cells.getOrDefault(village, Map.of()).get(at);
    }

    /**
     * Takes back a cell kept with {@link #keep} that is not to be filled yet, counting it neither mended nor filled.
     *
     * @param villageKey village cluster key
     * @param x block x
     * @param y block y
     * @param z block z
     */
    public void withdraw(final String villageKey, final int x, final int y, final int z) {
        final Map<String, VillagerGroundDamageStore.Cell> kept = this.cells.get(villageKey);
        if (kept == null || kept.remove(index(x, y, z)) == null) {
            return;
        }
        this.forgetApproachWait(villageKey, index(x, y, z));
        this.surveyOrders.remove(villageKey);
        if (kept.isEmpty()) {
            this.cells.remove(villageKey);
        }
        if (this.store != null) {
            try {
                this.store.remove(villageKey, x, y, z);
            } catch (IOException failure) {
                this.logger.warning("A cell of village " + villageKey + " taken back from its fill list is still recorded (" + failure.getMessage() + ").");
            }
        }
    }

    /**
     * Tells what each village fills a {@link VillagerGroundBlocks#FILL} cell with now.
     *
     * @param filler a village key to the block data of a plain block it has to spare, empty when it has none
     */
    public void filler(final java.util.function.Function<String, Optional<String>> filler) {
        this.filler = Objects.requireNonNull(filler, "filler");
    }

    /** Supplies the actual spare chest quantity and identifies lower-layer fill already carried by a free builder. */
    void fillSupply(final java.util.function.ToIntBiFunction<String, ItemKey> spare,
                    final java.util.function.BiFunction<String, Map<ItemKey, Integer>, Optional<String>> carried) {
        this.spareFill = Objects.requireNonNull(spare);
        this.carriedFiller = Objects.requireNonNull(carried);
    }

    /** Supplies each new decision's own view of complete village chest contents and ordinary storage limits. */
    void fillSource(java.util.function.Function<String,Fill> source) { fillSource = Objects.requireNonNull(source); }

    Fill fillFor(String village) {
        var source = fillSource == null ? null : fillSource.apply(village);
        if (source != null && filler == null && spareFill == null) return source;
        return new Fill() {
            public Optional<String> chest() {
                if (filler != null) return filler.apply(village);
                return source == null ? Optional.empty() : source.chest();
            }
            public Optional<String> carried(Map<ItemKey,Integer> items) {
                if (carriedFiller != null) return carriedFiller.apply(village,items);
                return source == null ? Optional.empty() : source.carried(items);
            }
            public int spare(ItemKey item) {
                if (spareFill != null) return spareFill.applyAsInt(village,item);
                return source == null ? Integer.MAX_VALUE : source.spare(item);
            }
        };
    }

    boolean flexible(final String village, final int x, final int y, final int z) {
        final var cell = this.cells.getOrDefault(village, Map.of()).get(index(x, y, z));
        return cell != null && VillagerGroundBlocks.FILL.equals(cell.blockData());
    }

    boolean needsFill(final String village) {
        return journal(village).needsFill();
    }

    /** One immutable row sequence; its flexible-cell predicate is computed lazily on the server thread. */
    static final class Journal {
        private static final Journal EMPTY = new Journal(List.of());
        private final List<VillagerGroundDamageStore.Cell> rows;
        private Boolean needsFill;

        private Journal(Collection<VillagerGroundDamageStore.Cell> source) {
            this.rows = List.copyOf(source);
        }

        List<VillagerGroundDamageStore.Cell> rows() {
            return rows;
        }

        boolean needsFill() {
            if (needsFill == null) {
                needsFill = rows.stream().anyMatch(cell -> VillagerGroundBlocks.FILL.equals(cell.blockData()));
            }
            return needsFill;
        }
    }

    Journal journal(String village) {
        final var kept = this.cells.get(village);
        return kept == null || kept.isEmpty() ? Journal.EMPTY
            : this.surveyOrders.computeIfAbsent(village, ignored -> new Journal(kept.values()));
    }

    /** Tests the raw revision without copying its replacement on the host tick. */
    boolean current(String village, Journal journal) {
        return this.surveyOrders.get(village) == journal;
    }

    /**
     * Returns the raw journal rows in insertion order for indexed terrain checks. A running survey
     * keeps its original indices even if it settles a cell. Material selection uses {@link #cells}.
     */
    List<VillagerGroundDamageStore.Cell> surveyOrder(final String village) {
        return journal(village).rows();
    }

    /**
     * Lists a village's cells to mend.
     *
     * @param villageKey village cluster key
     * @return each cell with the block data a mend places, in the order kept; a cell any spare block
     *     may fill names that block, or {@link VillagerGroundBlocks#FILL} while the village has none
     */
    public List<VillagerGroundDamageStore.Cell> cells(final String villageKey) {
        return this.cells(villageKey, Map.of());
    }

    List<VillagerGroundDamageStore.Cell> cells(final String villageKey, final Map<ItemKey, Integer> carried) {
        return cells(villageKey,carried,fillFor(villageKey));
    }

    List<VillagerGroundDamageStore.Cell> cells(String villageKey, Map<ItemKey,Integer> carried, Fill source) {
        final boolean smelts = this.smelts.test(villageKey);
        final Collection<VillagerGroundDamageStore.Cell> all = this.cells.getOrDefault(villageKey, Map.of()).values();
        final Optional<String> fill = all.stream().anyMatch(cell -> VillagerGroundBlocks.FILL.equals(cell.blockData()))
            ? source.chosen(carried) : Optional.empty();
        return resolve(all, smelts, fill);
    }

    /** Uses the selected fill and smelter policy only, with no inventory, terrain or pit reads. */
    static List<VillagerGroundDamageStore.Cell> resolve(Collection<VillagerGroundDamageStore.Cell> rows,
            boolean smelts, Optional<String> fill) {
        return rows.stream()
            .map(cell -> VillagerGroundBlocks.FILL.equals(cell.blockData())
                ? fill.map(block -> new VillagerGroundDamageStore.Cell(cell.worldId(), cell.x(), cell.y(), cell.z(), block)).orElse(cell)
                : smelts ? cell : VillagerGroundBlocks.standIn(cell.blockData())
                    .map(standIn -> new VillagerGroundDamageStore.Cell(cell.worldId(), cell.x(), cell.y(), cell.z(), standIn)).orElse(cell))
            .toList();
    }

    /**
     * Tells which villages have somebody who smelts, so stone is asked of the smelter there and
     * cobblestone stands in elsewhere.
     *
     * @param smelts accepts a village key that has a smelter; every village until told
     */
    public void smelters(final java.util.function.Predicate<String> smelts) {
        this.smelts = Objects.requireNonNull(smelts, "smelts");
    }

    /**
     * @param villageKey village cluster key
     * @return whether the village has somebody who smelts, as last told
     */
    public boolean smelts(final String villageKey) {
        return this.smelts.test(villageKey);
    }

    /**
     * Counts a village's cells to mend.
     *
     * @param villageKey village cluster key
     * @return how many are kept
     */
    public int count(final String villageKey) {
        return this.cells.getOrDefault(villageKey, Map.of()).size();
    }

    /** @return the villages with a cell to mend */
    public Set<String> villages() {
        return Set.copyOf(this.cells.keySet());
    }

    /**
     * Drops a cell that is mended, or that something fills again. When it was the village's last,
     * one line says how the cells counted since this start went: mended by builders, or found
     * filled again (live 2026-11-11 on the test server: a crater's record emptied with eight cells mended and
     * the rest gone without a word).
     *
     * @param villageKey village cluster key
     * @param x block x
     * @param y block y
     * @param z block z
     * @param mended true when a builder placed the block, false when the cell was found holding one
     */
    public void settled(final String villageKey, final int x, final int y, final int z, final boolean mended) {
        settleIfKept(villageKey, x, y, z, mended);
    }

    /** Returns true only for the original journal row actually removed by this settlement. */
    boolean settleIfKept(final String villageKey, final int x, final int y, final int z, final boolean mended) {
        final Map<String, VillagerGroundDamageStore.Cell> kept = this.cells.get(villageKey);
        if (kept == null || kept.remove(index(x, y, z)) == null) {
            return false;
        }
        this.forgetApproachWait(villageKey, index(x, y, z));
        this.surveyOrders.remove(villageKey);
        this.loads.settled(villageKey, new VillagerGroundRepairLoads.Point(x, y, z));
        final int[] counts = this.settledCounts.computeIfAbsent(villageKey, ignored -> new int[2]);
        counts[mended ? 0 : 1]++;
        if (kept.isEmpty()) {
            this.cells.remove(villageKey);
            this.settledCounts.remove(villageKey);
            this.logger.info("Village " + villageKey + " has no ground left to mend: " + counts[0] + " cells mended by its builders, "
                + counts[1] + " found filled again, since Villagers started.");
        }
        if (this.store != null) {
            try {
                this.store.remove(villageKey, x, y, z);
            } catch (IOException failure) {
                this.logger.warning("Mended ground of village " + villageKey + " not recorded (" + failure.getMessage() + ").");
            }
        }
        return true;
    }

    /**
     * Notes the villages a complete capture shows, and drops the cells of one not shown for
     * {@link #ABSENT_TICKS}: it has no residents left.
     *
     * @param villageKeys the villages in a complete capture
     * @param currentTick server tick
     */
    public void seen(final Set<String> villageKeys, final long currentTick) {
        this.absentSince.keySet().removeIf(villageKeys::contains);
        for (String village : List.copyOf(this.cells.keySet())) {
            if (villageKeys.contains(village)) {
                continue;
            }
            final long since = this.absentSince.computeIfAbsent(village, ignored -> currentTick);
            if (currentTick - since < ABSENT_TICKS) {
                continue;
            }
            final int dropped = this.cells.remove(village).size();
            this.approachWaits.remove(village);
            this.surveyOrders.remove(village);
            this.loads.forget(village);
            this.absentSince.remove(village);
            this.logger.info("Village " + village + " has no residents left; its " + dropped + " ground cells to mend are dropped.");
            if (this.store != null) {
                try {
                    this.store.forget(village);
                } catch (IOException failure) {
                    this.logger.warning("Ground damage of village " + village + " not dropped (" + failure.getMessage() + ").");
                }
            }
        }
    }

    /**
     * Whether a height is the village's own ground: no more than {@link #MAX_DEPTH_BELOW_HOMES} below its lowest home
     * (its centre's height when it has none).
     *
     * @param village the village
     * @param y block y
     * @return true for ground the village mends
     */
    static boolean villageGround(final VillagerResidentCapture.Village village, final int y) {
        final int lowest = village.homesteads().stream().mapToInt(home -> home.bedY())
            .min().orElse(village.center().getBlockY());
        return y >= lowest - MAX_DEPTH_BELOW_HOMES;
    }

    /**
     * Withdraws every kept cell that lies deeper than its village's own ground ({@link #villageGround}), for cells
     * kept before that rule. Said once per village with the count.
     *
     * @param villages the villages of a complete capture
     * @return how many cells were withdrawn
     */
    public int retireDeep(final Collection<VillagerResidentCapture.Village> villages) {
        int withdrawn = 0;
        for (VillagerResidentCapture.Village village : villages) {
            final Map<String, VillagerGroundDamageStore.Cell> kept = this.cells.get(village.key());
            if (kept == null) {
                continue;
            }
            final List<VillagerGroundDamageStore.Cell> deep = kept.values().stream()
                .filter(cell -> !villageGround(village, cell.y())).toList();
            deep.forEach(cell -> this.withdraw(village.key(), cell.x(), cell.y(), cell.z()));
            if (!deep.isEmpty()) {
                this.logger.info("Village " + village.key() + " no longer mends " + deep.size() + " ground cells more than "
                    + MAX_DEPTH_BELOW_HOMES + " blocks below its lowest home: that is not its ground.");
            }
            withdrawn += deep.size();
        }
        return withdrawn;
    }

    private static String index(final int x, final int y, final int z) {
        return x + "," + y + "," + z;
    }
}
