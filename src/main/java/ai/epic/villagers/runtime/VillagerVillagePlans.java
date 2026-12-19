package ai.epic.villagers.runtime;

import ai.epic.villagers.plan.VillagerPlanBlocks;
import ai.epic.villagers.plan.VillagerPlanDamageStore;
import ai.epic.villagers.plan.VillagerPlanDoors;
import ai.epic.villagers.plan.VillagerVillagePlan;
import ai.epic.villagers.plan.VillagerVillagePlanStore;
import java.io.IOException;
import java.util.ArrayList;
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
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Records each village's plan once and keeps track of which of its pieces the village still keeps
 * up (record a village plan of only the buildings and paths, the lampposts, well,
 * bell and farm plots among them; a house a player moved into by breaking and replacing its bed is
 * no longer tracked, a building without a bed always is, and a building removed completely is no
 * longer tracked).
 *
 * <p>Recording: a captured village with no plan has its generated structure's pieces read
 * ({@link Structures}, from the chunk at its center), then each piece's blocks once all its chunks
 * are loaded ({@link Cells}, loaded chunks only), at most {@link #PIECES_PER_PASS} pieces every
 * {@link #RECORD_PERIOD_TICKS}, keeping what {@link VillagerPlanBlocks#recorded} keeps. A village
 * whose structure is not found is tried again after {@link #RETRY_TICKS}. A finished plan is saved
 * ({@link VillagerVillagePlanStore}) and logged.</p>
 *
 * <p>Tracking: a witnessed destructive blast (a creeper's or any other) or Enderman pickup requests an inspection of the pieces containing
 * the matching originals, and so does a recorded door a zombie breaks down ({@link #doorBroken}), both its
 * halves. Recording a plan or the passage of simulation time never requests one. In
 * loaded chunks: a piece whose recorded blocks are all gone is untracked as removed; a house (a
 * piece with a recorded bed) is untracked once a player sleeps in its bed ({@link BedClaims}), or
 * its bed was replaced, a different bed standing where it was or a bed standing elsewhere in the
 * house while its own is gone; a bed only marked occupied is the same bed, and a house untracked for
 * a replaced bed is tracked again once its own bed stands. A bed only broken keeps the house tracked,
 * for repair. What the inspected pieces miss, each cell once even where two pieces recorded it, is kept
 * for {@link #summary} as an observation. Only a matching tracked cell actually removed by that mob
 * can be offered for repair.
 * Its server-thread authority ends on a player edit, observed replacement or successful repair. Each such
 * claim is kept through {@link VillagerPlanDamageJournal} until then ("All the village built":
 * "Keep house, door and path damage across restarts"): a start takes back the kept claims of each plan's own world,
 * and a start or {@link #stop} offers none for repair before a fresh inspection has found its cell still recorded
 * and still empty. Without a damage store, as in a fixture, claims live in memory only.
 * The historical plan on disk never grants permission to undo later building. A fault while recording or checking is
 * logged and pauses both for {@link #RETRY_TICKS}, so it never stops the host's pass. Server-thread
 * only.</p>
 */
public final class VillagerVillagePlans {
    static final long RECORD_PERIOD_TICKS = 40L;
    static final int PIECES_PER_PASS = 2;
    static final long RETRY_TICKS = 1_200L;
    // Legacy repair-attempt backoff. Plan inspections themselves have no periodic clock.
    static final long CHECK_PERIOD_TICKS = 600L;

    /** Reads a village's generated pieces, replaceable in tests. */
    @FunctionalInterface
    public interface Structures {
        /**
         * Reads the pieces of the village structure at a point.
         *
         * @return each piece's box as {@code minX, minY, minZ, maxX, maxY, maxZ}, inclusive; empty
         *     when the point's chunk is not loaded or no village structure is there
         */
        List<int[]> pieces(World world, int x, int z);
    }

    /** Reads blocks in loaded chunks, replaceable in tests. */
    public interface Cells {
        /** @return the block's data string, empty when its chunk is not loaded */
        Optional<String> blockData(World world, int x, int y, int z);

        /** @return whether every chunk the box touches is loaded */
        boolean loaded(World world, int minX, int minZ, int maxX, int maxZ);
    }

    /** Whether a bed is a player's respawn point, replaceable in tests. */
    @FunctionalInterface
    public interface BedClaims {
        boolean claimed(World world, int x, int y, int z);
    }

    /**
     * What is known from the most recent inspection of mob-affected pieces.
     *
     * @param pieces pieces recorded
     * @param tracked pieces still kept up
     * @param houses inspected, tracked pieces with a bed
     * @param missing recorded blocks gone from the inspected pieces
     * @param repairableNow of those, ones a plain placement puts back
     */
    public record Status(int pieces, int tracked, int houses, int missing, int repairableNow) {
    }

    /**
     * One block a tracked piece misses.
     *
     * @param x block x
     * @param y block y
     * @param z block z
     * @param blockData what the plan holds there
     */
    public record Missing(int x, int y, int z, String blockData) {
    }

    /** @return the production reader of a village structure's pieces, from Paper's generated structures */
    public static Structures paperStructures() {
        final List<org.bukkit.generator.structure.Structure> villages = List.of(
            org.bukkit.generator.structure.Structure.VILLAGE_DESERT, org.bukkit.generator.structure.Structure.VILLAGE_PLAINS,
            org.bukkit.generator.structure.Structure.VILLAGE_SAVANNA, org.bukkit.generator.structure.Structure.VILLAGE_SNOWY,
            org.bukkit.generator.structure.Structure.VILLAGE_TAIGA
        );
        return (world, x, z) -> {
            if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                return List.of();
            }
            final List<org.bukkit.generator.structure.GeneratedStructure> found = new ArrayList<>();
            for (org.bukkit.generator.structure.Structure kind : villages) {
                try {
                    found.addAll(world.getStructures(x >> 4, z >> 4, kind));
                } catch (RuntimeException ignored) {
                    // One unavailable registry entry must not hide the other village types.
                }
            }
            return found.stream()
                .min(java.util.Comparator.comparingDouble(structure -> structure.getBoundingBox().getCenter()
                    .setY(0).distanceSquared(new org.bukkit.util.Vector(x, 0, z))))
                // Paper copies vanilla's inclusive block box, so the max is the piece's last block (Core, 2026-10-23).
                .map(structure -> structure.getPieces().stream()
                    .map(piece -> piece.getBoundingBox())
                    .map(box -> new int[] {
                        (int) Math.floor(box.getMinX()), (int) Math.floor(box.getMinY()), (int) Math.floor(box.getMinZ()),
                        (int) Math.floor(box.getMaxX()), (int) Math.floor(box.getMaxY()), (int) Math.floor(box.getMaxZ())
                    })
                    .filter(box -> box[3] >= box[0] && box[4] >= box[1] && box[5] >= box[2])
                    .toList())
                .orElse(List.of());
        };
    }

    /** @return the production reader over Paper blocks in loaded chunks */
    public static Cells paperCells() {
        return new Cells() {
            @Override
            public Optional<String> blockData(final World world, final int x, final int y, final int z) {
                return world.isChunkLoaded(x >> 4, z >> 4)
                    ? Optional.of(world.getBlockAt(x, y, z).getBlockData().getAsString())
                    : Optional.empty();
            }

            @Override
            public boolean loaded(final World world, final int minX, final int minZ, final int maxX, final int maxZ) {
                for (int chunkX = minX >> 4; chunkX <= maxX >> 4; chunkX++) {
                    for (int chunkZ = minZ >> 4; chunkZ <= maxZ >> 4; chunkZ++) {
                        if (!world.isChunkLoaded(chunkX, chunkZ)) {
                            return false;
                        }
                    }
                }
                return true;
            }
        };
    }

    private final VillagerVillagePlanStore store;
    /** Keeps the witnessed claims across restarts. */
    private final VillagerPlanDamageJournal journal;
    private final Structures structures;
    private final Cells cells;
    private final BedClaims beds;
    private final Logger logger;
    private final Map<String, VillagerVillagePlan> plans = new LinkedHashMap<>();
    private final Map<String, Recording> recordings = new HashMap<>();
    private final Map<String, Long> nextTryTick = new HashMap<>();
    /** Why a house stops being tracked when another bed stands where its own did. */
    static final String BED_REPLACED = "its bed was replaced";
    private final Map<String, List<Missing>> missing = new HashMap<>();
    private final Map<String, Status> statuses = new HashMap<>();
    private long nextRecordTick = Long.MIN_VALUE;
    private long nextCheckTick = Long.MIN_VALUE;
    private final Map<String, Long> urgent = new LinkedHashMap<>();
    private final Map<String, Set<Missing>> claims = new HashMap<>();
    private final Map<String, List<Missing>> repairable = new HashMap<>();
    private Consumer<String> newMissing = village -> { };
    private boolean recordsReadable;

    /**
     * Creates the owner and reads the stored plans; witnessed damage lives in memory only.
     *
     * @param store the plan files
     * @param structures reads generated pieces
     * @param cells reads blocks
     * @param beds reads players' respawn beds
     * @param logger plugin logger
     */
    public VillagerVillagePlans(
        final VillagerVillagePlanStore store,
        final Structures structures,
        final Cells cells,
        final BedClaims beds,
        final Logger logger
    ) {
        this(store, null, structures, cells, beds, logger);
    }

    /**
     * Creates the owner and reads the stored plans and the witnessed damage kept for them.
     *
     * @param store the plan files
     * @param damageStore keeps witnessed damage across restarts, or null to keep it in memory only
     * @param structures reads generated pieces
     * @param cells reads blocks
     * @param beds reads players' respawn beds
     * @param logger plugin logger
     */
    public VillagerVillagePlans(
        final VillagerVillagePlanStore store,
        final VillagerPlanDamageStore damageStore,
        final Structures structures,
        final Cells cells,
        final BedClaims beds,
        final Logger logger
    ) {
        this.store = Objects.requireNonNull(store, "store");
        this.journal = new VillagerPlanDamageJournal(damageStore, Objects.requireNonNull(logger, "logger"));
        this.structures = Objects.requireNonNull(structures, "structures");
        this.cells = Objects.requireNonNull(cells, "cells");
        this.beds = Objects.requireNonNull(beds, "beds");
        this.logger = Objects.requireNonNull(logger, "logger");
        final Map<String, String> failures = new LinkedHashMap<>();
        try {
            this.plans.putAll(store.load(failures));
            this.recordsReadable=failures.isEmpty();
        } catch (IOException failure) {
            logger.warning("Village plans not read (" + failure.getMessage() + "); villages record them again.");
        }
        failures.forEach((file, why) -> logger.warning("Village plan " + file + " not read (" + why + "); it is recorded again."));
        // A plan captured at night holds its doors' barricades as the buildings' own (Minds, as director, 2026-11-15:
        // villages 3 to 6 on the test server were captured at night, before the barricade record existed): they go, said once.
        for (Map.Entry<String, VillagerVillagePlan> entry : Map.copyOf(this.plans).entrySet()) {
            final int[] dropped = {0};
            VillagerVillagePlan plan = entry.getValue();
            for (int index = 0; index < plan.pieces().size(); index++) {
                final VillagerVillagePlan.Piece clear = withoutTemporaryBlocks(plan.pieces().get(index), dropped);
                if (clear != plan.pieces().get(index)) {
                    plan = plan.with(index, clear);
                }
            }
            if (dropped[0] > 0) {
                this.plans.put(entry.getKey(), plan);
                this.save(plan);
                logger.info("Village " + entry.getKey() + "'s plan leaves out " + dropped[0]
                    + " temporary straw bedding/doorway blocks, which no permanent building keeps.");
            }
        }
        // A kept claim is offered for repair only once a fresh inspection has found it again.
        this.journal.restore(this.plans).forEach((key, kept) -> {
            this.claims.put(key, kept);
            this.urgent.put(key, Long.MIN_VALUE);
        });
    }

    /** What a cell a barricade on record stands in is, for a piece being recorded. */
    @FunctionalInterface
    interface Barricades {
        boolean holds(java.util.UUID world, int x, int y, int z);
    }

    private Barricades barricades = (world, x, y, z) -> false;

    /** @param held whether the barricade record holds a cell, which a piece being recorded leaves out */
    void barricades(final Barricades held) {
        this.barricades = Objects.requireNonNull(held, "held");
    }

    /**
     * A piece without single-use straw guest beds or blocks in the cells before and behind each door: a barricade
     * may stand there and no building keeps one (Minds, as director, 2026-11-15). A door facing into its own wall keeps
     * that wall out of the plan too, which only means the wall is not repaired.
     *
     * @param piece the piece
     * @param dropped counts the blocks left out
     * @return the piece, or a new one when any block was left out
     */
    static VillagerVillagePlan.Piece withoutTemporaryBlocks(final VillagerVillagePlan.Piece piece, final int[] dropped) {
        final int[] cells = piece.cells();
        final int width = piece.maxX() - piece.minX() + 1;
        final int depth = piece.maxZ() - piece.minZ() + 1;
        boolean changed = false;
        for (int index = 0; index < cells.length; index++) {
            final String data = piece.blockAt(index);
            if (data != null && VillagerPlanBlocks.key(data).equals("minecraft:straw_bed")) {
                cells[index] = VillagerVillagePlan.Piece.UNRECORDED;
                changed = true;
                dropped[0]++;
                continue;
            }
            if (data == null || !data.contains("_door[") || !data.contains("half=lower")) {
                continue;
            }
            final int dx = data.contains("facing=east") ? 1 : data.contains("facing=west") ? -1 : 0;
            final int dz = data.contains("facing=south") ? 1 : data.contains("facing=north") ? -1 : 0;
            if (dx == 0 && dz == 0) {
                continue;
            }
            for (int side : new int[] {1, -1}) {
                for (int up = 0; up <= 1; up++) {
                    final int x = piece.x(index) + side * dx;
                    final int y = piece.y(index) + up;
                    final int z = piece.z(index) + side * dz;
                    if (x < piece.minX() || x > piece.maxX() || y < piece.minY() || y > piece.maxY() || z < piece.minZ() || z > piece.maxZ()) {
                        continue;
                    }
                    final int cell = (x - piece.minX()) + (z - piece.minZ()) * width + (y - piece.minY()) * width * depth;
                    if (cells[cell] != VillagerVillagePlan.Piece.UNRECORDED && !piece.palette().get(cells[cell]).contains("_door[")) {
                        cells[cell] = VillagerVillagePlan.Piece.UNRECORDED;
                        dropped[0]++;
                        changed = true;
                    }
                }
            }
        }
        return changed ? new VillagerVillagePlan.Piece(piece.minX(), piece.minY(), piece.minZ(), piece.maxX(), piece.maxY(), piece.maxZ(),
            piece.palette(), cells, piece.tracked(), piece.reason()) : piece;
    }

    /**
     * Records new plans and services at most one village with witnessed mob damage on a complete capture.
     *
     * @param currentTick server tick
     * @param capture the latest capture
     */
    public void tick(final long currentTick, final VillagerResidentCapture capture) {
        if (!capture.complete()) {
            return;
        }
        try {
            if (currentTick >= this.nextRecordTick) {
                this.nextRecordTick = currentTick + RECORD_PERIOD_TICKS;
                this.record(currentTick, capture);
            }
            if (!this.urgent.isEmpty() && currentTick >= this.nextCheckTick) {
                this.inspectDue(currentTick, capture);
            }
        } catch (RuntimeException failure) {
            // A plan is bookkeeping; a fault in it must never stop the rest of the host's pass (live 2026-10-23).
            this.recordings.clear();
            this.nextRecordTick = currentTick + RETRY_TICKS;
            this.nextCheckTick = currentTick + RETRY_TICKS;
            this.logger.log(Level.WARNING, "Village plans paused after a fault; trying again in " + RETRY_TICKS + " ticks.", failure);
        }
    }

    /**
     * Reports a village's plan.
     *
     * @param villageKey village cluster key
     * @return its plan once recorded
     */
    public Optional<VillagerVillagePlan> plan(final String villageKey) {
        return Optional.ofNullable(this.plans.get(villageKey));
    }
    boolean recordsReadable(){return this.recordsReadable;}
    List<VillagerVillagePlan> knownPlans(){return List.copyOf(this.plans.values());}

    /**
     * Reports whether a village's plan records a block in a cell, so the village keeps it up.
     *
     * @param villageKey village cluster key
     * @param x block x
     * @param y block y
     * @param z block z
     * @return true when a tracked piece records a block there
     */
    public boolean records(final String villageKey, final int x, final int y, final int z) {
        return this.records(villageKey, x, y, z, null);
    }

    private boolean records(final String villageKey, final int x, final int y, final int z, final String original) {
        final VillagerVillagePlan plan = this.plans.get(villageKey);
        if (plan == null) {
            return false;
        }
        for (VillagerVillagePlan.Piece piece : plan.pieces()) {
            if (!piece.tracked() || x < piece.minX() || x > piece.maxX() || y < piece.minY() || y > piece.maxY()
                || z < piece.minZ() || z > piece.maxZ()) {
                continue;
            }
            final int width = piece.maxX() - piece.minX() + 1;
            final int depth = piece.maxZ() - piece.minZ() + 1;
            final String data = piece.blockAt((x - piece.minX()) + (z - piece.minZ()) * width + (y - piece.minY()) * width * depth);
            if (data != null && (original == null || data.equals(original))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Reports whether any village's plan records a block in a cell of a world: the cell is part of a building the
     * village keeps up, never a barricade (live 2026-11-15: village 4's builders put back the planks beside a door that
     * the barricade look kept taking for a barricade, and the two undid each other).
     *
     * @param worldId the cell's world
     * @param x block x
     * @param y block y
     * @param z block z
     * @return true when a tracked piece of a plan in that world records a block there
     */
    public boolean recordsAnywhere(final java.util.UUID worldId, final int x, final int y, final int z) {
        return this.plans.values().stream().anyMatch(plan -> plan.worldId().equals(worldId) && this.records(plan.villageKey(), x, y, z));
    }

    /**
     * Whether any piece of any plan in a world, tracked or not, has its box within a box: a building may stand there
     * ({@code VillagerWildWalls}, which keeps a hole's way out from digging through one).
     *
     * @return true when a piece's box meets the box given
     */
    public boolean piecesNear(final java.util.UUID worldId, final int minX, final int minY, final int minZ, final int maxX, final int maxY,
        final int maxZ) {
        return this.plans.values().stream().filter(plan -> plan.worldId().equals(worldId)).flatMap(plan -> plan.pieces().stream())
            .anyMatch(piece -> piece.minX() <= maxX && piece.maxX() >= minX && piece.minY() <= maxY && piece.maxY() >= minY
                && piece.minZ() <= maxZ && piece.maxZ() >= minZ);
    }

    /**
     * Leaves a cell out of every plan of a world that records a block there, so no builder puts that block back: the
     * village placed something else there on purpose, a barricade on its record (villagers-review on aea99a9b: a plan
     * captured while a door was barricaded holds the barricade as the house's own, and its builders would keep it up).
     *
     * @param worldId the cell's world
     * @param x block x
     * @param y block y
     * @param z block z
     */
    public void unrecord(final java.util.UUID worldId, final int x, final int y, final int z) {
        for (Map.Entry<String, VillagerVillagePlan> entry : Map.copyOf(this.plans).entrySet()) {
            VillagerVillagePlan plan = entry.getValue();
            if (!plan.worldId().equals(worldId)) {
                continue;
            }
            boolean changed = false;
            for (int index = 0; index < plan.pieces().size(); index++) {
                final VillagerVillagePlan.Piece piece = plan.pieces().get(index);
                if (x < piece.minX() || x > piece.maxX() || y < piece.minY() || y > piece.maxY() || z < piece.minZ() || z > piece.maxZ()) {
                    continue;
                }
                final int width = piece.maxX() - piece.minX() + 1;
                final int depth = piece.maxZ() - piece.minZ() + 1;
                final int cell = (x - piece.minX()) + (z - piece.minZ()) * width + (y - piece.minY()) * width * depth;
                final int[] cells = piece.cells();
                if (cells[cell] == VillagerVillagePlan.Piece.UNRECORDED) {
                    continue;
                }
                cells[cell] = VillagerVillagePlan.Piece.UNRECORDED;
                plan = plan.with(index, new VillagerVillagePlan.Piece(piece.minX(), piece.minY(), piece.minZ(), piece.maxX(), piece.maxY(),
                    piece.maxZ(), piece.palette(), cells, piece.tracked(), piece.reason()));
                changed = true;
            }
            if (changed) {
                this.plans.put(entry.getKey(), plan);
                this.revoke(entry.getKey(), x, y, z);
                this.save(plan);
                this.logger.info("Village " + entry.getKey() + "'s plan leaves out " + x + "," + y + "," + z
                    + ": a barricade the village placed stands there, which no builder keeps up.");
            }
        }
    }

    /**
     * Reports what a village misses, as last checked.
     *
     * @param villageKey village cluster key
     * @return the observed missing blocks of its last checked pieces
     */
    public List<Missing> missing(final String villageKey) {
        return this.missing.getOrDefault(villageKey, List.of());
    }

    /** Records only removed cells whose complete pre-event state matched a tracked piece. */
    void damage(final String key, final List<Missing> removed) {
        if (!this.plans.containsKey(key) || removed.isEmpty()) {
            return;
        }
        boolean matched = false;
        final List<Missing> added = new ArrayList<>();
        for (Missing block : removed) {
            if (container(block.blockData())) {
                continue;
            }
            if (this.records(key, block.x(), block.y(), block.z(), block.blockData())) {
                if (this.claims.computeIfAbsent(key, ignored -> new HashSet<>()).add(block)) {
                    added.add(block);
                }
                matched = true;
            } else {
                this.revoke(key, block.x(), block.y(), block.z());
            }
        }
        this.journal.keep(key, this.plans.get(key).worldId(), added);
        if (matched) {
            this.urgent.put(key, Long.MIN_VALUE);
        }
    }

    /**
     * Claims the recorded door a zombie broke down, both its halves, for the same inspection and repair as a blasted
     * door ("All the village built": "also record zombie-broken doors"). {@link VillagerPlanDoors}
     * says which door of a tracked piece it is, whether it was recorded open or shut; any other door, a player's
     * among them, is left alone. The claim holds the plan's own block data.
     *
     * @param key village cluster key
     * @param half the half the zombie broke, with its block data before the break
     */
    void doorBroken(final String key, final Missing half) {
        final VillagerVillagePlan plan = this.plans.get(key);
        final Optional<VillagerPlanDoors.Door> door = plan == null ? Optional.empty()
            : VillagerPlanDoors.recorded(plan, half.x(), half.y(), half.z(), half.blockData());
        if (door.isEmpty()) {
            return;
        }
        final VillagerPlanDoors.Door found = door.orElseThrow();
        final List<Missing> added = new ArrayList<>();
        for (Missing cell : List.of(new Missing(found.x(), found.lowerY(), found.z(), found.lower()),
            new Missing(found.x(), found.lowerY() + 1, found.z(), found.upper()))) {
            if (this.claims.computeIfAbsent(key, ignored -> new HashSet<>()).add(cell)) {
                added.add(cell);
            }
        }
        this.journal.keep(key, plan.worldId(), added);
        this.urgent.put(key, Long.MIN_VALUE);
    }

    /**
     * A tracked house (a piece with a recorded bed) whose recorded blocks are gone and not yet claimed.
     *
     * @param minX the piece's box
     * @param minY the piece's box
     * @param minZ the piece's box
     * @param maxX the piece's box
     * @param maxY the piece's box
     * @param maxZ the piece's box
     * @param bed the recorded bed head, by which the house's room is found in Core's building survey
     * @param gaps each gone cell with the plan's own block data
     */
    record HouseGaps(int minX, int minY, int minZ, int maxX, int maxY, int maxZ, Missing bed, List<Missing> gaps) {
        HouseGaps {
            Objects.requireNonNull(bed, "bed");
            gaps = List.copyOf(gaps);
        }
    }

    /**
     * The tracked houses of a village whose recorded blocks are gone and not yet claimed, for
     * {@link VillagerHouseGaps} to judge (a house a player took the bed or walls of is put back; one a
     * player has built on and closed again is left as built). Live 2026-12-01 on the test server: a creeper opened a Wallbrook
     * house on 2026-11-16, before claims were kept, and twelve of its residents died to the zombies that walked in. Only
     * pieces whose chunks are all loaded are read. A chest or other block with contents is never listed (the maintainer,
     * 2026-11-30: their contents cannot be put back).
     *
     * @param village the village
     * @param limit the most gone cells listed for one house
     * @return the houses with gaps, each with its cells
     */
    /**
     * Whether the tracked house whose recorded bed head is at or beside a cell misses any recorded block, claimed for
     * repair or not, other than a container ("Hold until closed": no replacement is brought to such a
     * bed while the house stays open). Only a house whose chunks are all loaded is judged; otherwise no.
     */
    boolean houseMisses(final VillagerResidentCapture.Village village, final int bedX, final int bedY, final int bedZ) {
        final VillagerVillagePlan plan = this.plans.get(village.key());
        if (plan == null) {
            return false;
        }
        for (VillagerVillagePlan.Piece piece : plan.pieces()) {
            if (!piece.tracked() || !piece.house()
                || !this.cells.loaded(village.world(), piece.minX(), piece.minZ(), piece.maxX(), piece.maxZ())) {
                continue;
            }
            boolean thisBed = false;
            boolean misses = false;
            for (int index = 0; index < piece.size() && !(thisBed && misses); index++) {
                final String recorded = piece.blockAt(index);
                if (recorded == null || VillagerPlanBlocks.gone(recorded) || container(recorded)) {
                    continue;
                }
                final int x = piece.x(index), y = piece.y(index), z = piece.z(index);
                if (VillagerPlanBlocks.bedHead(recorded) && Math.abs(x - bedX) + Math.abs(y - bedY) + Math.abs(z - bedZ) <= 1) {
                    thisBed = true;
                }
                if (!misses && this.cells.blockData(village.world(), x, y, z).filter(VillagerPlanBlocks::gone).isPresent()) {
                    misses = true;
                }
            }
            if (thisBed && misses) {
                return true;
            }
        }
        return false;
    }

    /** Whether a recorded block holds contents a repair cannot put back: a chest, barrel, furnace, hopper and the like. */
    static boolean container(final String blockData) {
        final String key = VillagerPlanBlocks.key(blockData);
        return key.endsWith("chest") || key.endsWith("barrel") || key.endsWith("shulker_box") || key.endsWith("furnace")
            || key.endsWith("smoker") || key.endsWith("hopper") || key.endsWith("dispenser") || key.endsWith("dropper")
            || key.endsWith("brewing_stand") || key.endsWith("lectern") || key.endsWith("chiseled_bookshelf")
            || key.endsWith("decorated_pot") || key.endsWith("crafter");
    }

    List<HouseGaps> houseGaps(final VillagerResidentCapture.Village village, final int limit) {
        final VillagerVillagePlan plan = this.plans.get(village.key());
        if (plan == null) {
            return List.of();
        }
        final Set<Missing> claimed = this.claims.getOrDefault(village.key(), Set.of());
        final List<HouseGaps> houses = new ArrayList<>();
        for (VillagerVillagePlan.Piece piece : plan.pieces()) {
            if (!piece.tracked() || !piece.house()
                || !this.cells.loaded(village.world(), piece.minX(), piece.minZ(), piece.maxX(), piece.maxZ())) {
                continue;
            }
            Missing bed = null;
            final java.util.LinkedHashSet<Missing> gaps = new java.util.LinkedHashSet<>();
            for (int index = 0; index < piece.size(); index++) {
                final String recorded = piece.blockAt(index);
                if (recorded == null || VillagerPlanBlocks.gone(recorded)) {
                    continue;
                }
                final Missing cell = new Missing(piece.x(index), piece.y(index), piece.z(index), recorded);
                if (container(recorded)) {
                    // "All the village built": "Chests and beds stay out: their contents and owners cannot
                    // be put back"; only beds came back in (2026-12-01). Live on the test server a crafter took a chest order for one.
                    continue;
                }
                if (bed == null && VillagerPlanBlocks.bedHead(recorded)) {
                    bed = cell;
                }
                if (gaps.size() < limit && !claimed.contains(cell)
                    && this.cells.blockData(village.world(), cell.x(), cell.y(), cell.z()).filter(VillagerPlanBlocks::gone).isPresent()) {
                    gaps.add(cell);
                }
            }
            if (bed != null && !gaps.isEmpty()) {
                houses.add(new HouseGaps(piece.minX(), piece.minY(), piece.minZ(), piece.maxX(), piece.maxY(), piece.maxZ(), bed,
                    List.copyOf(gaps)));
            }
        }
        return List.copyOf(houses);
    }

    /** Whether this village still has any exact, witnessed originals to inspect or service. */
    boolean hasDamage(final String key) {
        return this.claims.containsKey(key);
    }

    /** Receives a village only after a fresh inspection publishes newly authorized missing cells. */
    void onNewMissing(final Consumer<String> listener) {
        this.newMissing = Objects.requireNonNull(listener, "listener");
    }

    /** Last published missing cells that retain their local mob damage authority. */
    List<Missing> repairableMissing(final String key) {
        return this.repairable.getOrDefault(key, List.of());
    }

    /** Rechecks a proposed write against its exact original and the currently tracked plan. */
    boolean authorized(final String key, final int x, final int y, final int z, final String original) {
        final Missing cell = new Missing(x, y, z, original);
        return this.repairableMissing(key).contains(cell) && this.records(key, x, y, z, original);
    }

    /** Includes tracked plan cells even when the village has no current resident capture. */
    boolean repairInterest(final UUID world, final int x, final int y, final int z) {
        return this.recordsAnywhere(world, x, y, z);
    }

    /** A player edit or confirmed repair revokes authority for this exact world cell in every affected village. */
    void playerEdited(final UUID world, final int x, final int y, final int z) {
        for (String key : List.copyOf(this.claims.keySet())) {
            if (this.plans.get(key).worldId().equals(world)) {
                this.revoke(key, x, y, z);
            }
        }
    }

    private void revoke(final String key, final int x, final int y, final int z) {
        final Set<Missing> claims = this.claims.get(key);
        if (claims != null && claims.removeIf(cell -> cell.x() == x && cell.y() == y && cell.z() == z)) {
            this.journal.forget(key, x, y, z);
            this.repairable.computeIfPresent(key, (village, listed) ->
                listed.stream().filter(cell -> cell.x() != x || cell.y() != y || cell.z() != z).toList());
            if (claims.isEmpty()) {
                this.claims.remove(key);
            }
        }
    }

    /**
     * Reads what the last check found of a village's plan.
     *
     * @param villageKey village cluster key
     * @return the status, empty until the plan was recorded and checked once
     */
    public Optional<Status> status(final String villageKey) {
        return Optional.ofNullable(this.statuses.get(villageKey));
    }

    /**
     * Describes every village's plan for a command.
     *
     * @return one line per village
     */
    public List<String> summary() {
        final List<String> lines = new ArrayList<>();
        this.plans.forEach((key, plan) -> {
            final Status status = this.statuses.get(key);
            lines.add(key + ": " + plan.pieces().size() + " pieces, "
                + plan.pieces().stream().mapToInt(VillagerVillagePlan.Piece::recordedBlocks).sum() + " blocks"
                + (status == null ? ", not checked yet" : ", " + status.tracked() + " tracked (" + status.houses() + " inspected houses), "
                    + status.missing() + " missing in inspected pieces, " + status.repairableNow() + " repairable now"));
            plan.pieces().stream().filter(piece -> !piece.tracked())
                .forEach(piece -> lines.add("  untracked " + piece.minX() + "," + piece.minY() + "," + piece.minZ() + ": " + piece.reason()));
        });
        this.recordings.forEach((key, recording) -> lines.add(key + ": recording, " + recording.pieces.size() + " of "
            + recording.boxes.size() + " pieces"));
        return lines;
    }

    /**
     * Forgets recordings under way and the last checks; finished plans stay, and so do the witnessed claims, each of
     * which is offered for repair again only after a fresh inspection.
     */
    public void stop() {
        this.recordings.clear();
        this.nextTryTick.clear();
        this.missing.clear();
        this.statuses.clear();
        this.urgent.clear();
        this.claims.keySet().forEach(key -> this.urgent.put(key, Long.MIN_VALUE));
        this.repairable.clear();
        this.nextRecordTick = Long.MIN_VALUE;
        this.nextCheckTick = Long.MIN_VALUE;
    }

    private void record(final long currentTick, final VillagerResidentCapture capture) {
        int budget = PIECES_PER_PASS;
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final String key = village.key();
            if (this.plans.containsKey(key) || budget == 0) {
                continue;
            }
            Recording recording = this.recordings.get(key);
            if (recording == null) {
                if (currentTick < this.nextTryTick.getOrDefault(key, Long.MIN_VALUE)) {
                    continue;
                }
                final List<int[]> boxes = this.structures.pieces(
                    village.world(), village.center().getBlockX(), village.center().getBlockZ()
                );
                if (boxes.isEmpty()) {
                    this.nextTryTick.put(key, currentTick + RETRY_TICKS);
                    continue;
                }
                recording = new Recording(boxes);
                this.recordings.put(key, recording);
            }
            while (budget > 0 && recording.pieces.size() < recording.boxes.size()) {
                final int[] box = recording.boxes.get(recording.pieces.size());
                if (!this.cells.loaded(village.world(), box[0], box[2], box[3], box[5])) {
                    break;
                }
                recording.pieces.add(this.read(village.world(), box));
                budget--;
            }
            if (recording.pieces.size() == recording.boxes.size()) {
                final VillagerVillagePlan plan = new VillagerVillagePlan(key, village.world().getUID(), recording.pieces);
                this.recordings.remove(key);
                this.plans.put(key, plan);
                this.save(plan);
                this.logger.info("Village " + key + " plan recorded: " + plan.pieces().size() + " pieces ("
                    + plan.pieces().stream().filter(VillagerVillagePlan.Piece::house).count() + " inspected houses), "
                    + plan.pieces().stream().mapToInt(VillagerVillagePlan.Piece::recordedBlocks).sum() + " blocks.");
            }
        }
    }

    /** Reads one piece's recorded blocks. */
    private VillagerVillagePlan.Piece read(final World world, final int[] box) {
        final List<String> palette = new ArrayList<>();
        final Map<String, Integer> indexes = new HashMap<>();
        final int sizeX = box[3] - box[0] + 1;
        final int sizeZ = box[5] - box[2] + 1;
        final int[] recorded = new int[sizeX * sizeZ * (box[4] - box[1] + 1)];
        for (int index = 0; index < recorded.length; index++) {
            final int x = box[0] + index % sizeX;
            final int z = box[2] + index / sizeX % sizeZ;
            final int y = box[1] + index / (sizeX * sizeZ);
            final String data = this.cells.blockData(world, x, y, z).orElse("minecraft:air");
            // A barricade on record is the village's placement, not the building's (villagers-review on c0f9f3d2).
            recorded[index] = VillagerPlanBlocks.recorded(data) && !this.barricades.holds(world.getUID(), x, y, z)
                ? indexes.computeIfAbsent(data, added -> {
                    palette.add(added);
                    return palette.size() - 1;
                })
                : VillagerVillagePlan.Piece.UNRECORDED;
        }
        return withoutTemporaryBlocks(new VillagerVillagePlan.Piece(box[0], box[1], box[2], box[3], box[4], box[5], palette, recorded, true, ""),
            new int[1]);
    }

    private void inspectDue(final long tick, final VillagerResidentCapture capture) {
        for (var iterator = this.urgent.entrySet().iterator(); iterator.hasNext();) {
            final var entry = iterator.next();
            final String key = entry.getKey();
            final VillagerResidentCapture.Village village = capture.villages().get(key);
            if (entry.getValue() > tick || village == null || !this.plans.get(key).worldId().equals(village.world().getUID())) {
                continue;
            }
            this.nextCheckTick = tick + 1;
            final Set<Missing> affected = this.claims.get(key);
            if (affected == null || this.check(village, affected)) {
                iterator.remove();
            } else {
                entry.setValue(tick + RECORD_PERIOD_TICKS);
            }
            return;
        }
    }

    /** Reads tracked pieces in loaded chunks. An unread damage cell remains queued for a later inspection. */
    boolean check(final VillagerResidentCapture.Village village, final Set<Missing> affected) {
        VillagerVillagePlan plan = this.plans.get(village.key());
        final List<Missing> gone = new ArrayList<>();
        boolean changed = false;
        int houses = 0;
        for (int number = 0; number < plan.pieces().size(); number++) {
            VillagerVillagePlan.Piece piece = plan.pieces().get(number);
            final VillagerVillagePlan.Piece bounds = piece;
            if (affected.stream().noneMatch(cell -> inside(bounds, cell))
                || !this.cells.loaded(village.world(), piece.minX(), piece.minZ(), piece.maxX(), piece.maxZ())) {
                continue;
            }
            if (!piece.tracked() && BED_REPLACED.equals(piece.reason()) && this.ownBedStands(village.world(), piece)) {
                // A bed only marked occupied was taken for a new one (live 2026-10-27, once Core marked sleepers' beds).
                piece = piece.retracked();
                plan = plan.with(number, piece);
                changed = true;
                this.logger.info("Village " + village.key() + " keeps up the piece at " + piece.minX() + "," + piece.minY() + ","
                    + piece.minZ() + " again: its own bed stands.");
            }
            if (!piece.tracked()) {
                continue;
            }
            final Optional<String> untrack = this.untrackReason(village.world(), piece, gone);
            if (untrack.isPresent()) {
                plan = plan.with(number, piece.untracked(untrack.orElseThrow()));
                changed = true;
                this.logger.info("Village " + village.key() + " no longer keeps up the piece at " + piece.minX() + "," + piece.minY()
                    + "," + piece.minZ() + ": " + untrack.orElseThrow() + ".");
            } else if (piece.house()) {
                houses++;
            }
        }
        final List<VillagerVillagePlan.Piece> pieces = plan.pieces();
        // Two pieces may record the same cell (live 2026-10-27: a taiga stair listed twice); it is missing once.
        final java.util.Set<String> cells = new java.util.HashSet<>();
        final List<Missing> kept = gone.stream().filter(block -> pieces.stream().anyMatch(piece -> piece.tracked() && inside(piece, block)))
            .filter(block -> cells.add(block.x() + "," + block.y() + "," + block.z()))
            .toList();
        this.missing.put(village.key(), kept);
        this.statuses.put(village.key(), new Status(pieces.size(), (int) pieces.stream().filter(VillagerVillagePlan.Piece::tracked).count(),
            houses, kept.size(), (int) kept.stream().filter(block -> VillagerPlanBlocks.placeableNow(block.blockData())).count()));
        if (changed) {
            this.plans.put(village.key(), plan);
            this.save(plan);
        }
        return this.publishRepairable(village, kept);
    }

    private boolean publishRepairable(final VillagerResidentCapture.Village village, final List<Missing> kept) {
        final String key = village.key();
        final Set<Missing> claims = this.claims.get(key);
        if (claims == null) {
            return true;
        }
        final Set<Missing> visible = new HashSet<>(kept);
        final List<Missing> available = new ArrayList<>();
        boolean covered = true;
        for (var iterator = claims.iterator(); iterator.hasNext();) {
            final Missing cell = iterator.next();
            if (!this.records(key, cell.x(), cell.y(), cell.z(), cell.blockData())) {
                iterator.remove();
                this.journal.forget(key, cell.x(), cell.y(), cell.z());
                continue;
            }
            final Optional<String> now = this.cells.blockData(village.world(), cell.x(), cell.y(), cell.z());
            if (now.isEmpty()) {
                visible.remove(cell);
                covered = false;
            } else if (!VillagerPlanBlocks.gone(now.orElseThrow())) {
                // A replacement, including dirt over a former road, is not permission to restore the old template.
                iterator.remove();
                this.journal.forget(key, cell.x(), cell.y(), cell.z());
            } else if (!visible.contains(cell)) {
                // A different chunk in this piece may be unavailable; never infer that the whole piece is still tracked.
                covered = false;
            }
        }
        for (Missing cell : kept) {
            // A container's claim from before chests were kept out is never offered: its contents cannot be put back.
            if (claims.contains(cell) && visible.contains(cell) && !container(cell.blockData())) {
                available.add(cell);
            }
        }
        final List<Missing> previous = this.repairableMissing(key);
        this.repairable.put(key, List.copyOf(available));
        if (claims.isEmpty()) {
            this.claims.remove(key);
        }
        if (!available.isEmpty() && !new HashSet<>(previous).containsAll(available)) {
            this.newMissing.accept(key);
        }
        return covered;
    }

    /** Whether every recorded bed head of a piece stands as recorded, occupied or not. */
    private boolean ownBedStands(final World world, final VillagerVillagePlan.Piece piece) {
        boolean any = false;
        for (int index = 0; index < piece.size(); index++) {
            final String recorded = piece.blockAt(index);
            if (recorded != null && VillagerPlanBlocks.bedHead(recorded)) {
                any = true;
                final Optional<String> now = this.cells.blockData(world, piece.x(index), piece.y(index), piece.z(index));
                if (now.isEmpty() || !VillagerPlanBlocks.sameBed(recorded, now.orElseThrow())) {
                    return false;
                }
            }
        }
        return any;
    }

    /** Why a piece stops being tracked, if it does; adds its missing blocks to {@code gone}. */
    private Optional<String> untrackReason(final World world, final VillagerVillagePlan.Piece piece, final List<Missing> gone) {
        final List<Missing> missingHere = new ArrayList<>();
        final List<Integer> recordedBeds = new ArrayList<>();
        boolean otherBed = false;
        final boolean house = piece.house();
        for (int index = 0; index < piece.size(); index++) {
            final String recorded = piece.blockAt(index);
            final boolean bed = recorded != null && VillagerPlanBlocks.bedHead(recorded);
            if (recorded == null && !house) {
                continue;
            }
            final String now = this.cells.blockData(world, piece.x(index), piece.y(index), piece.z(index)).orElse(null);
            if (now == null) {
                return Optional.empty();
            }
            if (bed) {
                recordedBeds.add(index);
                if (VillagerPlanBlocks.bedHead(now) && !VillagerPlanBlocks.sameBed(recorded, now)) {
                    return Optional.of(BED_REPLACED);
                }
                if (VillagerPlanBlocks.sameBed(recorded, now) && this.beds.claimed(world, piece.x(index), piece.y(index), piece.z(index))) {
                    return Optional.of("a player sleeps in its bed");
                }
            } else if (recorded == null && VillagerPlanBlocks.bedHead(now)) {
                otherBed = true;
            }
            if (recorded != null && VillagerPlanBlocks.missing(recorded, now)) {
                missingHere.add(new Missing(piece.x(index), piece.y(index), piece.z(index), recorded));
            }
        }
        final boolean ownBedGone = recordedBeds.stream().anyMatch(index -> missingHere.stream()
            .anyMatch(block -> block.x() == piece.x(index) && block.y() == piece.y(index) && block.z() == piece.z(index)));
        if (otherBed && ownBedGone) {
            return Optional.of(BED_REPLACED);
        }
        if (piece.recordedBlocks() > 0 && missingHere.size() == piece.recordedBlocks()) {
            return Optional.of("it was removed");
        }
        gone.addAll(missingHere);
        return Optional.empty();
    }

    private static boolean inside(final VillagerVillagePlan.Piece piece, final Missing block) {
        return block.x() >= piece.minX() && block.x() <= piece.maxX() && block.y() >= piece.minY() && block.y() <= piece.maxY()
            && block.z() >= piece.minZ() && block.z() <= piece.maxZ();
    }

    private void save(final VillagerVillagePlan plan) {
        try {
            this.store.save(plan);
        } catch (IOException failure) {
            this.logger.log(Level.WARNING, "Could not save the plan of village " + plan.villageKey() + ".", failure);
        }
    }

    /** A village's plan being recorded: its pieces' boxes, and the pieces read so far. */
    private static final class Recording {
        private final List<int[]> boxes;
        private final List<VillagerVillagePlan.Piece> pieces = new ArrayList<>();

        private Recording(final List<int[]> boxes) {
            this.boxes = List.copyOf(boxes);
        }
    }
}
