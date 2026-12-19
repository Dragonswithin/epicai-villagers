package ai.epic.villagers.api;

/**
 * Why two residents stopped to talk (since Villagers API 2.9): the occasion a consumer may give
 * its dialogue.
 */
public enum VillagerEncounterCause {
    /** They passed close by each other about the village. */
    PASSING,
    /** They met at a gathering place: the meeting well or the village's gather building. */
    AT_FEATURE,
    /** One of them has just handed the other something it needed. */
    HAND_OVER,
    /**
     * One came to buy something it wishes for from the other (since 2.13); the encounter carries
     * the deal they tried ({@link VillagerEncounter#deal()}).
     */
    TRADE
}
