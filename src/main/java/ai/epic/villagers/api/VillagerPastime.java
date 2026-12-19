package ai.epic.villagers.api;

/**
 * Something a resident likes to do with its free time (since Villagers API 3.3), one of a fixed list a consumer may name
 * through {@link VillagerRelationsService}. Villagers alone decides when, and whether, a resident does it: only in free
 * time, awake, fed, by day, and inside every bound it keeps for any errand. More pastimes may come in a minor version, so
 * a consumer's switch over this has a default.
 */
public enum VillagerPastime {
    /** Fishing at its village's water, with a rod it carries; a pastime fisher asks for no rod. */
    FISHING,
    /** Tending the growing field; sends the resident nowhere since no one is stood by a field; kept so stored pastimes stay valid. */
    GARDENING,
    /** A walk out across its village to the place farthest from where it stands. */
    WALKING_OUT,
    /** Sitting a while on the bank of its village's water. */
    SITTING_BY_WATER,
    /** Calling on a neighbour of its village and stopping to talk with it. */
    VISITING_NEIGHBOURS
}
