package ai.epic.villagers.api;

/** Lifecycle of one conversation hold; every state but {@link #ACTIVE} is terminal. */
public enum VillagerEngagementState {
    /** Villagers is withholding routes for the resident. */
    ACTIVE,
    /** The holder released the hold. */
    RELEASED,
    /** The hold reached its tick budget. */
    EXPIRED
}
