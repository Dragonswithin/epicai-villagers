package ai.epic.villagers.tools;

import ai.epic.villagers.population.VillagerResidentParking;
import ai.epic.villagers.runtime.VillagerPassStatus;
import ai.epic.villagers.runtime.VillagerRuntimeReads;
import java.util.Optional;

/**
 * Whether residents are directed now, in one word with its reason, so that every answer of the AI tools can say why a
 * village stands still. Read from the parking owner and {@link VillagerRuntimeReads} on the server thread; pure otherwise.
 *
 * @param word {@code working}, or what keeps the behaviours from running: {@code not_running}, {@code parked},
 *     {@code restoring}, {@code starting}, {@code failing} or {@code resting}
 * @param why the reason in one sentence, with what ends the state
 */
record RuntimeState(String word, String why) {
    /** A pass is due every 10 ticks, so one this old means that they no longer begin. */
    private static final long LATE_TICKS = 200L;

    /**
     * @param owners the owners to read
     * @return the state now
     */
    static RuntimeState of(final VillageToolOwners owners) {
        final Optional<VillagerRuntimeReads> runtime = owners.runtime().get();
        if (runtime.isEmpty()) {
            return new RuntimeState("not_running", "The Villagers runtime is not running, so nobody is directed.");
        }
        final VillagerResidentParking.State parking = owners.parking().state();
        if (parking != VillagerResidentParking.State.ACTIVE) {
            return parking == VillagerResidentParking.State.PARKED
                ? new RuntimeState("parked", "An operator parked the residents: they are out of Core until /epicaivillagers unpark.")
                : new RuntimeState("restoring", "Parked residents are being put back into Core; " + owners.parking().restoringCount()
                    + " of them are on their way now.");
        }
        final VillagerPassStatus passes = runtime.orElseThrow().passes();
        if (passes.beganTicksAgo().isEmpty()) {
            return new RuntimeState("starting", "No pass has begun since the plugin was enabled; the first comes within seconds.");
        }
        final long began = passes.beganTicksAgo().getAsLong();
        if (!passes.lastPassEndedWell() || began > LATE_TICKS) {
            return new RuntimeState("failing", "The last pass began " + began + " ticks ago and "
                + (passes.lastPassEndedWell() ? "none has begun since" : "did not run through") + "; " + passes.failed()
                + " failed since the start. The server log has the reason, and the next pass tries again.");
        }
        return runtime.orElseThrow().resting()
            ? new RuntimeState("resting", "No player is online, so no work, walk or visit begins until one joins.")
            : new RuntimeState("working", "The behaviour passes run.");
    }

    /** @return whether residents are directed now */
    boolean working() {
        return "working".equals(this.word);
    }
}
