package ai.epic.villagers.wall;

/**
 * The outline of a village's wall, chosen at random for each village (circle,
 * rectangle, square or triangle, with at least one gate on every side).
 */
public enum VillagerWallShape {
    /** A ring at the defended area's edge, with a gate at each of the four compass points. */
    CIRCLE,
    /** A rectangle around the defended area, longer one way, with a gate in each side. */
    RECTANGLE,
    /** A square around the defended area, with a gate in each side. */
    SQUARE,
    /** A triangle around the defended area, with a gate in each of its three sides. */
    TRIANGLE
}
