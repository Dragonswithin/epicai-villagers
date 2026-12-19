package ai.epic.villagers.api;

/**
 * What a resident is hired to do for a player (since Villagers API 3.6), in a {@link VillagerRequestAction.Hire}.
 */
public enum VillagerHireWork {
    /** Follow the player and fight hostile mobs near it, as {@link VillagerRequestKind#DEFEND}; a guard or an armed resident. */
    GUARD,
    /** Follow the player and carry what it hands over, handed back at the end; anyone. */
    PORTER
}
