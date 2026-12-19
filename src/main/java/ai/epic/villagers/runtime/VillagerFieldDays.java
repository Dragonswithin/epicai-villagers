package ai.epic.villagers.runtime;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.logging.Logger;
import org.bukkit.World;
import org.bukkit.block.data.Ageable;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Farmland;

/**
 * Says once a Minecraft day what each village's fields were and gave, so that a field on dry
 * farmland can be measured against a watered one (Minds, 2026-11-12: a village with no bucket farms
 * dry; whether sixteen cells a resident then feed it is to be judged from these lines).
 *
 * <p>The owners report as they work: {@code VillagerFarmWorkCoordinator} the cells a session
 * harvested, tilled and sowed ({@link #worked}; a session tills only field cells that turned back to
 * dirt or were trampled, which is the loss a dry field is expected to show), and
 * {@code VillagerCrafting} each loaf baked ({@link #baked}). The host reports every pass in which
 * the villages did not run, resting for an empty server or parked ({@link #idle}). At the first
 * pass of a new day of a village's world ({@link #tick}) every village gets one line, a village
 * with no field cell too (Minds, 2026-11-12: the village a player lives in had a plot under
 * construction and no line): its cells; how many of them lie on moist and how many on dry farmland,
 * and how many could not be read because their chunk is not loaded ({@link Cells}, the game's own
 * answer, so natural water counts as a built channel does; a read cell that is no farmland now is
 * none of the three); how many carry a crop at that dawn and how many of those are ripe, so that
 * "no seed", "still growing" and "ripe and nobody came" can be told apart; the day's sowing,
 * harvest, tills and loaves; its residents; its plots and how many of them are built
 * ({@code VillagerFarmBuilding.plotCounts}; an unbuilt plot's soil is no field cell yet); and a note
 * when the day cannot be trusted. Counters are kept in memory only, so a restart loses the day so
 * far, and the line of the first dawn after a start says so. Server-thread only.</p>
 */
public final class VillagerFieldDays {
    private static final long DAY_TICKS = 24_000L;

    /**
     * What a field cell is at a dawn.
     *
     * @param farmland whether the block is farmland now
     * @param moist whether that farmland is moist
     * @param planted whether a crop stands on it
     * @param ripe whether that crop is fully grown
     */
    public record Seen(boolean farmland, boolean moist, boolean planted, boolean ripe) {
    }

    /** Reads a field cell, replaceable in tests. */
    @FunctionalInterface
    public interface Cells {
        /** @return the cell as it is now; empty when its chunk is not loaded */
        Optional<Seen> read(World world, VillagerFarmCell cell);
    }

    /** @return the reader over Paper's block data, which loads no chunk; a crop is any block with an age on the cell */
    public static Cells paper() {
        return (world, cell) -> {
            if (!world.isChunkLoaded(cell.x() >> 4, cell.z() >> 4)) {
                return Optional.empty();
            }
            final BlockData soil = world.getBlockAt(cell.x(), cell.y(), cell.z()).getBlockData();
            final BlockData above = world.getBlockAt(cell.x(), cell.y() + 1, cell.z()).getBlockData();
            final boolean planted = soil instanceof Farmland && above instanceof Ageable;
            return Optional.of(new Seen(soil instanceof Farmland, soil instanceof Farmland farmland && farmland.getMoisture() > 0,
                planted, planted && ((Ageable) above).getAge() >= ((Ageable) above).getMaximumAge()));
        };
    }

    private static final int HARVESTED = 0;
    private static final int TILLED = 1;
    private static final int LOAVES = 2;
    private static final int SOWN = 3;

    private final Function<String, List<VillagerFarmCell>> fields;
    private final Cells cells;
    private final Function<String, int[]> plots;
    private final Function<String, String> labels;
    private final Logger logger;
    private final Map<String, int[]> counts = new HashMap<>();
    private final Map<java.util.UUID, Long> day = new HashMap<>();
    private long idlePasses;
    private long passes;
    private boolean sinceStart = true;

    /**
     * Creates the owner.
     *
     * @param fields a village's field cells
     * @param cells reads a cell
     * @param plots a village's plots and how many of them are built, in that order
     * @param labels a village's name beside its key, for the line
     * @param logger plugin logger
     */
    public VillagerFieldDays(
        final Function<String, List<VillagerFarmCell>> fields, final Cells cells, final Function<String, int[]> plots,
        final Function<String, String> labels, final Logger logger
    ) {
        this.fields = Objects.requireNonNull(fields, "fields");
        this.cells = Objects.requireNonNull(cells, "cells");
        this.plots = Objects.requireNonNull(plots, "plots");
        this.labels = Objects.requireNonNull(labels, "labels");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * @param villageKey the village a farm session ended in
     * @param harvested cells it harvested
     * @param tilled cells it tilled again
     * @param sown cells it planted
     */
    public void worked(final String villageKey, final int harvested, final int tilled, final int sown) {
        final int[] count = this.counts.computeIfAbsent(villageKey, ignored -> new int[4]);
        count[HARVESTED] += harvested;
        count[TILLED] += tilled;
        count[SOWN] += sown;
    }

    /**
     * @param villageKey the village whose baker or baking farmer made bread
     * @param loaves how many
     */
    public void baked(final String villageKey, final int loaves) {
        this.counts.computeIfAbsent(villageKey, ignored -> new int[4])[LOAVES] += loaves;
    }

    /** Counts a host pass in which the villages did not run: resting for an empty server, or parked. */
    public void idle() {
        this.idlePasses++;
        this.passes++;
    }

    /**
     * Counts a running pass and, at the first of a new day of a village's world, says each village's line.
     *
     * @param capture the latest capture
     */
    public void tick(final VillagerResidentCapture capture) {
        this.passes++;
        final Map<java.util.UUID, Boolean> dawned = new HashMap<>();
        boolean any = false;
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final long today = Math.floorDiv(village.world().getFullTime(), DAY_TICKS);
            final boolean dawn = dawned.computeIfAbsent(village.world().getUID(), world -> {
                final Long before = this.day.put(world, today);
                return before != null && before != today;
            });
            any |= dawn;
            if (!dawn) {
                continue;
            }
            final List<VillagerFarmCell> field = this.fields.apply(village.key());
            int wet = 0;
            int dry = 0;
            int unread = 0;
            int planted = 0;
            int ripe = 0;
            for (VillagerFarmCell cell : field) {
                final Optional<Seen> seen = this.cells.read(village.world(), cell);
                if (seen.isEmpty()) {
                    unread++;
                    continue;
                }
                wet += seen.orElseThrow().farmland() && seen.orElseThrow().moist() ? 1 : 0;
                dry += seen.orElseThrow().farmland() && !seen.orElseThrow().moist() ? 1 : 0;
                planted += seen.orElseThrow().planted() ? 1 : 0;
                ripe += seen.orElseThrow().ripe() ? 1 : 0;
            }
            final int[] count = this.counts.getOrDefault(village.key(), new int[4]);
            final int[] plotCounts = this.plots.apply(village.key());
            final long residents = capture.residents().stream().filter(view -> view.villageKey().equals(village.key())).count();
            final String doubt = this.sinceStart ? " Not a whole day: the server started during it."
                : this.idlePasses * 10L >= this.passes ? " Not a whole day: the villages rested or were parked for " + this.idlePasses * 100L / Math.max(1L, this.passes)
                    + "% of it." : "";
            this.logger.info("Fields of village " + this.labels.apply(village.key()) + " yesterday: " + field.size() + " cells (" + wet + " wet, "
                + dry + " dry, " + unread + " not read), " + planted + " planted, " + ripe + " ripe, " + count[SOWN] + " sown, "
                + count[HARVESTED] + " harvested, " + count[TILLED] + " tilled again, " + count[LOAVES] + " loaves baked, " + residents
                + " residents, " + plotCounts[1] + " of " + plotCounts[0] + " plots built." + doubt);
        }
        if (any) {
            this.counts.clear();
            this.idlePasses = 0L;
            this.passes = 0L;
            this.sinceStart = false;
        }
    }
}
