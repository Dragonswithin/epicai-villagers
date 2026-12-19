package ai.epic.villagers.runtime;

import ai.epic.villagers.subject.VillageBedOwnerKey;
import java.util.Collection;
import java.util.Objects;
import org.bukkit.Location;

/**
 * The area a village's guards defend and its lookouts count threats in: a cylinder around the
 * village center, at least {@link #MINIMUM_RADIUS_BLOCKS} across and {@link #MINIMUM_HEIGHT_BLOCKS}
 * up and down, grown so every home of the village lies {@link #HOME_MARGIN_BLOCKS} inside it.
 *
 * <p>{@link VillagerGuardAreas} hands it to Core as each guard's {@code DefendedArea} (anchor and
 * radius; Core leashes the guard to it and ends a fight {@code left_area} for a target beyond
 * it), {@link VillagerThreatWatch} counts only threats inside it, the guard response sends guards
 * only at fled-from threats inside it, and patrol posts lie inside it. Live 2026-10-20: with a
 * fixed 48-block radius village B's eastern guard slept 53 blocks from the center, outside the
 * area; called up, her fight at home ended at once and a zombie killed her in bed. Immutable and
 * Bukkit-world-aware only through the center's {@link Location}.</p>
 *
 * @param center the village center
 * @param radiusBlocks horizontal radius from the center
 * @param heightBlocks vertical reach above and below the center
 */
public record VillagerDefendedArea(Location center, double radiusBlocks, double heightBlocks) {
    /** Radius of a village whose homes all lie near its center. */
    public static final double MINIMUM_RADIUS_BLOCKS = 48.0D;
    /** Vertical reach of a village whose homes all lie near its center's height. */
    public static final double MINIMUM_HEIGHT_BLOCKS = 24.0D;
    /** How far inside the edge the farthest home lies. */
    public static final double HOME_MARGIN_BLOCKS = 8.0D;

    /** Validates the parts. */
    public VillagerDefendedArea {
        Objects.requireNonNull(center, "center");
        if (!(radiusBlocks > 0.0D) || !(heightBlocks > 0.0D)) {
            throw new IllegalArgumentException("A defended area needs a positive radius and height.");
        }
    }

    /**
     * Sizes a village's area to its homes.
     *
     * @param center the village center
     * @param homes the beds of the village's residents
     * @return the minimum area, grown to keep every bed {@link #HOME_MARGIN_BLOCKS} inside
     */
    public static VillagerDefendedArea around(final Location center, final Collection<VillageBedOwnerKey> homes) {
        double radius = MINIMUM_RADIUS_BLOCKS;
        double height = MINIMUM_HEIGHT_BLOCKS;
        for (VillageBedOwnerKey home : homes) {
            final double dx = home.bedX() + 0.5D - center.getX();
            final double dz = home.bedZ() + 0.5D - center.getZ();
            radius = Math.max(radius, Math.sqrt(dx * dx + dz * dz) + HOME_MARGIN_BLOCKS);
            height = Math.max(height, Math.abs(home.bedY() + 0.5D - center.getY()) + HOME_MARGIN_BLOCKS);
        }
        return new VillagerDefendedArea(center, radius, height);
    }

    /**
     * Reports whether a point lies inside, in the center's world.
     *
     * @param x block x
     * @param y block y
     * @param z block z
     * @return true within the radius horizontally and the height vertically
     */
    public boolean contains(final double x, final double y, final double z) {
        final double dx = x - this.center.getX();
        final double dz = z - this.center.getZ();
        return dx * dx + dz * dz <= this.radiusBlocks * this.radiusBlocks
            && Math.abs(y - this.center.getY()) <= this.heightBlocks;
    }

    /**
     * Reports whether a place lies inside.
     *
     * @param location the place
     * @return true in the center's world and inside the area
     */
    public boolean contains(final Location location) {
        return location.getWorld() != null && location.getWorld().equals(this.center.getWorld())
            && this.contains(location.getX(), location.getY(), location.getZ());
    }
}
