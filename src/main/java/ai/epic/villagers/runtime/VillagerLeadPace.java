package ai.epic.villagers.runtime;

/**
 * Whether a resident leading a player ({@code VillagerRequestAction.Lead}, Villagers API 3.2) walks on, stops for the
 * player or gives up on it, for {@link VillagerRequestRunner}, which carries the answer out through Core (Minds, as
 * director, 2026-11-14: residents that really live and interact; a lead is a go-to that keeps its player with it).
 *
 * <p>While walking, a player more than {@link #BEHIND_BLOCKS} away stops the walk: {@link Step#STOP}. Stopped, a player
 * back within {@link #CAUGHT_UP_BLOCKS} sets it walking again, {@link Step#WALK}; one still behind after
 * {@link #BEHIND_TICKS} of one stop ends the lead, {@link Step#LEFT_BEHIND}; otherwise the resident waits,
 * {@link Step#WAIT}. The gap between the two distances keeps a player who walks at the resident's heels from stopping
 * and starting it every pass; the request's own time limit bounds a lead that stops and starts. A player beyond the
 * runner's leash, or offline, ends a lead before this is asked. Pure.</p>
 */
final class VillagerLeadPace {
    /**
     * How far behind the player may fall before the resident stops for it, in blocks: three times a follower's lag, since
     * a stop ends Core's route and walking on plans a new one (live 2026-11-14: a lead at Hollowmead whose player caught
     * up every five seconds stopped, waited and planned again so often that it came 11 blocks nearer in 40 seconds).
     */
    static final double BEHIND_BLOCKS = 12.0D;
    /** How near the player must come again for the resident to walk on, in blocks. */
    static final double CAUGHT_UP_BLOCKS = 6.0D;
    /** How long one stop waits for a player behind it before the lead ends, in ticks (thirty seconds). */
    static final long BEHIND_TICKS = 600L;

    /** What a leading resident does this pass. */
    enum Step {
        /** Walk on, or start walking again. */
        WALK,
        /** Stop the walk: the player has fallen behind. */
        STOP,
        /** Keep standing for the player. */
        WAIT,
        /** End the lead: the player stayed behind too long. */
        LEFT_BEHIND
    }

    private VillagerLeadPace() {
    }

    /**
     * @param walking whether the resident is walking now
     * @param playerDistance the player's distance from the resident, in blocks
     * @param behindSince the tick the resident stopped for the player, or -1 while it is not stopped
     * @param currentTick the server tick
     * @return what the resident does
     */
    static Step step(final boolean walking, final double playerDistance, final long behindSince, final long currentTick) {
        if (behindSince >= 0L && currentTick - behindSince >= BEHIND_TICKS && playerDistance > CAUGHT_UP_BLOCKS) {
            return Step.LEFT_BEHIND;
        }
        if (walking) {
            return playerDistance > BEHIND_BLOCKS ? Step.STOP : Step.WALK;
        }
        return playerDistance <= CAUGHT_UP_BLOCKS ? Step.WALK : Step.WAIT;
    }
}
