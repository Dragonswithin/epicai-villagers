package ai.epic.villagers.plan;

import java.util.Optional;

/**
 * Finds the door a village's plan records where a mob broke one down, for
 * {@code ai.epic.villagers.runtime.VillagerVillagePlans#doorBroken} ("All the village built": "also
 * record zombie-broken doors").
 *
 * <p>A door is two cells, a lower and an upper half that share every state but {@code half}; the native break names one
 * half and removes both. {@link #recorded} takes that half with its block data before the break and answers with both
 * halves as a tracked piece of the plan records them, so a repair puts back the plan's own door. Each half must be that
 * door by the states a player chooses when placing it (its block, facing, half and hinge;
 * {@link VillagerRepairItems#placedState}). The other states are left out of the comparison: a recorded door stood open
 * or shut when its plan was read, and a zombie breaks it shut. A door of another wood, hung the other way or standing
 * where the plan records none, a player's among them, is no recorded door; neither is one whose piece is no longer
 * tracked, nor one only one half of which the plan records. Pure and Bukkit-free.</p>
 */
public final class VillagerPlanDoors {
    /**
     * A recorded door.
     *
     * @param x block x of both halves
     * @param lowerY block y of the lower half; the upper half stands one above
     * @param z block z of both halves
     * @param lower the block data the plan records for the lower half
     * @param upper the block data the plan records for the upper half
     */
    public record Door(int x, int lowerY, int z, String lower, String upper) {
    }

    private VillagerPlanDoors() {
    }

    /**
     * Finds the recorded door one half of which was broken.
     *
     * @param plan the village's plan
     * @param x the broken half's block x
     * @param y the broken half's block y
     * @param z the broken half's block z
     * @param brokenHalf the broken half's block data before the break
     * @return the door as the plan records it, or empty when the block is no door half or the plan's tracked pieces
     *     record no such door in both cells
     */
    public static Optional<Door> recorded(final VillagerVillagePlan plan, final int x, final int y, final int z, final String brokenHalf) {
        final boolean upper = brokenHalf.contains("half=upper");
        if (!VillagerPlanBlocks.key(brokenHalf).endsWith("_door") || !upper && !brokenHalf.contains("half=lower")) {
            return Optional.empty();
        }
        final int lowerY = upper ? y - 1 : y;
        final Optional<String> lower = tracked(plan, x, lowerY, z, brokenHalf.replace("half=upper", "half=lower"));
        final Optional<String> above = tracked(plan, x, lowerY + 1, z, brokenHalf.replace("half=lower", "half=upper"));
        return lower.isPresent() && above.isPresent()
            ? Optional.of(new Door(x, lowerY, z, lower.orElseThrow(), above.orElseThrow())) : Optional.empty();
    }

    /** The block data a tracked piece records in a cell, when it is the given door half by the states a player chooses. */
    private static Optional<String> tracked(final VillagerVillagePlan plan, final int x, final int y, final int z, final String half) {
        final String chosen = VillagerRepairItems.placedState(half);
        for (VillagerVillagePlan.Piece piece : plan.pieces()) {
            if (!piece.tracked() || x < piece.minX() || x > piece.maxX() || y < piece.minY() || y > piece.maxY()
                || z < piece.minZ() || z > piece.maxZ()) {
                continue;
            }
            final int width = piece.maxX() - piece.minX() + 1;
            final int depth = piece.maxZ() - piece.minZ() + 1;
            final String data = piece.blockAt((x - piece.minX()) + (z - piece.minZ()) * width + (y - piece.minY()) * width * depth);
            if (data != null && VillagerRepairItems.placedState(data).equals(chosen)) {
                return Optional.of(data);
            }
        }
        return Optional.empty();
    }
}
