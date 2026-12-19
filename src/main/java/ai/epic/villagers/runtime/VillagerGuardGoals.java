package ai.epic.villagers.runtime;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * The places a village's guards may be sent, as an operator reads them
 * ({@code /epicaivillagers guards [x y z]}; live 2026-11-11 on the test server a guard drowned at night and
 * nobody could say whether a patrol point or post lay by that water, since they are worked out on
 * the server).
 *
 * <p>{@link VillagerRuntimeHost} gathers the goals from their owners without starting anything: the
 * patrol's candidate points ({@link VillagerGuardPatrolCoordinator#goals}), the raid's door and roof
 * stances ({@link VillagerGuardPosts#raidStances}), each guard's present post, gather stance and bed,
 * and what stands at each ({@link Goal#ground}). {@link #lines} only formats them: every goal with
 * its kind, cell and ground, and, when a point is named, its distance to that point, nearest first.
 * Pure and Bukkit-free.</p>
 */
final class VillagerGuardGoals {
    private VillagerGuardGoals() {
    }

    /**
     * One place a guard may be sent.
     *
     * @param kind what sends a guard there, such as {@code patrol street point}
     * @param x the stand cell's x
     * @param y the stand cell's y, the feet
     * @param z the stand cell's z
     * @param ground what stands at and under the feet: {@code ok}, {@code water}, {@code no floor},
     *     {@code blocked} or {@code unloaded}
     */
    record Goal(String kind, int x, int y, int z, String ground) {
        /** Validates the components. */
        Goal {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(ground, "ground");
        }
    }

    /**
     * Formats the goals.
     *
     * @param goals the goals, in their owners' order
     * @param point a point to measure each goal against, as {@code x, y, z}, or null
     * @return one line per goal; with a point, nearest first, each with its distance in blocks
     */
    static List<String> lines(final List<Goal> goals, final int[] point) {
        final List<Goal> ordered = new ArrayList<>(goals);
        if (point != null) {
            ordered.sort(Comparator.comparingDouble(goal -> distance(goal, point)));
        }
        final List<String> lines = new ArrayList<>();
        for (Goal goal : ordered) {
            lines.add(" goal " + goal.kind() + " " + goal.x() + "," + goal.y() + "," + goal.z()
                + ("ok".equals(goal.ground()) ? "" : " [" + goal.ground() + "]")
                + (point == null ? "" : String.format(Locale.ROOT, " %.1f blocks from %d,%d,%d",
                    distance(goal, point), point[0], point[1], point[2])));
        }
        return lines;
    }

    /**
     * Counts the goals that do not stand on dry ground.
     *
     * @param goals the goals
     * @return how many read anything but {@code ok} or {@code unloaded}
     */
    static long doubtful(final List<Goal> goals) {
        return goals.stream().filter(goal -> !"ok".equals(goal.ground()) && !"unloaded".equals(goal.ground())).count();
    }

    private static double distance(final Goal goal, final int[] point) {
        final double dx = goal.x() - point[0];
        final double dy = goal.y() - point[1];
        final double dz = goal.z() - point[2];
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }
}
