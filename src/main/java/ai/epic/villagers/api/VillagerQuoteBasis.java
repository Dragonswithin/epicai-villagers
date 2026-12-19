package ai.epic.villagers.api;

/**
 * How a resident values one line of a priced exchange (since Villagers API 2.11), in EpicAI-Core's economy unit (one
 * diamond at base), from Core's catalog per item (since 2.20; before, Villagers' own trade catalog). The factors named
 * below are Core's settings ({@code economy.factors.villagers.*}); the numbers given are their shipped defaults.
 */
public enum VillagerQuoteBasis {
    /** Core's value per item times the amount. */
    CATALOG,
    /**
     * An item the resident receives that fills one of its wishes ({@link VillagerWish}): worth 1.5
     * times the catalog value for a need and 1.25 times for a want, up to the amount the wish still
     * misses; any amount beyond that is worth the catalog value.
     */
    WISHED,
    /**
     * An item the resident gives that its role makes (its role is among the catalog entry's source
     * roles): worth 0.8 times the catalog value, so a baker parts with bread more cheaply.
     */
    OWN_MAKE,
    /**
     * Food a hungry resident (food bar at six or less, or at the hunger edge) receives: worth Core's
     * {@code villagers.starving-food-percent} of its value in place of a wish's premium, so it would give more for food just
     * now (since 3.11; "A starving villager should value food over emeralds or other items in a trade or
     * deal").
     */
    STARVING,
    /** An item the catalog does not price: worth nothing either way. */
    UNPRICED
}
