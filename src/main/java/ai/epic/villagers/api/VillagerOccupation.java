package ai.epic.villagers.api;

/**
 * What the Villagers runtime is currently doing with a resident, in precedence order: the
 * first matching state wins when several apply. The three reflex states (since Villagers API
 * 1.1) report that Core's survival reflexes have the body; whatever Villagers had asked of it
 * waits until the episode ends.
 */
public enum VillagerOccupation {
    /** No live body is observed for the resident. */
    ABSENT,
    /** Fleeing a threat out of its sight, or waiting unseen afterwards. */
    FLEEING,
    /** A guard closing on and striking a threat. */
    FIGHTING,
    /** Escaping contact harm or fire, or surfacing to breathe. */
    ESCAPING_HARM,
    /**
     * A consumer holds a conversation engagement, or Villagers itself holds a greeting toward a
     * player who right-clicked the resident (since 1.2); Villagers submits no new routes.
     */
    ENGAGED,
    /**
     * Under its own roof, or walking there: out of the rain until the weather clears (since 1.1),
     * or while its village's alarm is up for a raid or a siege (since 1.3).
     */
    SHELTERING,
    /** An on-duty guard walking its cyclic patrol through the village. */
    PATROLLING,
    /**
     * At work: a crop farmer harvesting, gathering, tilling, replanting, or storing its harvest,
     * a forester felling a tree, gathering its logs, replanting the stump, or storing the logs
     * (since 1.1), or a livestock keeper shearing or breeding its herd or storing wool (since
     * 1.2).
     */
    WORKING,
    /** Walking an itinerary of village features, or pausing at one. */
    VISITING,
    /** Walking back to the owned bed at the rhythm's return tick. */
    WALKING_HOME,
    /** In, or standing beside, the owned bed during the sleeping phase. */
    RESTING,
    /** Awake and between activities. */
    IDLE,
    /**
     * On the road between two villages as a travelling trader (since Villagers API 2.15). The
     * resident has no body there unless a player is near ({@link VillagerVisit}); its activity
     * then reports the virtual position Core keeps for it and {@code bodyPresent} false.
     */
    TRAVELLING
}
