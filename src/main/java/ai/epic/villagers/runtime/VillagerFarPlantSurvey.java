package ai.epic.villagers.runtime;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.bukkit.World;

/**
 * Scans loaded columns for one of the ordinary gatherers' requested distant plant searches.
 * The host calls {@link #request} only after nearby plants did not meet actual demand. Between
 * host passes the server thread reads bounded pages in original column order. No callback chooses
 * a resident or drives a world action. Only a complete result for the same village and world is
 * returned to {@link VillagerPlantGathering}, which checks the current nearest ready plant and
 * resident again on its ordinary work pass. Parking, rest and shutdown discard unfinished reads.
 */
final class VillagerFarPlantSurvey {
    static final int PAGE_COLUMNS = 512;
    private static final int WIDTH = VillagerPlantGathering.FAR_RADIUS_BLOCKS * 2 + 1;
    static final int TOTAL_COLUMNS = WIDTH * WIDTH;
    // Leave the host tick and the existing saved-woods slot free.
    private static final long LAST_OFFSET = VillagerSavedTrees.PHASE_OFFSET - 1;

    /** One contiguous page of the ordinary loaded-only Paper heightmap search. */
    @FunctionalInterface
    interface Columns {
        void read(World world, int x, int z, int radius, int start, int end,
                  Set<String> blocks, List<VillagerPlantGathering.Spot> found);
    }

    /** One actual gathering demand per village and plant kind. */
    private record Key(String village, VillagerPlantGathering.Plant plant) {}

    /** Partial results stay private until the final column. The queue owns these coordinates and world identity. */
    private static final class Scan {
        final World world;
        final int x, z;
        final long requested;
        final List<VillagerPlantGathering.Spot> found = new ArrayList<>();
        int next;

        Scan(VillagerResidentCapture.Village village, long tick) {
            this.world = village.world();
            this.x = village.center().getBlockX();
            this.z = village.center().getBlockZ();
            this.requested = tick;
        }

        boolean current(VillagerResidentCapture.Village village, long tick) {
            return village != null && village.world() == world && village.center().getBlockX() == x
                && village.center().getBlockZ() == z && tick >= requested
                && tick - requested < VillagerPlantGathering.FAR_REFRESH_TICKS;
        }
    }

    private final Map<Key, Scan> queued = new LinkedHashMap<>();
    private final Map<Key, Scan> completed = new HashMap<>();
    private final Columns columns;
    private final Predicate<World> currentWorld;
    private long generation;
    private Runnable cancel;

    VillagerFarPlantSurvey(Columns columns, Predicate<World> currentWorld) {
        this.columns = columns;
        this.currentWorld = currentWorld;
    }

    Optional<List<VillagerPlantGathering.Spot>> request(VillagerPlantGathering.Plant plant,
                                                       VillagerResidentCapture.Village village, long tick) {
        var key = new Key(village.key(), plant);
        var ready = completed.remove(key);
        if (!currentWorld.test(village.world())) {
            queued.remove(key);
            return Optional.empty();
        }
        if (ready != null && ready.current(village, tick)) return Optional.of(List.copyOf(ready.found));
        var old = queued.get(key);
        if (old == null || !old.current(village, tick)) queued.put(key, new Scan(village, tick));
        return Optional.empty();
    }

    /** Renew a bounded sequence of callbacks only after an ordinary active host pass. */
    void schedule(long host, VillagerResidentCapture capture, Set<String> alarmed, LongSupplier now,
                  BooleanSupplier running, VillagerSurveySchedule.Later later) {
        suspend();
        if (queued.isEmpty() && completed.isEmpty()) return;
        if (!capture.complete() || !running.getAsBoolean()) {
            clear();
            return;
        }
        var villages = capture.villages();
        Predicate<Map.Entry<Key, Scan>> stale = entry ->
            alarmed.contains(entry.getKey().village()) || !entry.getValue().current(villages.get(entry.getKey().village()), host);
        queued.entrySet().removeIf(stale);
        completed.entrySet().removeIf(stale);
        if (!queued.isEmpty()) schedulePage(host, host + 1, generation, now, running, later);
    }

    private void schedulePage(long host, long due, long admitted, LongSupplier now,
                              BooleanSupplier running, VillagerSurveySchedule.Later later) {
        cancel = later.schedule(due - now.getAsLong(), () -> {
            if (admitted != generation) return;
            generation++;
            cancel = null;
            long tick = now.getAsLong();
            if (!running.getAsBoolean()) {
                clear();
                return;
            }
            if (tick < due || tick > host + LAST_OFFSET || queued.isEmpty()) return;
            var first = queued.entrySet().iterator().next();
            var scan = first.getValue();
            if (!currentWorld.test(scan.world)) {
                queued.remove(first.getKey());
            } else {
                int end = Math.min(scan.next + PAGE_COLUMNS, TOTAL_COLUMNS);
                try {
                    columns.read(scan.world, scan.x, scan.z, VillagerPlantGathering.FAR_RADIUS_BLOCKS,
                        scan.next, end, first.getKey().plant().blocks(), scan.found);
                } catch (RuntimeException failure) {
                    queued.remove(first.getKey());
                    throw failure;
                }
                var event = new FarPlantSurvey();
                if (event.isEnabled()) {
                    event.hostTick = host;
                    event.serverTick = tick;
                    event.village = first.getKey().village();
                    event.plant = first.getKey().plant().name();
                    event.columns = end - scan.next;
                    event.complete = end == TOTAL_COLUMNS;
                    event.commit();
                }
                scan.next = end;
                if (end == TOTAL_COLUMNS) {
                    completed.put(first.getKey(), scan);
                    queued.remove(first.getKey());
                }
            }
            if (!queued.isEmpty() && tick < host + LAST_OFFSET) {
                schedulePage(host, tick + 1, generation, now, running, later);
            }
        });
    }

    /** Records the actual square-coordinate slots traversed in a single explicitly enabled native event. */
    @jdk.jfr.Name("ai.epic.villagers.FarPlantSurvey")
    @jdk.jfr.Label("Villager distant plant survey page")
    @jdk.jfr.Enabled(false)
    @jdk.jfr.StackTrace(false)
    static final class FarPlantSurvey extends jdk.jfr.Event {
        public long hostTick, serverTick;
        public String village, plant;
        public int columns;
        public boolean complete;
    }

    void suspend() {
        generation++;
        if (cancel != null) cancel.run();
        cancel = null;
    }

    void clear() {
        suspend();
        queued.clear();
        completed.clear();
    }
}
