package ai.epic.villagers.runtime;

import java.util.Objects;
import java.util.UUID;

/**
 * A stored ground-column tree hint. Height/base/stand are historical observations only,
 * never proof of full root geometry, native reach or an allowed complete tree.
 *
 * @param worldId world holding the tree
 * @param x trunk column X
 * @param baseY Y of the lowest log; the soil a sapling is planted on lies below it
 * @param z trunk column Z
 * @param kind wood
 * @param height logs in the trunk, from {@code baseY} up
 * @param standX X of the open ground cell beside the trunk a forester fells it from
 * @param standZ Z of that cell, which lies at {@code baseY} on soil
 */
public record VillagerTree(
    UUID worldId,
    int x,
    int baseY,
    int z,
    VillagerTreeKind kind,
    int height,
    int standX,
    int standZ
) {
    /** Validates the identity and a positive height. */
    public VillagerTree {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(kind, "kind");
        if (height < 1) {
            throw new IllegalArgumentException("A tree has at least one log.");
        }
    }

    /**
     * Returns the same trunk with fewer logs, after its top ones were felled.
     *
     * @param remaining logs left from {@code baseY} up, at least one
     * @return the shorter trunk
     */
    public VillagerTree withHeight(final int remaining) {
        return new VillagerTree(this.worldId, this.x, this.baseY, this.z, this.kind, remaining, this.standX, this.standZ);
    }

    /** @return Y of the soil block below the trunk */
    public int soilY() {
        return this.baseY - 1;
    }

    /** @return Y of the highest log */
    public int topY() {
        return this.baseY + this.height - 1;
    }

    /**
     * Squared horizontal distance from the trunk's center to a point.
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
