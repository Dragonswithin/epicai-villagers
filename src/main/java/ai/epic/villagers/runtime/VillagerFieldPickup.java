package ai.epic.villagers.runtime;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.inventory.PickupStance;
import ai.epic.villagers.core.VillagerWorldPositions;
import java.util.Optional;
import java.util.Set;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;

/**
 * Selects dry standing places beside an item on farmland for {@link VillagerGleaning} and the original harvest in {@link VillagerFarmSessionRunner}.
 * Reads loaded native support and headroom on the server thread, within one physical pickup reach
 * of the original. Core owns route admission, movement, the actual pickup and its receipt. A
 * stance belongs to this decision and carries the same forbidden support through the operation.
 * A lower collision face is usable only if no taller part of that support overlaps the body.
 * For a walk, prefer a bank that keeps a stationary original within hand reach throughout
 * Core’s allowed arrival. A farmer already in reach stays where it is. On a verified failed
 * original approach the farmer can exclude that support cell when observing another bank, and
 * every bank whose approach failed earlier that day ({@link VillagerFarmDropMemory}). Banks are ranked by
 * straight distance; whether Core's protected walk can reach one is learned from its failure.
 */
final class VillagerFieldPickup {
    static final double REACH = 1.5D;
    // The physical stanced pickup in Core 3.40 accepts a grounded arrival within these block offsets.
    private static final double ARRIVAL_HORIZONTAL = 0.25D;
    private static final double ARRIVAL_VERTICAL = 0.125D;
    private static final Set<String> PROTECTED = Set.of("minecraft:farmland");

    private VillagerFieldPickup() {}

    static Optional<PickupStance> choose(final VillagerResidentView farmer, final WorldPosition item) {
        return choose(farmer.position(), farmer.snapshot().physicalProfile().width(), item);
    }

    /** Uses the supplied body’s feet and actual width for this one server-thread observation. */
    static Optional<PickupStance> choose(final Location current, final double width, final WorldPosition item) {
        return choose(current, width, item, Optional.empty());
    }

    /** Selects from currently observed supports, excluding the failed bank by cell rather than facing. */
    static Optional<PickupStance> choose(final Location current, final double width, final WorldPosition item,
                                         final Optional<WorldPosition> failedBank) {
        return choose(current, width, item, failedBank.map(java.util.List::of).orElse(java.util.List.of()));
    }

    /** Selects from currently observed supports, excluding every failed bank by cell rather than facing. */
    static Optional<PickupStance> choose(final Location current, final double width, final WorldPosition item,
                                         final java.util.Collection<WorldPosition> failedBank) {
        if (current == null || current.getWorld() == null) return Optional.empty();
        final World world = current.getWorld();
        if (!world.getUID().equals(item.worldId())) return Optional.empty();
        if (allowedBank(current, failedBank) && permits(current, width, item)) {
            return Optional.of(new PickupStance(VillagerWorldPositions.of(current), PROTECTED));
        }
        Location nearest = null;
        double shortest = Double.POSITIVE_INFINITY;
        boolean keepsReach = false;
        for (int x = (int) Math.ceil(item.x() - REACH - 0.5D); x + 0.5D <= item.x() + REACH; x++) {
            for (int z = (int) Math.ceil(item.z() - REACH - 0.5D); z + 0.5D <= item.z() + REACH; z++) {
                final double dx = x + 0.5D - item.x(), dz = z + 0.5D - item.z();
                if (dx * dx + dz * dz > REACH * REACH || !world.isChunkLoaded(x >> 4, z >> 4)) continue;
                for (int y = (int) Math.ceil(item.y() - REACH - 1.0D); y <= item.y() + REACH; y++) {
                    if (VillagerFeatureStandpointResolver.standable(world, x, y + 1, z) == null) continue;
                    final Block support = world.getBlockAt(x, y, z);
                    if (support.getType() == Material.FARMLAND) continue;
                    for (var box : support.getCollisionShape().getBoundingBoxes()) {
                        final Location candidate = new Location(world, x + 0.5D, y + box.getMaxY(), z + 0.5D);
                        final double trip = current.distanceSquared(candidate);
                        final boolean covers = keepsItemInReachOnArrival(dx, candidate.getY() - item.y(), dz);
                        if ((covers && !keepsReach || covers == keepsReach && trip < shortest) && allowedBank(candidate, failedBank) && permits(candidate, width, item)) {
                            keepsReach = covers;
                            shortest = trip;
                            nearest = candidate;
                        }
                    }
                }
            }
        }
        return Optional.ofNullable(nearest).map(feet -> new PickupStance(VillagerWorldPositions.of(feet), PROTECTED));
    }

    private static boolean allowedBank(final Location feet, final java.util.Collection<WorldPosition> failedBank) {
        for (WorldPosition prior : failedBank) {
            if (feet.getBlockX() == (int) Math.floor(prior.x()) && feet.getBlockZ() == (int) Math.floor(prior.z())
                && Math.abs(feet.getY() - prior.y()) <= 1.0E-5D) return false;
        }
        return true;
    }

    /** Greatest possible 3-D separation for a stationary original within this grounded arrival envelope. */
    private static boolean keepsItemInReachOnArrival(final double dx, final double dy, final double dz) {
        final double horizontal = Math.hypot(dx, dz) + ARRIVAL_HORIZONTAL;
        final double vertical = Math.abs(dy) + ARRIVAL_VERTICAL;
        return horizontal * horizontal + vertical * vertical <= REACH * REACH;
    }

    /** Checks physical reach, dry ground and supporting collision faces under the complete footprint. */
    static boolean permits(final Location feet, final double width, final WorldPosition item) {
        final World world = feet.getWorld();
        if (world == null || !world.getUID().equals(item.worldId()) || !Double.isFinite(width) || width <= 0.0D) return false;
        final double dx = feet.getX() - item.x(), dy = feet.getY() - item.y(), dz = feet.getZ() - item.z();
        if (dx * dx + dy * dy + dz * dz > REACH * REACH) return false;
        final int y = (int) Math.ceil(feet.getY()) - 1;
        final double half = width / 2.0D;
        final double left = feet.getX() - half, right = feet.getX() + half;
        final double back = feet.getZ() - half, front = feet.getZ() + half;
        for (int x = (int) Math.floor(left); x < right; x++) {
            for (int z = (int) Math.floor(back); z < front; z++) {
                if (VillagerFeatureStandpointResolver.standable(world, x, y + 1, z) == null) return false;
                final Block support = world.getBlockAt(x, y, z);
                if (support.getType() == Material.FARMLAND) return false;
                for (int above = 0; above <= 2; above++) {
                    if (VillagerPerch.HAZARDS.contains(world.getBlockAt(x, y + above, z).getType().getKey().toString())) return false;
                }
                final double minX = Math.max(0.0D, left - x), maxX = Math.min(1.0D, right - x);
                final double minZ = Math.max(0.0D, back - z), maxZ = Math.min(1.0D, front - z);
                final double faceY = feet.getY() - y;
                final var boxes = support.getCollisionShape().getBoundingBoxes();
                if (boxes.stream().noneMatch(box ->
                    Math.abs(box.getMaxY() - faceY) < 0.0001D && box.getMinX() <= minX && box.getMaxX() >= maxX
                        && box.getMinZ() <= minZ && box.getMaxZ() >= maxZ)) return false;
                if (boxes.stream().anyMatch(box -> box.getMaxY() > faceY + 0.0001D
                    && box.getMinX() < maxX && box.getMaxX() > minX
                    && box.getMinZ() < maxZ && box.getMaxZ() > minZ)) return false;
            }
        }
        return true;
    }
}
