package ai.epic.villagers.runtime;

import ai.epic.villagers.farm.VillagerFarmLayout;
import ai.epic.villagers.farm.VillagerFarmPlotStore;
import ai.epic.villagers.farm.VillagerFarmSites;
import ai.epic.villagers.wall.VillagerWallPlan;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * Knows, for each village, where its next farm plot could lie at water: the part of {@link VillagerFarmBuilding}'s
 * siting that reads the ring outside the wall for a 9 by 9 plot whose mouth opens on a still source (
 * the next plot at water, sunk one block at most, built plots not moved).
 *
 * <p>A place is taken from a whole read of the ring only, since a part of it gives a different place by what
 * happens to be loaded (live 2026-11-12). Every {@link #READ_TICKS} a village with room for a plot and no answer yet
 * has the loaded columns of its ring read into what it has read so far ({@link #readOnWhenDue}), as does an
 * operator's {@link #places}; once every column is read, the least levelling of
 * {@link VillagerFarmSites#readAtWater} whose water is a still source, or that there is none, is noted and kept in
 * {@link VillagerFarmPlotStore} ({@link #keep}, {@link #drop}). The columns read so far are memory only and begin
 * again after a restart; the notes are loaded at creation. {@link #holds} judges a place again on the spot where
 * its chunks are loaded.</p>
 *
 * <p>It reads ground through a {@link GroundReader} (Paper's height maps in loaded chunks, {@link #paperGround};
 * no chunk is loaded) and block data through {@link VillagerFarmPlotSteps.Cells}, and moves no block. Until
 * {@link #readGround} supplies a reader nothing is read and {@link #reads} is false, so the builder lays no plot at
 * water and waits for none. When a plot is laid out, and what a plot due does while the ring is unread, stay with
 * {@link VillagerFarmBuilding}, whose plot list this owner sees through {@code plots}. Each whole read is logged.
 * Server-thread only.</p>
 */
public final class VillagerFarmWaterPlaces {
    /** How often a village with no answer yet reads on at its ring for a place at water. */
    static final long READ_TICKS = 200L;

    private final VillagerFarmPlotSteps.Cells cells;
    private final Function<String, Optional<VillagerWallPlan>> walls;
    private final VillagerFarmPlotStore store;
    private final Function<String, List<VillagerFarmPlotStore.Plot>> plots;
    private Function<String,java.util.function.BiPredicate<Integer,Integer>> pens=key->(x,z)->false;

    void reservedByPens(final Function<String,java.util.function.BiPredicate<Integer,Integer>> pens) {
        this.pens=java.util.Objects.requireNonNull(pens,"pens");
    }
    private final Logger logger;
    /** Reads the ring's ground; null until the host supplies one. */
    private GroundReader ringGround;
    /** What each village knows of a place for its next plot at water; stored. */
    private final Map<String, VillagerFarmPlotStore.WaterNote> waterNotes = new HashMap<>();
    /** The ring columns of a village read so far towards a whole read, kept until the ring is whole; memory only. */
    private final Map<String, Map<Long, VillagerFarmSites.Ground>> ringRead = new HashMap<>();
    private final Map<String, Long> nextReadTick = new HashMap<>();

    /**
     * Creates the owner and loads the stored notes.
     *
     * @param cells live block reads, for the water beside a place's mouth
     * @param walls a village's wall plan, whose radius the ring lies outside
     * @param store the plot file, which keeps the notes
     * @param plots a village's plots laid out so far, by village key; never null
     * @param logger plugin logger
     */
    VillagerFarmWaterPlaces(
        final VillagerFarmPlotSteps.Cells cells,
        final Function<String, Optional<VillagerWallPlan>> walls,
        final VillagerFarmPlotStore store,
        final Function<String, List<VillagerFarmPlotStore.Plot>> plots,
        final Logger logger
    ) {
        this.cells = Objects.requireNonNull(cells, "cells");
        this.walls = Objects.requireNonNull(walls, "walls");
        this.store = Objects.requireNonNull(store, "store");
        this.plots = Objects.requireNonNull(plots, "plots");
        this.logger = Objects.requireNonNull(logger, "logger");
        try {
            this.waterNotes.putAll(store.loadWaterNotes());
        } catch (IOException failure) {
            logger.warning("Farm water places not kept (" + failure.getMessage() + "); villages read their rings again.");
        }
    }

    /** @return whether a ground reader was supplied, so that plots are laid at and wait for water */
    boolean reads() {
        return this.ringGround != null;
    }

    /** @return what the village knows of a place for its next plot at water, or null when it has no answer and waits for none */
    VillagerFarmPlotStore.WaterNote note(final String villageKey) {
        return this.waterNotes.get(villageKey);
    }

    /** Reads a column's ground for {@link #places}, replaceable in tests; empty where its chunk is not loaded. */
    @FunctionalInterface
    public interface GroundReader {
        /** @return the column's ground; for a column with water on it, {@code groundY} is the water's surface and {@code dry} false */
        Optional<VillagerFarmSites.Ground> ground(org.bukkit.World world, int x, int z);
    }

    /** @return the reader over Paper's height maps, which loads no chunk */
    public static GroundReader paperGround() {
        return (world, x, z) -> {
            if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                return Optional.empty();
            }
            final org.bukkit.block.Block top = world.getHighestBlockAt(x, z, org.bukkit.HeightMap.MOTION_BLOCKING_NO_LEAVES);
            final boolean wet = top.getType() == org.bukkit.Material.WATER || top.getRelative(0, 1, 0).getType() == org.bukkit.Material.WATER;
            return Optional.of(new VillagerFarmSites.Ground(top.getY(), top.getType().getKey().toString(), !wet && !top.isLiquid(), false));
        };
    }

    /**
     * Supplies the ground reader a plot at water is sited with.
     *
     * @param reader reads a column's ground in loaded chunks
     */
    public void readGround(final GroundReader reader) {
        this.ringGround = Objects.requireNonNull(reader, "reader");
    }

    double wallRadius(final VillagerResidentCapture.Village village) {
        final int cx = village.center().getBlockX();
        final int cz = village.center().getBlockZ();
        return this.walls.apply(village.key()).map(plan -> plan.columns().stream()
                .mapToDouble(column -> Math.hypot(column.x() - cx, column.z() - cz)).max().orElse(0.0D))
            .orElse(village.defendedArea().radiusBlocks());
    }

    /**
     * Reads the loaded columns of the ring a plot at water may lie on into a map, keeping what the map already holds
     * of columns not loaded now.
     *
     * @param village the village
     * @param reader reads a column's ground
     * @param ground the columns read so far, added to
     * @return how many of the ring's columns the map holds and how many the ring has, in that order
     */
    private int[] readRing(final VillagerResidentCapture.Village village, final GroundReader reader, final Map<Long, VillagerFarmSites.Ground> ground) {
        final int cx = village.center().getBlockX();
        final int cz = village.center().getBlockZ();
        final double wallRadius = this.wallRadius(village);
        final int outer = (int) Math.ceil(wallRadius) + VillagerFarmSites.RING_REACH;
        final double inner = Math.max(0.0D, wallRadius + VillagerFarmSites.MARGIN - 2.0D);
        int held = 0;
        int all = 0;
        for (int dx = -outer; dx <= outer; dx++) {
            for (int dz = -outer; dz <= outer; dz++) {
                final double squared = (double) dx * dx + (double) dz * dz;
                if (squared < inner * inner || squared > (double) outer * outer) {
                    continue;
                }
                all++;
                final long cell = VillagerFarmSites.cell(cx + dx, cz + dz);
                final Optional<VillagerFarmSites.Ground> read = reader.ground(village.world(), cx + dx, cz + dz);
                read.ifPresent(column -> ground.put(cell, column));
                held += read.isPresent() || ground.containsKey(cell) ? 1 : 0;
            }
        }
        return new int[] {held, all};
    }

    /**
     * Judges a read of a village's ring for a plot at water: of {@link VillagerFarmSites#readAtWater}'s places, those
     * whose water beside the mouth is a still source at the plot's level (running water reaches less far down the
     * channel); a place whose water is not loaded now stays, to be judged again on the spot.
     *
     * @param village the village
     * @param ground the ring's columns read
     * @param notStill counts, in its first element, the places ruled out because their water runs
     * @return the read, its places filtered
     */
    private VillagerFarmSites.WaterRead judgeRing(
        final VillagerResidentCapture.Village village, final Map<Long, VillagerFarmSites.Ground> ground, final int[] notStill
    ) {
        final List<VillagerFarmSites.Site> taken = this.plots.apply(village.key()).stream()
            .map(VillagerFarmPlotStore.Plot::site).toList();
        final VillagerFarmSites.WaterRead read = VillagerFarmSites.readAtWater(
            village.center().getBlockX(), village.center().getBlockZ(), this.wallRadius(village), ground, taken,
            village.center().getBlockY());
        final List<VillagerFarmSites.Judged> still = read.places().stream().filter(place -> {
            final var reserved=this.pens.apply(village.key());
            for (int x=place.site().minX();x<place.site().minX()+place.site().size().width();x++) {
                for (int z=place.site().minZ();z<place.site().minZ()+place.site().size().depth();z++) { if (reserved.test(x,z)) { return false; } }
            }
            final int[] beside = VillagerFarmLayout.waterBeside(place.site().minX(), place.site().minZ(), place.site().size());
            final boolean fits = this.cells.blockData(village.world(), beside[0], place.site().level(), beside[1])
                .map(data -> data.startsWith("minecraft:water[level=0")).orElse(true);
            notStill[0] += fits ? 0 : 1;
            return fits;
        }).toList();
        return new VillagerFarmSites.WaterRead(still, read.mouths(), read.offRing(), read.unread(), read.unnatural(), read.steep(),
            read.taken(), read.climb());
    }

    /** What ruled places out, for a line: {@code 12 tried: 3 off the ring, …}. */
    private static String ruledOut(final VillagerFarmSites.WaterRead read, final int notStill) {
        return read.mouths() + " places with water at their mouth tried: " + read.places().size() + " fit, " + read.offRing()
            + " too near the wall or beyond the ring, " + read.unread() + " on ground not read, " + read.unnatural()
            + " on wet or unnatural ground, " + read.steep() + " more than " + VillagerFarmSites.MAX_SINK + " block above or below the water, "
            + read.taken() + " on a plot taken, " + read.climb() + " more than " + VillagerFarmSites.MAX_CLIMB
            + " blocks above or below the village, " + notStill + " at running water";
    }

    /**
     * Reads on towards a whole read of a village's ring, every {@link #READ_TICKS}, while the village has room
     * for a plot and no answer yet; once every column of the ring has been read, the place found, or that there is
     * none, is noted and stored. A place is taken from a whole read only: a part of the ring gives a different place
     * by what happens to be loaded (live 2026-11-12).
     */
    void readOnWhenDue(final VillagerResidentCapture.Village village, final long currentTick) {
        final String key = village.key();
        final VillagerFarmPlotStore.WaterNote note = this.waterNotes.get(key);
        if (this.ringGround == null || note != null && note.state() != VillagerFarmPlotStore.WaterState.WAITING
            || this.plots.apply(key).size() >= VillagerFarmBuilding.MAX_PLOTS
            || currentTick < this.nextReadTick.getOrDefault(key, Long.MIN_VALUE)) {
            return;
        }
        this.nextReadTick.put(key, currentTick + READ_TICKS);
        this.readOn(village, this.ringGround);
    }

    /**
     * Adds the loaded columns of a village's ring to those read before and, once the ring is whole, notes the answer.
     *
     * @return how many of the ring's columns are read and how many it has, in that order
     */
    private int[] readOn(final VillagerResidentCapture.Village village, final GroundReader reader) {
        final String key = village.key();
        final Map<Long, VillagerFarmSites.Ground> ground = this.ringRead.computeIfAbsent(key, ignored -> new HashMap<>());
        final int[] held = this.readRing(village, reader, ground);
        if (held[0] < held[1]) {
            return held;
        }
        final int[] notStill = new int[1];
        final VillagerFarmSites.WaterRead read = this.judgeRing(village, ground, notStill);
        this.ringRead.remove(key);
        if (read.places().isEmpty()) {
            this.keep(key, VillagerFarmPlotStore.WaterNote.none());
            this.logger.info("Village " + key + " read its ring whole and found no place for a plot at water (" + ruledOut(read, notStill[0]) + ").");
            return held;
        }
        final VillagerFarmSites.Judged place = read.places().getFirst();
        this.keep(key, VillagerFarmPlotStore.WaterNote.place(place.site(), place.cost()));
        this.logger.info("Village " + key + " read its ring whole and notes a place for a plot at water at " + place.site().minX() + ","
            + place.site().level() + "," + place.site().minZ() + ", its mouth on the water to its " + place.waterSide() + ", levelling "
            + place.cost() + ".");
        return held;
    }

    void keep(final String key, final VillagerFarmPlotStore.WaterNote note) {
        this.waterNotes.put(key, note);
        try {
            this.store.saveWaterNote(key, note);
        } catch (IOException failure) {
            this.logger.warning("A farm water place could not be saved: " + failure.getMessage() + ".");
        }
    }

    void drop(final String key) {
        this.waterNotes.remove(key);
        this.nextReadTick.remove(key);
        try {
            this.store.forgetWaterNote(key);
        } catch (IOException failure) {
            this.logger.warning("A farm water place could not be cleared: " + failure.getMessage() + ".");
        }
    }

    /**
     * Judges a plot at water again on the spot.
     *
     * @return empty when a column of it or its water is not loaded, so nothing can be said; else whether its ground
     *     still fits, it overlaps no other plot and still water stands beside its mouth
     */
    Optional<Boolean> holds(final VillagerResidentCapture.Village village, final VillagerFarmSites.Site site) {
        if (this.ringGround == null) {
            return Optional.empty();
        }
        final Map<Long, VillagerFarmSites.Ground> ground = new HashMap<>();
        for (int dx = 0; dx < 9; dx++) {
            for (int dz = 0; dz < 9; dz++) {
                final int x = site.minX() + dx;
                final int z = site.minZ() + dz;
                final Optional<VillagerFarmSites.Ground> read = this.ringGround.ground(village.world(), x, z);
                if (read.isEmpty()) {
                    return Optional.empty();
                }
                ground.put(VillagerFarmSites.cell(x, z), read.orElseThrow());
            }
        }
        final int[] beside = VillagerFarmLayout.waterBeside(site.minX(), site.minZ(), site.size());
        final Optional<String> water = this.cells.blockData(village.world(), beside[0], site.level(), beside[1]);
        if (water.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(VillagerFarmSites.levelling(site, ground) >= 0 && water.orElseThrow().startsWith("minecraft:water[level=0")
            && this.plots.apply(village.key()).stream().noneMatch(plot -> !plot.site().equals(site) && plot.site().overlaps(site)));
    }

    /**
     * Lists where a village's farm plots lie and where the next could lie at water, for an operator weighing plots
     * laid out at water ({@code /epicaivillagers plan}; Minds, 2026-11-12). It reads the ground of the same ring the
     * siting uses, in loaded chunks only. It moves no block; while the village has no answer on a place at water, its
     * read of the ring is kept towards the whole read and settles it when it makes the ring whole.
     *
     * @param village the village
     * @param reader reads a column's ground
     * @return indented lines: the wall's radius, each present plot with how far beyond the wall it lies, and the usable
     *     candidates with water within {@link VillagerFarmSites#WATER_REACH} of their edge, the nearest the wall first
     */
    public List<String> places(final VillagerResidentCapture.Village village, final GroundReader reader) {
        final String key = village.key();
        final int cx = village.center().getBlockX();
        final int cz = village.center().getBlockZ();
        final double wallRadius = this.wallRadius(village);
        final List<VillagerFarmSites.Site> taken = this.plots.apply(key).stream().map(plot -> plot.site()).toList();
        final VillagerFarmLayout.Size size = VillagerFarmLayout.size((int) taken.stream().filter(site -> site.size() != VillagerFarmLayout.Size.ROW).count());
        final List<int[]> corners = VillagerFarmSites.candidates(cx, cz, wallRadius, size);
        final Map<Long, VillagerFarmSites.Ground> ground = new HashMap<>();
        int unread = 0;
        for (int[] corner : corners) {
            for (int dx = -VillagerFarmSites.WATER_REACH; dx < size.width() + VillagerFarmSites.WATER_REACH; dx++) {
                for (int dz = -VillagerFarmSites.WATER_REACH; dz < size.depth() + VillagerFarmSites.WATER_REACH; dz++) {
                    final long cell = VillagerFarmSites.cell(corner[0] + dx, corner[1] + dz);
                    if (!ground.containsKey(cell)) {
                        final Optional<VillagerFarmSites.Ground> read = reader.ground(village.world(), corner[0] + dx, corner[1] + dz);
                        read.ifPresent(column -> ground.put(cell, column));
                        unread += read.isEmpty() ? 1 : 0;
                    }
                }
            }
        }
        final java.util.function.ToIntFunction<VillagerFarmSites.Site> beyond = site -> (int) Math.round(Math.hypot(
            site.minX() + site.size().width() / 2.0D - cx, site.minZ() + site.size().depth() / 2.0D - cz) - wallRadius);
        final List<VillagerFarmSites.Judged> judged = VillagerFarmSites.judge(corners, size, ground, taken);
        final List<VillagerFarmSites.Judged> atWater = judged.stream().filter(place -> place.waterBlocks() >= 0)
            .sorted(java.util.Comparator.comparingInt((VillagerFarmSites.Judged place) -> beyond.applyAsInt(place.site()))
                .thenComparingInt(VillagerFarmSites.Judged::waterBlocks)).toList();
        final List<String> lines = new ArrayList<>();
        lines.add("  farm plots: wall radius " + (int) Math.round(wallRadius) + ", " + taken.size() + " plots " + taken.stream()
            .map(site -> "(" + site.minX() + "," + site.level() + "," + site.minZ() + " " + site.size().width() + "x" + site.size().depth() + ", "
                + beyond.applyAsInt(site) + " beyond the wall)").toList() + "; next plot " + size.width() + "x" + size.depth() + ": " + judged.size()
            + " usable places of " + corners.size() + " on the ring, " + atWater.size() + " with water within " + VillagerFarmSites.WATER_REACH
            + " blocks of their edge" + (unread > 0 ? " (" + unread + " columns not read: chunks not loaded)" : "") + ".");
        atWater.stream().limit(6).forEach(place -> lines.add("  at water: " + place.site().minX() + "," + place.site().level() + "," + place.site().minZ()
            + ", " + beyond.applyAsInt(place.site()) + " beyond the wall, water " + place.waterBlocks() + " from its " + place.waterSide() + " edge (" + place.waterAlong()
            + " along it), its surface "
            + (place.waterRise() == 0 ? "level with the plot" : Math.abs(place.waterRise()) + (place.waterRise() > 0 ? " above" : " below") + " the plot")
            + ", levelling " + place.cost() + "."));
        // An operator's read counts towards the whole read like the village's own, and settles it when it makes the ring
        // whole (live 2026-11-12: a ring whole under a 40-second stand had no answer, the village's own read not falling
        // within the stand, and what the operator's read saw was not kept).
        VillagerFarmPlotStore.WaterNote note = this.waterNotes.get(key);
        int[] readNow = null;
        if ((note == null || note.state() == VillagerFarmPlotStore.WaterState.WAITING) && taken.size() < VillagerFarmBuilding.MAX_PLOTS) {
            readNow = this.readOn(village, reader);
            note = this.waterNotes.get(key);
        }
        if (note != null && note.state() == VillagerFarmPlotStore.WaterState.PLACE) {
            lines.add("  next plot at water: 9x9 at " + note.site().minX() + "," + note.site().level() + "," + note.site().minZ() + ", "
                + beyond.applyAsInt(note.site()) + " beyond the wall, its mouth on the water to its " + VillagerFarmSites.side(note.site().size())
                + ", levelling " + note.cost() + ", from a whole read of the ring.");
        } else if (note != null && note.state() == VillagerFarmPlotStore.WaterState.NONE) {
            lines.add("  next plot at water: none; the ring was read whole and held no place.");
        } else {
            // Not read whole yet: what the part read so far, with what is loaded now, would give, and what rules places out.
            final Map<Long, VillagerFarmSites.Ground> part = new HashMap<>(this.ringRead.getOrDefault(key, Map.of()));
            final int[] held = readNow != null ? readNow : this.readRing(village, reader, part);
            final int[] notStill = new int[1];
            final VillagerFarmSites.WaterRead read = this.judgeRing(village, part, notStill);
            lines.add("  next plot at water: not chosen, the ring is read " + held[0] + " of " + held[1] + " columns"
                + (note != null ? " and a plot waits for the rest" : "") + "; " + ruledOut(read, notStill[0])
                + read.places().stream().findFirst().map(place -> "; of the part read the least levelling is at " + place.site().minX() + ","
                    + place.site().level() + "," + place.site().minZ() + ", mouth " + place.waterSide() + ", levelling " + place.cost()).orElse("") + ".");
        }
        return lines;
    }
}
