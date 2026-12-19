package ai.epic.villagers.runtime;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * Says why a village's trader does not set out, once per change of reason, for {@link VillagerTravellingTraders}
 * (live 2026-11-29 on the test server: no trader set out in a two-hour window and no line said why: neither village had a
 * merchant, which was said nowhere, and a plan's refusal, asked every
 * {@link VillagerTravellingTraders#START_PERIOD_TICKS} of a village that has one, was thrown away).
 *
 * <p>The owner decides the reason at each look and hands it over as a kind and a sentence ({@link #say}): the kind
 * is a short stable code (no trader, a trip made too lately, the hour, nothing to carry, nothing wanted and so on;
 * the plan's are {@link VillagerTraderPlanner.Plan#reason}), the sentence what an operator reads, whose distances and
 * goods change from look to look. A line is written only when a village's kind differs from the one last said for
 * it, never every look. {@link #forget} drops a village's last kind when its trader sets out, so the reason it stays
 * at home afterwards is said anew; {@link #retain} drops villages no longer observed. The lines go to the plugin's own
 * logger ({@link VillagerActivityLogger#plain}): the first is written at a start, before an operator could have
 * switched activity lines on. Memory only, so every reason is said once more after a restart or a park
 * ({@link #stop}). Server-thread only.</p>
 */
final class VillagerTraderWaits {
    private final Function<String, String> labels;
    private final Logger logger;
    /** The kind of reason last said for each village, by village key. */
    private final Map<String, String> said = new HashMap<>();

    /**
     * @param labels a village's name beside its key, for the lines
     * @param logger the owner's logger; the lines are written to the plugin's own behind it
     */
    VillagerTraderWaits(final Function<String, String> labels, final Logger logger) {
        this.labels = Objects.requireNonNull(labels, "labels");
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Writes a village's reason when its kind differs from the one last said for that village.
     *
     * @param villageKey the village whose trader stays at home
     * @param kind the kind of reason, a short stable code
     * @param why the reason as a sentence, ending in a full stop
     */
    void say(final String villageKey, final String kind, final String why) {
        if (!Objects.requireNonNull(kind, "kind").equals(this.said.put(villageKey, kind))) {
            VillagerActivityLogger.plain(this.logger).info("No trader sets out from " + this.labels.apply(villageKey) + ": " + why);
        }
    }

    /** @param villageKey a village whose trader set out or is away, whose next reason is said anew */
    void forget(final String villageKey) {
        this.said.remove(villageKey);
    }

    /** @param villageKeys the villages observed now; what was said of any other is forgotten */
    void retain(final Collection<String> villageKeys) {
        this.said.keySet().retainAll(villageKeys);
    }

    /** Forgets what was said, for a server stop or a park. */
    void stop() {
        this.said.clear();
    }
}
