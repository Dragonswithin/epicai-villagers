package ai.epic.villagers.api;

/** How much a resident cares about a wish (since Villagers API 2.1). */
public enum VillagerWishKind {
    /** The resident cannot do its work, defend, or stay fed without it. */
    NEED,
    /** The resident would do better with it, but manages without. */
    WANT
}
