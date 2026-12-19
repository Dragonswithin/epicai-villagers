package ai.epic.villagers.runtime;

import ai.epic.villagers.farm.VillagerFarmSites;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.logging.Logger;
import org.bukkit.World;

/**
 * Finds open water a farmer carries to a crop plot by bucket when none lies within
 * {@link VillagerFarmPlotSteps#WATER_SEARCH_BLOCKS} of it, for {@link VillagerFarmPlotSteps#water}, which asks here
 * last (Minds, 2026-11-12: a plot farmed dry lies exactly where no water is near).
 *
 * <p>A look reads the top block of every loaded column from just beyond the near search out to
 * {@link #REACH_BLOCKS} of the plot's middle and takes the nearest still water source, which lies on the shore
 * facing the plot. It is about 37,000 height reads, so its answer is kept: a source until it reads as something
 * else, no source for {@link #RETRY_TICKS}. A source the farmer's fill failed at ({@link #unreached}: no way to it,
 * or not water any more) is dropped, and no column within {@link #UNREACHED_BLOCKS} of it is taken for
 * {@link #UNREACHED_TICKS}, so the next look moves along the shore or finds none. Each change is logged once.</p>
 *
 * <p>State is memory only and keyed by plot; the owner sets the tick ({@link #tick}) before plots are worked. Reads
 * loaded chunks only and loads none; no Core request is made here. Server-thread only.</p>
 */
final class VillagerFarWater {
    /** How far from a plot's middle water is carried from, in blocks. */
    static final int REACH_BLOCKS = 96;
    /** Ticks before a plot that found no water is looked at again: chunks farther out may be loaded by then. */
    static final long RETRY_TICKS = 6_000L;
    /** How near a source that could not be filled from another is not taken. */
    static final int UNREACHED_BLOCKS = 8;
    /** How long the surroundings of a source that could not be filled from are left alone. */
    static final long UNREACHED_TICKS = 24_000L;
    private static final String SOURCE = "minecraft:water[level=0";

    private final VillagerFarmPlotSteps.Cells cells;
    private final Logger logger;
    private final Map<VillagerFarmSites.Site, int[]> sources = new HashMap<>();
    private final Map<VillagerFarmSites.Site, Long> noneUntil = new HashMap<>();
    private final Map<VillagerFarmSites.Site, List<long[]>> avoided = new HashMap<>();
    private long currentTick;

    /**
     * Creates the finder.
     *
     * @param cells live block reads
     * @param logger plugin logger
     */
    VillagerFarWater(final VillagerFarmPlotSteps.Cells cells, final Logger logger) {
        this.cells = Objects.requireNonNull(cells, "cells");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** @param tick the server tick answers are aged by */
    void tick(final long tick) {
        this.currentTick = tick;
    }

    /**
     * Finds water to carry to a plot.
     *
     * @param world the plot's world
     * @param site the plot
     * @return a still water source within {@link #REACH_BLOCKS}, empty with none known
     */
    Optional<int[]> source(final World world, final VillagerFarmSites.Site site) {
        final int[] kept = this.sources.get(site);
        if (kept != null) {
            // An unloaded source stays: the farmer's walk there loads it, and a fill that fails drops it.
            if (this.cells.blockData(world, kept[0], kept[1], kept[2]).filter(data -> !data.startsWith(SOURCE)).isEmpty()) {
                return Optional.of(kept.clone());
            }
            this.sources.remove(site);
        }
        if (this.currentTick < this.noneUntil.getOrDefault(site, Long.MIN_VALUE)) {
            return Optional.empty();
        }
        final List<long[]> avoid = this.avoided.computeIfAbsent(site, ignored -> new ArrayList<>());
        avoid.removeIf(spot -> spot[2] <= this.currentTick);
        final int cx = site.minX() + site.size().width() / 2;
        final int cz = site.minZ() + site.size().depth() / 2;
        int[] best = null;
        long bestSquared = Long.MAX_VALUE;
        for (int dx = -REACH_BLOCKS; dx <= REACH_BLOCKS; dx++) {
            for (int dz = -REACH_BLOCKS; dz <= REACH_BLOCKS; dz++) {
                final long squared = (long) dx * dx + (long) dz * dz;
                if (squared >= bestSquared || squared > (long) REACH_BLOCKS * REACH_BLOCKS
                    || Math.max(Math.abs(dx), Math.abs(dz)) <= VillagerFarmPlotSteps.WATER_SEARCH_BLOCKS) {
                    continue;
                }
                final int x = cx + dx;
                final int z = cz + dz;
                final Optional<Integer> top = this.cells.topY(world, x, z);
                if (top.isEmpty() || this.cells.blockData(world, x, top.orElseThrow(), z).filter(data -> data.startsWith(SOURCE)).isEmpty()
                    || avoid.stream().anyMatch(spot -> Math.max(Math.abs(spot[0] - x), Math.abs(spot[1] - z)) <= UNREACHED_BLOCKS)) {
                    continue;
                }
                best = new int[] {x, top.orElseThrow(), z};
                bestSquared = squared;
            }
        }
        final String where = site.minX() + "," + site.level() + "," + site.minZ();
        if (best == null) {
            this.noneUntil.put(site, this.currentTick + RETRY_TICKS);
            this.logger.info("The farm plot at " + where + " has no open water within " + REACH_BLOCKS
                + " blocks in loaded chunks to carry to it by bucket.");
            return Optional.empty();
        }
        this.sources.put(site, best);
        this.logger.info("Water for the farm plot at " + where + " can be carried by bucket from " + best[0] + "," + best[1] + "," + best[2]
            + ", " + Math.round(Math.sqrt(bestSquared)) + " blocks off.");
        return Optional.of(best.clone());
    }

    /**
     * Drops a source a fill failed at.
     *
     * @param site the plot
     * @param x the block filled from
     * @param y its y
     * @param z its z
     * @param code why the fill failed
     * @return whether that block was this plot's far source; false leaves everything as it is
     */
    boolean unreached(final VillagerFarmSites.Site site, final int x, final int y, final int z, final String code) {
        final int[] kept = this.sources.get(site);
        if (kept == null || kept[0] != x || kept[1] != y || kept[2] != z) {
            return false;
        }
        this.sources.remove(site);
        this.avoided.computeIfAbsent(site, ignored -> new ArrayList<>()).add(new long[] {x, z, this.currentTick + UNREACHED_TICKS});
        this.logger.info("The water at " + x + "," + y + "," + z + " could not be filled from for the farm plot at " + site.minX() + ","
            + site.level() + "," + site.minZ() + ": " + code + "; other water is looked for, none within " + UNREACHED_BLOCKS
            + " blocks of it.");
        return true;
    }

    /** Forgets everything; the world is read again. */
    void stop() {
        this.sources.clear();
        this.noneUntil.clear();
        this.avoided.clear();
    }
}
