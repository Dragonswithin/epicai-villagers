package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.logging.Logger;

/**
 * Which of a village's bakers a resident's food need waits on while other work drives them, so that field work and the
 * farm plot let them go to the table (Minds, as director, 2026-11-15: at the 775 village four residents carried two food
 * each for thirty waking minutes while 120 to 145 wheat lay in its chests; its one baker was its only farmer, and the field
 * sessions and the plot took her between every two looks of the crafters, so no bread order was ever taken).
 *
 * <p>{@link VillagerCrafting} fills it at each of its looks: a baker (a baker by role or a farmer baking as one) with no
 * order, awake, of a village not alarmed and kept only by another owner, is owed when a resident of its village has a food
 * need it would take now with the wheat at hand, or one its own spare food covers, which the hand-overs give only from a
 * free giver ({@link #owe}; live 2026-11-15: 775's baker carried food to spare for three neighbours for half an hour while
 * field work drove her). Each home replaces its own observations on its look ({@link #looked}),
 * so a baker leaves it once it has taken its order or the need is gone. One already holding an order for a resident's food
 * is owed until that order ends, so field work does not take it between the steps of the order ({@link #owedIds}). The
 * host passes the set as busy to field work, forest work, the farm plot, leisure and the village stroll; it ends no work
 * already running, so the baker finishes its session or step first. A line says when a baker is first owed.</p>
 *
 * <p>A baker found free whose own spare food covers a neighbour's need is held owed too ({@link #hold}), so that the
 * hand-overs, which look every two seconds and before the crafters, find it still free (live 2026-11-15, 09:14-09:44:
 * 775's Estelle was let go 34 times with twelve loaves to spare for three guards who carried none, and each time field
 * work took her again in the same pass, before a hand-over looked; no hand-over started). A hold lasts
 * {@link #HOLD_TICKS} at most: a hand-over that has not started by then is not coming, the baker goes back to its work
 * with a line saying so, and is not held again for {@link #REST_TICKS}. Server-thread only.</p>
 */
final class VillagerBakersOwed {
    private final Logger logger;
    /** How long a free baker is held for a hand-over of its spare food: fifteen of the hand-overs' looks, 30 s. */
    static final long HOLD_TICKS = 600L;
    /** How long a baker whose hold ran out goes back to its work before it is held again: one minute. */
    static final long REST_TICKS = 1_200L;

    private final Set<ActorId> looking = new HashSet<>();
    private Set<ActorId> owed = Set.of();
    /** When each baker held free for a hand-over was first held, while it stays held. */
    private final Map<ActorId, Long> heldSince = new HashMap<>();
    /** Bakers whose hold ran out, and until when none is held again. */
    private final Map<ActorId, Long> restUntil = new HashMap<>();

    /** @param logger the activity log, for the line of a baker first owed */
    VillagerBakersOwed(final Logger logger) {
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Records in the look under way that a food need waits on this baker.
     *
     * @param baker the baker
     * @param bakerName its name, for the line
     * @param receiverName whose need waits, for the line
     * @param drivenBy what drives the baker now, for the line
     * @param why what lets the baker serve it: the wheat at hand, or its own spare food for a hand-over
     */
    void owe(final ActorId baker, final String bakerName, final String receiverName, final String drivenBy, final String why) {
        if (this.looking.add(baker) && !this.owed.contains(baker)) {
            // Worded so it is not read as an end of what drives the baker: this line ends nothing; field work and the plot let
            // the baker go when their step ends, and a talk only when it ends (Minds read "let go from engaged" as a talk ended
            // for a neighbour's hunger, 2026-11-15).
            this.logger.info("Baker " + bakerName + " serves " + receiverName + ", who needs food (" + why + "), when it is free of "
                + drivenBy + ".");
        }
    }

    /**
     * Holds a free baker, in the look under way, for the hand-over of its spare food to a neighbour that needs it, for
     * {@link #HOLD_TICKS} at most.
     *
     * @param baker the baker, free now
     * @param bakerName its name, for the line when the hold runs out
     * @param receiverName whose need its spare food covers, for that line
     * @param currentTick server tick
     */
    void hold(final ActorId baker, final String bakerName, final String receiverName, final long currentTick) {
        if (currentTick < this.restUntil.getOrDefault(baker, Long.MIN_VALUE)) {
            return;
        }
        final long since = this.heldSince.computeIfAbsent(baker, key -> currentTick);
        if (currentTick - since < HOLD_TICKS) {
            this.looking.add(baker);
            return;
        }
        this.heldSince.remove(baker);
        this.restUntil.put(baker, currentTick + REST_TICKS);
        this.logger.info("Baker " + bakerName + " stood free " + HOLD_TICKS / 20L + " s with food to spare for " + receiverName
            + " and no hand-over started; it goes back to its work for " + REST_TICKS / 20L + " s.");
    }

    /** Drops disappeared identities and current safety vetoes, including between a home's appointments. */
    void retain(Predicate<ActorId> current, Predicate<ActorId> eligible) {
        if (!owed.isEmpty() && owed.stream().anyMatch(actor -> !current.test(actor) || !eligible.test(actor))) {
            var kept = new HashSet<>(owed);
            kept.removeIf(actor -> !current.test(actor) || !eligible.test(actor));
            owed = Set.copyOf(kept);
        }
        heldSince.keySet().removeIf(actor -> !current.test(actor) || !eligible.test(actor));
        restUntil.keySet().removeIf(actor -> !current.test(actor));
    }

    /** Only the inspected homes replace their votes. Other current homes keep their last genuine observations. */
    void looked(Predicate<ActorId> otherHome) {
        for (ActorId actor : owed) {
            if (otherHome.test(actor)) looking.add(actor);
        }
        owed = Set.copyOf(looking);
        heldSince.keySet().retainAll(looking);
        looking.clear();
    }

    void clear() {
        owed = Set.of();
        looking.clear();
        heldSince.clear();
        restUntil.clear();
    }

    /**
     * @param needOrders bakers holding an order for a resident's food now
     * @return the bakers field work, forest work and the farm plot are to leave free
     */
    Set<ActorId> owedIds(final Set<ActorId> needOrders) {
        if (needOrders.isEmpty()) {
            return this.owed;
        }
        final Set<ActorId> all = new HashSet<>(this.owed);
        all.addAll(needOrders);
        return Set.copyOf(all);
    }
}
