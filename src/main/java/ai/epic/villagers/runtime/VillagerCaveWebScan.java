package ai.epic.villagers.runtime;

import ai.epic.villagers.farm.VillagerFarmSites;
import ai.epic.villagers.mining.VillagerDirtPitLayout;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.BiPredicate;
import java.util.function.Function;
import org.bukkit.World;

/**
 * Finds the cobwebs in the caves near a village that a resident may cut for string (asked how villages
 * come by string: "Both, plus trade from fishing junk"; the bounds from villagers-review's reading of the design), for
 * {@link VillagerCaveCobwebs}. Reads blocks only, in loaded chunks only ({@link VillagerQuarrySites.Ground}); never loads
 * a chunk or reads a save, so only webs near where bodies already are can be found.
 *
 * <p>{@link VillagerCaveSurveySchedule} reads loaded blocks between host passes. The ordinary
 * {@link #step} adopts at most one complete 16-by-16 chunk at a time, covering every chunk within {@link #RADIUS_BLOCKS} plus
 * {@link #SPAWNER_CLEAR_BLOCKS} of its centre, from {@link #BAND_BLOCKS} plus {@link #SPAWNER_CLEAR_BLOCKS} below its
 * height to as far above, and its webs are given out ({@link #webs}) only once a whole pass is read, so that every
 * spawner near a web is known; a pass is read again each game day. Its final in-range candidates share
 * one current village protection read, retained only for that decision. A web is given out when it lies within
 * {@link #RADIUS_BLOCKS} of the centre and {@link #BAND_BLOCKS} of its height; on no column the village keeps clear; with
 * every block touching it natural ground, air or another web ({@link VillagerDirtPitLayout#natural}), never in a built
 * room; with no mob spawner within {@link #SPAWNER_CLEAR_BLOCKS} (mineshaft webs lie beside cave-spider spawners); and
 * with a stand cell beside it, at its level or one below, within the band: feet and head passable and dry, standing on a
 * solid block that is no fence, wall or gate. Server-thread only. Memory only.</p>
 */
final class VillagerCaveWebScan {
    /** How far from a village's centre a web may lie, in blocks across. */
    static final int RADIUS_BLOCKS = 48;
    /** How far above or below a village's height a web and its stand cell may lie. */
    static final int BAND_BLOCKS = VillagerFarmSites.MAX_CLIMB;
    /** How near a mob spawner no web is cut, in blocks. */
    static final int SPAWNER_CLEAR_BLOCKS = 16;
    static final String COBWEB = "minecraft:cobweb";
    static final String SPAWNER = "minecraft:spawner";
    private static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
    private static final int[][] FACES = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};

    /**
     * A web to cut and where to stand to cut it.
     *
     * @param x the web's x
     * @param y the web's y
     * @param z the web's z
     * @param standX the stand cell's x
     * @param standY the stand cell's feet y
     * @param standZ the stand cell's z
     */
    record Web(int x, int y, int z, int standX, int standY, int standZ) {
    }

    private final VillagerQuarrySites.Ground ground;
    private final Predicate<World> currentWorld;
    private final Map<String, Pass> passes = new HashMap<>();

    /** Reads only loaded ground in the currently registered instance of a world. */
    VillagerCaveWebScan(final VillagerQuarrySites.Ground ground, final Predicate<World> currentWorld) {
        this.ground = Objects.requireNonNull(ground, "ground");
        this.currentWorld = Objects.requireNonNull(currentWorld, "currentWorld");
    }

    /**
     * Adopts a complete, still-loaded chunk and admits the next one. Starts a fresh survey once a day.
     * Incomplete pages stay private and the previous complete result remains available for the same site.
     *
     * @param key village cluster key
     * @param world its world
     * @param centreX its centre's x
     * @param centreY its height
     * @param centreZ its centre's z
     * @param keptClear reads the current protected columns for the named village at the final selection
     * @param day the game day now
     */
    void step(final String key, final World world, final int centreX, final int centreY, final int centreZ,
        final Function<String, BiPredicate<Integer, Integer>> keptClear, final long day) {
        if (!currentWorld.test(world)) {
            passes.remove(key);
            return;
        }
        Pass pass = this.passes.get(key);
        final boolean same = pass != null && pass.matches(world, centreX, centreY, centreZ);
        if (!same || pass.done && pass.day < day) {
            final Pass fresh = new Pass(world, centreX, centreY, centreZ, day);
            if (same) {
                fresh.ready = pass.ready;
            }
            this.passes.put(key, fresh);
            pass = fresh;
        }
        if (pass.done) {
            return;
        }
        if (pass.next < pass.columns.size()) {
            pass.wait = false;
            if (pass.offset != 256) return;
            final int[] chunk = pass.columns.get(pass.next);
            if (ground.key(world, chunk[0] << 4, centreY, chunk[1] << 4).isEmpty()) {
                pass.discardChunk();
                return;
            }
            pass.webs.addAll(pass.chunkWebs);
            pass.spawners.addAll(pass.chunkSpawners);
            pass.discardChunk();
            if (++pass.next < pass.columns.size()) return;
        }
        final List<Web> ready = new ArrayList<>();
        BiPredicate<Integer, Integer> protectedColumns = null;
        for (int[] web : pass.webs) {
            if (Math.hypot(web[0] - centreX, web[2] - centreZ) > RADIUS_BLOCKS || Math.abs(web[1] - centreY) > BAND_BLOCKS) {
                continue;
            }
            if (ground.key(world, web[0], web[1], web[2]).filter(COBWEB::equals).isEmpty()) continue;
            if (protectedColumns == null) {
                protectedColumns = keptClear.apply(key);
            }
            if (protectedColumns.test(web[0], web[2]) || pass.spawners.stream().anyMatch(spawner -> Math.abs(spawner[0] - web[0])
                    <= SPAWNER_CLEAR_BLOCKS && Math.abs(spawner[1] - web[1]) <= SPAWNER_CLEAR_BLOCKS
                    && Math.abs(spawner[2] - web[2]) <= SPAWNER_CLEAR_BLOCKS)) {
                continue;
            }
            if (!this.natural(world, web)) {
                continue;
            }
            this.stand(world, web, centreY).ifPresent(ready::add);
        }
        pass.ready = ready;
        pass.done = true;
    }

    /** @return the webs the last whole pass of a village found, none before its first pass ends */
    List<Web> webs(final String key) {
        return Optional.ofNullable(this.passes.get(key)).map(pass -> List.copyOf(pass.ready)).orElse(List.of());
    }

    /** What the scheduled page actually read. An unloaded block discards every partial observation of that chunk. */
    record Page(int blockReads, int columns, boolean chunkComplete) { }

    /** Reads at most the supplied number of horizontal columns in original x/z/y order. No policy or physical action. */
    Page readPage(String key, int limit) {
        final Pass pass = passes.get(key);
        final int[] chunk = pass.columns.get(pass.next);
        final int start = pass.offset;
        final int end = Math.min(256, start + limit);
        final int low = pass.centreY - BAND_BLOCKS - SPAWNER_CLEAR_BLOCKS;
        final int high = pass.centreY + BAND_BLOCKS + SPAWNER_CLEAR_BLOCKS;
        int reads = 0;
        for (int column = start; column < end; column++) {
            final int x = (chunk[0] << 4) + (column >> 4);
            final int z = (chunk[1] << 4) + (column & 15);
            for (int y = low; y <= high; y++) {
                reads++;
                final var block = ground.key(pass.world, x, y, z);
                if (block.isEmpty()) {
                    pass.discardChunk();
                    pass.wait = true;
                    return new Page(reads, column - start, false);
                }
                if (COBWEB.equals(block.get())) {
                    pass.chunkWebs.add(new int[] {x, y, z});
                } else if (SPAWNER.equals(block.get())) {
                    pass.chunkSpawners.add(new int[] {x, y, z});
                }
            }
        }
        pass.offset = end;
        return new Page(reads, end - start, end == 256);
    }

    /** Whether this village can use a page before its next ordinary adoption deadline. */
    boolean pending(String key) {
        final var pass = passes.get(key);
        return pass != null && !pass.done && !pass.wait && pass.next < pass.columns.size() && pass.offset < 256;
    }

    /** Invalidates an old world instance even when it changed between the capture and the callback. */
    boolean current(String key) {
        final var pass = passes.get(key);
        if (pass == null) return false;
        if (currentWorld.test(pass.world)) return true;
        passes.remove(key);
        return false;
    }

    /** Removes moved, missing or unloaded worlds before any later callback uses their observations. */
    void reconcile(Map<String, VillagerResidentCapture.Village> villages) {
        passes.entrySet().removeIf(entry -> {
            final var village = villages.get(entry.getKey());
            if (village == null || !currentWorld.test(village.world())) return true;
            final var centre = village.center();
            return !entry.getValue().matches(village.world(), centre.getBlockX(), centre.getBlockY(), centre.getBlockZ());
        });
    }

    /** Discards the unfinished chunk after a rest, partial capture or failed callback, retaining the last complete output. */
    void pause() {
        for (Pass pass : passes.values()) {
            pass.discardChunk();
            pass.wait = true;
        }
    }

    void clear() {
        passes.clear();
    }

    /** Whether every block touching a web is natural ground, air or another web: no built room. */
    private boolean natural(final World world, final int[] web) {
        for (int[] face : FACES) {
            final String key = this.ground.key(world, web[0] + face[0], web[1] + face[1], web[2] + face[2]).orElse("");
            if (!COBWEB.equals(key) && !VillagerDirtPitLayout.natural(key)) {
                return false;
            }
        }
        return true;
    }

    /** The first stand cell beside a web, at its level or one below, inside the band. */
    private Optional<Web> stand(final World world, final int[] web, final int centreY) {
        for (int drop = 0; drop <= 1; drop++) {
            for (int[] side : SIDES) {
                final int x = web[0] + side[0];
                final int y = web[1] - drop;
                final int z = web[2] + side[1];
                if (Math.abs(y - centreY) > BAND_BLOCKS) {
                    continue;
                }
                final String feet = this.ground.key(world, x, y, z).orElse("");
                final String head = this.ground.key(world, x, y + 1, z).orElse("");
                final String support = this.ground.key(world, x, y - 1, z).orElse("");
                if (VillagerBodyCells.passable(feet) && VillagerBodyCells.passable(head) && !support.isEmpty()
                    && !VillagerBodyCells.passable(support) && !support.contains("water") && !support.contains("lava")
                    && !support.endsWith("_fence") && !support.endsWith("_wall") && !support.endsWith("_fence_gate")) {
                    return Optional.of(new Web(web[0], web[1], web[2], x, y, z));
                }
            }
        }
        return Optional.empty();
    }

    /** The chunk columns of a pass, nearest the centre first. */
    private static List<int[]> columns(final int centreX, final int centreZ) {
        final int reach = RADIUS_BLOCKS + SPAWNER_CLEAR_BLOCKS;
        final List<int[]> columns = new ArrayList<>();
        for (int chunkX = (centreX - reach) >> 4; chunkX <= (centreX + reach) >> 4; chunkX++) {
            for (int chunkZ = (centreZ - reach) >> 4; chunkZ <= (centreZ + reach) >> 4; chunkZ++) {
                columns.add(new int[] {chunkX, chunkZ});
            }
        }
        columns.sort(java.util.Comparator.comparingDouble(column -> Math.hypot((column[0] << 4) + 8 - centreX, (column[1] << 4) + 8 - centreZ)));
        return columns;
    }

    /** One village's read under way, and what its last whole pass found. */
    private static final class Pass {
        private final World world;
        private final int centreX, centreY, centreZ;
        private final List<int[]> columns;
        private final long day;
        private final List<int[]> chunkWebs = new ArrayList<>();
        private final List<int[]> chunkSpawners = new ArrayList<>();
        private int offset;
        private boolean wait;
        private final List<int[]> webs = new ArrayList<>();
        private final List<int[]> spawners = new ArrayList<>();
        private List<Web> ready = List.of();
        private int next;
        private boolean done;

        private Pass(World world, int x, int y, int z, long day) {
            this.world = world;
            this.centreX = x;
            this.centreY = y;
            this.centreZ = z;
            this.columns = columns(x, z);
            this.day = day;
        }

        boolean matches(World world, int x, int y, int z) {
            return this.world == world && centreX == x && centreY == y && centreZ == z;
        }

        void discardChunk() {
            offset = 0;
            chunkWebs.clear();
            chunkSpawners.clear();
        }
    }
}
