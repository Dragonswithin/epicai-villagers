package ai.epic.villagers.api;

/** Where a travelling trader's trip stands (since Villagers API 2.15), carried by {@link VillagerVisit}. */
public enum VillagerVisitState {
    /**
     * On the way to the host village, from the moment the trip is decided: first fetching its
     * village's surplus from the storehouse at home, then on the road, where it has no body unless
     * a player is near.
     */
    OUTBOUND,
    /** In the host village, at its meeting well or centre, selling and buying. */
    VISITING,
    /** On the road home, without a body unless a player is near, and then putting what it bought into its village's storehouse. */
    RETURNING,
    /** The trip has ended; {@link VillagerVisit#outcome()} says how. */
    HOME
}
