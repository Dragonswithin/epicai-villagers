package ai.epic.villagers.runtime;

import ai.epic.villagers.farm.VillagerFarmPlotStore;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.logging.Logger;

/**
 * Keeps how long each farm plot has waited for an item its farmer lacks, and which plots are farmed dry, for
 * {@link VillagerFarmBuilding}, which decides what a wait of a given length means (a channel farmed dry, a plot
 * stepping aside).
 *
 * <p>A wait is counted in server ticks Villagers ran: what earlier runs stored plus this run's ticks since the need
 * was first seen ({@link #waited}). It is stored in {@link VillagerFarmPlotStore} every {@link #STORE_TICKS} and by
 * {@link #stop}, so a restart or a park neither starts it over nor asks a dry plot for water again. Plots are known
 * by the builder's plot key (a village's key with its site, or the village's key while no plot is being worked). At
 * creation the stored waits are loaded, and those of plots no longer to be built are forgotten.
 * A dry plot can still wait for a different material. Its dry flag and elapsed material wait
 * persist together, and ending that material wait keeps the dry flag until the plot is built. A store that fails
 * is logged and the wait goes on in memory. Server-thread only.</p>
 */
final class VillagerFarmPlotWaits {
    /** How often a waiting plot's wait is stored, in ticks. */
    static final long STORE_TICKS = 600L;

    private final VillagerFarmPlotStore store;
    private final Logger logger;
    /** The tick, in this run, each plot's farmer first needed an item it lacks. */
    private final Map<String, Long> needSince = new HashMap<>();
    /** Ticks each plot waited for that item in earlier runs, read from the store. */
    private final Map<String, Long> waitedBefore = new HashMap<>();
    /** The last tick each waiting plot's need was seen, and the last its wait was stored. */
    private final Map<String, Long> needSeen = new HashMap<>();
    private final Map<String, Long> waitStored = new HashMap<>();
    /** Plots farmed dry; stored, so a restart does not make them wait for water again. */
    private final Set<String> dryPlots = new HashSet<>();

    /**
     * Creates the owner and reads the stored waits.
     *
     * @param store the plot file
     * @param unbuilt the plot keys a wait is still kept for; a stored wait of any other is forgotten
     * @param logger plugin logger
     */
    VillagerFarmPlotWaits(final VillagerFarmPlotStore store, final Set<String> unbuilt, final Logger logger) {
        this.store = Objects.requireNonNull(store, "store");
        this.logger = Objects.requireNonNull(logger, "logger");
        try {
            for (Map.Entry<String, VillagerFarmPlotStore.Wait> wait : store.loadWaits().entrySet()) {
                if (!unbuilt.contains(wait.getKey())) {
                    store.forgetWait(wait.getKey());
                    continue;
                }
                if (wait.getValue().dry()) {
                    this.dryPlots.add(wait.getKey());
                }
                if (wait.getValue().waitedTicks() > 0) {
                    this.waitedBefore.put(wait.getKey(), wait.getValue().waitedTicks());
                }
            }
        } catch (IOException failure) {
            logger.warning("Farm plot waits not kept (" + failure.getMessage() + "); plots wait for their items from the start.");
        }
    }

    /** @return whether the plot is farmed dry */
    boolean dry(final String plotKey) {
        return this.dryPlots.contains(plotKey);
    }

    /** Ends a plot's wait and marks it farmed dry, stored. */
    void farmedDry(final String plotKey) {
        this.end(plotKey, false);
        this.dryPlots.add(plotKey);
        this.store(plotKey, 0L);
    }

    /** A built plot waits for nothing more: its wait and its dry mark go, in memory and in the store. */
    void built(final String plotKey) {
        this.end(plotKey, false);
        this.dryPlots.remove(plotKey);
        this.forget(plotKey);
    }

    /** Stores what each waiting plot has waited and forgets this run's clocks; the totals and dry marks stay. */
    void stop() {
        for (Map.Entry<String, Long> waiting : Map.copyOf(this.needSince).entrySet()) {
            final long waited = this.waitedBefore.getOrDefault(waiting.getKey(), 0L)
                + Math.max(0L, this.needSeen.getOrDefault(waiting.getKey(), waiting.getValue()) - waiting.getValue());
            this.waitedBefore.put(waiting.getKey(), waited);
            this.store(waiting.getKey(), waited);
        }
        this.needSince.clear();
        this.needSeen.clear();
        this.waitStored.clear();
    }

    /**
     * How long a plot has waited for an item its farmer lacks, in server ticks Villagers ran: what
     * earlier runs stored plus this run's ticks since the need was first seen. The total is stored
     * every {@link #STORE_TICKS}, and by {@link #stop}, so a restart or a park loses at most
     * that much of it (live 2026-11-11 on the test server: restarted every few minutes, a plot never reached
     * its ten minutes, and its channel was never farmed dry).
     */
    long waited(final String plotKey, final long currentTick) {
        final long since = this.needSince.computeIfAbsent(plotKey, ignored -> currentTick);
        this.needSeen.put(plotKey, currentTick);
        final long waited = this.waitedBefore.getOrDefault(plotKey, 0L) + currentTick - since;
        if (currentTick - this.waitStored.getOrDefault(plotKey, since) >= STORE_TICKS) {
            this.waitStored.put(plotKey, currentTick);
            this.store(plotKey, waited);
        }
        return waited;
    }

    /** Ends a plot's wait: its item came, it was farmed dry, or it stepped aside. */
    void end(final String plotKey, final boolean forget) {
        final boolean stored = this.waitedBefore.remove(plotKey) != null | this.waitStored.remove(plotKey) != null;
        this.needSince.remove(plotKey);
        this.needSeen.remove(plotKey);
        if (forget && stored) {
            if (this.dry(plotKey)) {
                this.store(plotKey, 0L);
            } else {
                this.forget(plotKey);
            }
        }
    }

    private void store(final String plotKey, final long waited) {
        try {
            this.store.saveWait(plotKey, new VillagerFarmPlotStore.Wait(waited, this.dry(plotKey)));
        } catch (IOException failure) {
            this.logger.warning("A farm plot's wait could not be saved: " + failure.getMessage() + ".");
        }
    }

    /** Clears a plot's stored wait or dry mark; what is counted in memory is untouched. */
    void forget(final String plotKey) {
        try {
            this.store.forgetWait(plotKey);
        } catch (IOException failure) {
            this.logger.warning("A farm plot's wait could not be cleared: " + failure.getMessage() + ".");
        }
    }
}
