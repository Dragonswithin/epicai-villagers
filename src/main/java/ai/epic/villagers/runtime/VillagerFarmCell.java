package ai.epic.villagers.runtime;

import java.util.Objects;
import java.util.UUID;

/**
 * One farmland block of a village field, by block coordinates; its crop grows in the block
 * above.
 *
 * @param worldId world holding the cell
 * @param x farmland block X
 * @param y farmland block Y
 * @param z farmland block Z
 */
public record VillagerFarmCell(UUID worldId, int x, int y, int z) {
    /** Validates the world. */
    public VillagerFarmCell {
        Objects.requireNonNull(worldId, "worldId");
    }

    /**
     * Distance between the cells' block columns, in blocks.
     *
     * @param other another cell
     * @return horizontal distance between block corners
     */
    public double horizontalDistance(final VillagerFarmCell other) {
        final double dx = this.x - other.x;
        final double dz = this.z - other.z;
        return Math.sqrt(dx * dx + dz * dz);
    }

    /**
     * Squared horizontal distance from the cell's center to a point.
     *
     * @param pointX point X
     * @param pointZ point Z
     * @return squared distance in blocks
     */
    public double horizontalDistanceSquared(final double pointX, final double pointZ) {
        final double dx = this.x + 0.5D - pointX;
        final double dz = this.z + 0.5D - pointZ;
        return dx * dx + dz * dz;
    }
}
