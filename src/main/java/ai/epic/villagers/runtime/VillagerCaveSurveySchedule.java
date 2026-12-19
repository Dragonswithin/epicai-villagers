package ai.epic.villagers.runtime;

import java.util.LinkedHashSet;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Spreads the loaded-block census of {@link VillagerCaveWebScan} across Paper server ticks.
 * Each callback reads one village's page, then rotates it behind the others. No callback makes
 * a web available, selects a resident, builds protections, or starts work. {@link VillagerCaveCobwebs}
 * adopts the original chunk on its ordinary 100-tick deadline. The host renews this schedule
 * with its complete active village capture and cancels callbacks before rest, parking or shutdown.
 */
final class VillagerCaveSurveySchedule {
    // A vertical column costs 57 block reads. A 24-column page caps a callback at 1,368 block reads
    // and allows six villages to read their 256 columns each within the ordinary 100-tick interval.
    static final int PAGE_COLUMNS = 24;
    private final VillagerCaveWebScan scan;
    private final LinkedHashSet<String> queue = new LinkedHashSet<>();
    private long generation;
    private Runnable cancel;

    VillagerCaveSurveySchedule(VillagerCaveWebScan scan) {
        this.scan = scan;
    }

    /** Starts only interstitial callbacks following this complete, running host pass. */
    void admit(long host, VillagerResidentCapture capture, LongSupplier clock, BooleanSupplier running,
               VillagerSurveySchedule.Later later) {
        suspend();
        if (!capture.complete() || !running.getAsBoolean()) {
            pause();
            return;
        }
        final var villages = capture.villages();
        scan.reconcile(villages);
        queue.removeIf(key -> !scan.pending(key));
        for (String village : villages.keySet()) {
            if (scan.pending(village)) queue.add(village);
        }
        schedule(host, host + 1, clock, running, later);
    }

    private void schedule(long host, long due, LongSupplier clock, BooleanSupplier running, VillagerSurveySchedule.Later later) {
        if (due == host + VillagerSavedTrees.PHASE_OFFSET) due++;
        if (queue.isEmpty() || due >= host + VillagerRuntimeHost.PERIOD_TICKS) return;
        final long scheduled = due;
        final long ticket = generation;
        cancel = later.schedule(scheduled - clock.getAsLong(), () -> {
            if (ticket != generation) return;
            generation++;
            cancel = null;
            if (!running.getAsBoolean()) {
                pause();
                return;
            }
            final long tick = clock.getAsLong();
            if (tick != scheduled) return;
            final String village = queue.removeFirst();
            try {
                if (scan.current(village) && scan.pending(village)) {
                    final var event = new CaveCensusPage();
                    final boolean recording = event.isEnabled();
                    if (recording) event.begin();
                    final var page = scan.readPage(village, PAGE_COLUMNS);
                    if (recording) {
                        event.hostTick = host;
                        event.serverTick = tick;
                        event.village = village;
                        event.blockReads = page.blockReads();
                        event.columns = page.columns();
                        event.chunkComplete = page.chunkComplete();
                        event.commit();
                    }
                    if (scan.pending(village)) queue.add(village);
                }
            } catch (RuntimeException failure) {
                pause();
                throw failure;
            }
            schedule(host, tick + 1, clock, running, later);
        });
    }

    /** Records actual native lookup count and finished horizontal columns while this event is enabled. */
    @jdk.jfr.Name("ai.epic.villagers.CaveCensusPage")
    @jdk.jfr.Label("Village cave census page")
    @jdk.jfr.Enabled(false)
    @jdk.jfr.StackTrace(false)
    static final class CaveCensusPage extends jdk.jfr.Event {
        public long hostTick, serverTick;
        public String village;
        public int blockReads, columns;
        public boolean chunkComplete;
    }

    /** A normal host pass cancels its previous interstitial callback without losing the round-robin position. */
    void suspend() {
        generation++;
        if (cancel != null) cancel.run();
        cancel = null;
    }

    /** Releases private, unadopted pages while retaining established survey results for the same village. */
    void pause() {
        suspend();
        queue.clear();
        scan.pause();
    }

    void clear() {
        suspend();
        queue.clear();
        scan.clear();
    }
}
