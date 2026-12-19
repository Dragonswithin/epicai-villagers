package ai.epic.villagers.runtime;

import java.util.Objects;
import java.util.logging.Logger;

/**
 * Decides when the villages rest because no player is online, and when they wake again.
 *
 * <p>with no player online, 47 the test server residents kept working around the clock on
 * {@code CORE_TICKETS} residency and held about three cores of Core's route planners. Once the
 * server has had no player for {@link #REST_AFTER_TICKS}, or at once when the first pass after a start finds
 * nobody online (live 2026-11-13: a resident was sent swimming home in the minute after a restart on an empty
 * server, the villages then went to rest, and she drowned with nobody asking again), {@link VillagerRuntimeHost} runs only
 * reconciliation each pass, with residents' hunger paused
 * ({@link VillagerResidentReconciler#pauseHunger}): no coordinator starts a walk, step or session,
 * surveys and population fill pause. Already recorded replacement debts can be settled at dawn. Residents in bed stay there, and every coordinator keeps its state, so the first pass after a player
 * joins carries on where the villages stopped. Residents keep their bodies and residency. At the rest's first pass the
 * host ends every walk under way ("End all walks at rest", after Firholt's Elena walked unsupervised
 * through a rest on the test server): guards' patrols (Minds, 2026-11-13: guards walked laps all night toward posts whose chunks
 * had unloaded) and, through {@link VillagerRestWalkEnd}, every other walk but a sleeper's, a swimmer's or a traveller's;
 * each owner gives its work again at the wake, where the residents' first walks are spread over some seconds
 * ({@link #woke}, {@link VillagerWakeStagger}). The delay keeps a quick relog from stopping and restarting work; a start has no relog to wait out. Each change is logged
 * to the plugin's logger. Bukkit-free; the host passes the online player count each pass, on the
 * server thread.</p>
 */
final class VillagerEmptyServerRest {
    /** How long the server must have had no player before the villages rest: one minute. */
    static final long REST_AFTER_TICKS = 1_200L;

    /** What one update changed. */
    enum Change {
        /** Nothing changed. */
        NONE,
        /** The villages rest from this pass on. */
        RESTING,
        /** A player is online again and the villages carry on. */
        AWAKE
    }

    private final Logger logger;
    private long emptySince = Long.MIN_VALUE;
    private boolean resting;
    /** Whether the villages began to rest in the last pass. */
    private boolean began;
    /** Whether the last pass was the first the villages carry on in, after a rest or a start. */
    private boolean woke;
    /** Whether a pass has run since the start. */
    private boolean started;
    /** Whether the rest now running began at the start, for its line. */
    private boolean fromStart;

    /** @param logger the plugin's logger, told when the villages start and stop resting */
    VillagerEmptyServerRest(final Logger logger) {
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Updates the rest for this pass and logs a change.
     *
     * @param currentTick the server tick of this pass
     * @param onlinePlayers players online now
     * @return whether the villages rest in this pass
     */
    boolean restsThisPass(final long currentTick, final int onlinePlayers) {
        final boolean first = !this.started;
        final Change change = this.update(currentTick, onlinePlayers);
        this.began = change == Change.RESTING;
        this.woke = change == Change.AWAKE || first && !this.resting;
        switch (change) {
            case RESTING -> this.logger.info(this.fromStart ? "No player is online at the start: the villages rest until one joins."
                : "No player has been online for " + REST_AFTER_TICKS / 20L + " s: the villages rest until one joins.");
            case AWAKE -> this.logger.info("A player is online: the villages carry on.");
            case NONE -> { }
        }
        return this.resting;
    }

    /** @return whether the villages began to rest in the last pass, the pass at which a rest ends the guards' patrols */
    boolean began() {
        return this.began;
    }

    /**
     * @return whether the last pass was the first the villages carry on in, after a rest or at a start with a player
     *     online: the pass at which the residents' first walks are spread out ({@link VillagerWakeStagger})
     */
    boolean woke() {
        return this.woke;
    }

    /**
     * @param currentTick the server tick of this pass
     * @param onlinePlayers players online now
     * @return what changed in this pass
     */
    Change update(final long currentTick, final int onlinePlayers) {
        final boolean first = !this.started;
        this.started = true;
        if (first && onlinePlayers == 0) {
            // A start on an empty server has no relog to wait out: nothing is begun in the minute after a restart.
            this.emptySince = currentTick;
            this.resting = true;
            this.fromStart = true;
            return Change.RESTING;
        }
        if (onlinePlayers > 0) {
            this.emptySince = Long.MIN_VALUE;
            if (this.resting) {
                this.resting = false;
                this.fromStart = false;
                return Change.AWAKE;
            }
            return Change.NONE;
        }
        if (this.emptySince == Long.MIN_VALUE) {
            this.emptySince = currentTick;
        }
        if (!this.resting && currentTick - this.emptySince >= REST_AFTER_TICKS) {
            this.resting = true;
            return Change.RESTING;
        }
        return Change.NONE;
    }

    /** @return whether the villages rest now */
    boolean resting() {
        return this.resting;
    }
}
