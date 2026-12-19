package ai.epic.villagers.runtime;

import ai.epic.core.api.inventory.ItemKey;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Says once a Minecraft day how much of each village's wall is built (the maintainer's bar for version 1, 2026-11-30: "village
 * walls built"; until then nothing reported a wall's progress, and it was counted from the builders' step lines).
 *
 * <p>{@link VillagerWallBuilding} owns the facts and this class the day and the line. The builder reports each block
 * it set ({@link #set}) and calls {@link #tick} every pass; at the first pass with a complete capture in a new day
 * of a village's world, the same dawn {@link VillagerFieldDays} uses, every village in the capture gets one line
 * from the builder's {@link VillagerWallSurvey.Progress}: how many of the cells that take a block are built, how
 * many blocks were set since the last dawn, and how many cells read without their block wait, with the blocks they
 * take, the most wanted first. Cells no builder has read since the wall builder last started (a server start, or
 * the villages' return from a park) are counted apart and not as waiting, since what was read is kept in memory
 * only; a village whose wall is not laid out yet says so. The counter of set blocks is kept in memory too, so the
 * line of the first dawn after a server start is marked as no whole day.
 * {@link VillagerConstruction} creates it and hands it to its wall builder; a wall builder without one, as a proof
 * fixture's, says nothing. Server-thread only.</p>
 */
final class VillagerWallDays {
    private static final long DAY_TICKS = 24_000L;

    private final Logger logger;
    private Function<String, String> labels = village -> village;
    private final Map<String, Integer> set = new HashMap<>();
    private final Map<UUID, Long> day = new HashMap<>();
    private boolean sinceStart = true;

    /** @param logger plugin logger */
    VillagerWallDays(final Logger logger) {
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /** @param labels a village's name beside its key, for the line; the key alone by default */
    void labels(final Function<String, String> labels) {
        this.labels = Objects.requireNonNull(labels, "labels");
    }

    /** @param villageKey the village whose builder just set a block of its wall or of a light post */
    void set(final String villageKey) {
        this.set.merge(villageKey, 1, Integer::sum);
    }

    /**
     * Says each village's line at the first pass of a new day of its world.
     *
     * @param capture the latest capture; an incomplete one is not looked at, so its dawn is taken at the next pass
     * @param progress what the builder knows of a village's wall
     */
    void tick(final VillagerResidentCapture capture, final Function<String, VillagerWallSurvey.Progress> progress) {
        if (!capture.complete()) {
            return;
        }
        final Map<UUID, Boolean> dawned = new HashMap<>();
        boolean any = false;
        for (VillagerResidentCapture.Village village : capture.villages().values()) {
            final long today = Math.floorDiv(village.world().getFullTime(), DAY_TICKS);
            final boolean dawn = dawned.computeIfAbsent(village.world().getUID(), world -> {
                final Long before = this.day.put(world, today);
                return before != null && before != today;
            });
            any |= dawn;
            if (dawn) {
                this.logger.info(line(this.labels.apply(village.key()), progress.apply(village.key()),
                    this.set.getOrDefault(village.key(), 0), this.sinceStart));
            }
        }
        if (any) {
            this.set.clear();
            this.sinceStart = false;
        }
    }

    /** One village's line; see the class notes for what each number counts. */
    static String line(final String label, final VillagerWallSurvey.Progress progress, final int setYesterday, final boolean sinceStart) {
        final int waiting = progress.waiting().values().stream().mapToInt(Integer::intValue).sum();
        final String what = progress.waiting().entrySet().stream()
            .sorted(Map.Entry.<ItemKey, Integer>comparingByValue().reversed().thenComparing(entry -> entry.getKey().value(), Comparator.naturalOrder()))
            .map(entry -> entry.getKey().value() + " x" + entry.getValue()).collect(Collectors.joining(", "));
        return "Wall of village " + label + ": " + progress.built() + " of " + progress.planned() + " cells built, " + setYesterday
            + " set yesterday, " + waiting + " waiting on " + (what.isEmpty() ? "nothing" : what) + "."
            + (progress.laidOut() ? "" : " Its wall is not laid out yet.")
            + (progress.unread() > 0 ? " " + progress.unread() + " cells not read yet." : "")
            + (sinceStart ? " Not a whole day: the server started during it." : "");
    }
}
