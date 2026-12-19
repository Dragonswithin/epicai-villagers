package ai.epic.villagers.api;

/** What happened to an encounter (since Villagers API 2.9). */
public enum VillagerEncounterEventKind {
    /** Two residents stopped and turned to each other. */
    STARTED,
    /** A consumer extended it ({@link VillagerEncounterService#extend}). */
    EXTENDED,
    /** It ended; the event names why. */
    ENDED,
    /**
     * The deal of a {@link VillagerEncounterCause#TRADE} encounter was decided or became final
     * (since 2.13); the event's encounter carries it. A deal's final outcome is published even
     * after its encounter ended.
     */
    DEAL
}
