package ai.epic.villagers.runtime;

import ai.epic.core.api.actor.ActorId;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Predicate;
import java.util.logging.Logger;

/**
 * Spreads the residents' first walks after the villages wake over some seconds, food work first
 * (Minds, 2026-11-13, as director: Core read planner-load 6 to 8 of 12 and busy or saturated leg
 * pressure for the walks asked in the first second after a player joined, with sixty residents
 * planning at once, so that a window was still loading when an attempt concluded).
 *
 * <p>{@link VillagerRuntimeHost} calls {@link #wake} at the first pass the villages carry on, after a
 * rest or a start ({@code VillagerEmptyServerRest#woke}). Each resident of that pass's capture gets
 * its turn {@link #GAP_TICKS} after the one before it: those at food work first (a farmer, or one
 * whose wishes name food it needs; the host's predicate), then the rest, each group in a fixed order
 * by actor id. Until its turn a resident is in {@link #waiting}, which the host gives every owner
 * of errands, work and routine walks as busy, its way out of a pit, leaves or a perch included.
 * Raid duty, the door barricade, eating, Minds' requests, holds and encounters, and travelling
 * traders are not held: they are few or must not wait. A resident first seen after the wake, such as a replacement, has no turn to
 * wait for. A rest that begins forgets every turn ({@link #stop}). State lives in memory;
 * server-thread only.</p>
 */
final class VillagerWakeStagger {
    /** Ticks between two residents' first turns after a wake: five a second, so sixty are under way in twelve seconds. */
    static final long GAP_TICKS = 4L;

    private final Logger logger;
    /** The tick each resident's turn comes, until it has come. */
    private final Map<ActorId, Long> turns = new HashMap<>();

    /** @param logger told once a wake's turns are given */
    VillagerWakeStagger(final Logger logger) {
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Gives every resident its turn, replacing any wake still under way.
     *
     * @param currentTick the tick of the first pass the villages carry on
     * @param residents the residents of that pass
     * @param foodWork whether a resident is at food work, whose turn comes first
     */
    void wake(final long currentTick, final List<VillagerResidentView> residents, final Predicate<VillagerResidentView> foodWork) {
        this.turns.clear();
        final List<VillagerResidentView> order = residents.stream()
            .sorted(Comparator.comparing((VillagerResidentView view) -> !foodWork.test(view))
                .thenComparing(view -> view.actorId().value().toString()))
            .toList();
        long turn = currentTick;
        for (VillagerResidentView view : order) {
            this.turns.put(view.actorId(), turn);
            turn += GAP_TICKS;
        }
        if (!order.isEmpty()) {
            this.logger.info("The villages wake: " + order.size() + " residents take their first walks over "
                + (order.size() - 1) * GAP_TICKS / 20L + " s, the " + order.stream().filter(foodWork).count() + " at food work first.");
        }
    }

    /**
     * @param currentTick server tick
     * @return residents whose turn after the wake has not come yet, whom no owner of errands, work or routine walks takes
     */
    Set<ActorId> waiting(final long currentTick) {
        this.turns.values().removeIf(turn -> turn <= currentTick);
        return Set.copyOf(this.turns.keySet());
    }

    /**
     * Reads one resident's turn, forgetting none that has come.
     *
     * @param actorId a resident
     * @param currentTick server tick
     * @return ticks until its turn, empty once it has come
     */
    OptionalLong turnIn(final ActorId actorId, final long currentTick) {
        final Long turn = this.turns.get(actorId);
        return turn == null || turn <= currentTick ? OptionalLong.empty() : OptionalLong.of(turn - currentTick);
    }

    /** Forgets every turn. */
    void stop() {
        this.turns.clear();
    }
}
