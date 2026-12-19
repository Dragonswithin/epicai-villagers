package ai.epic.villagers.api;

/**
 * Where a resident is in its Villagers-owned day; Core knows nothing of these phases. Public
 * through {@link VillagerResidentActivity#phase}.
 */
public enum VillagerDailyPhase {
    /** Awake and available for work, patrol, or feature visits. */
    ACTIVE,
    /** Walking back to the owned bed; no new visits are admitted. */
    RETURNING_HOME,
    /** In, or standing beside, the owned bed until the wake tick. */
    SLEEPING
}
