package ai.epic.villagers.core;

import ai.epic.core.api.WorldPosition;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Converts between Bukkit locations and Core's Bukkit-free {@link WorldPosition}.
 *
 * <p>The world key follows Core's own convention ({@code World.getKey().toString()}) so
 * positions Villagers submits and positions Core reports compare equal. Conversions never load
 * chunks or touch entities.</p>
 */
public final class VillagerWorldPositions {
    private VillagerWorldPositions() {
    }

    /**
     * Captures an exact position and facing.
     *
     * @param location world-backed Bukkit location
     * @return equivalent Core position
     */
    public static WorldPosition of(final Location location) {
        final World world = location.getWorld();
        if (world == null) {
            throw new IllegalArgumentException("A world-backed location is required.");
        }
        return new WorldPosition(
            world.getUID(),
            world.getKey().toString(),
            location.getX(),
            location.getY(),
            location.getZ(),
            location.getYaw(),
            location.getPitch()
        );
    }

    /**
     * Captures the horizontal centre of a block's top face, the stance Core walks to.
     *
     * @param world world holding the block
     * @param x block X
     * @param y block Y (feet level)
     * @param z block Z
     * @return position at {@code (x + 0.5, y, z + 0.5)} facing north
     */
    public static WorldPosition blockCenter(
        final World world,
        final int x,
        final int y,
        final int z
    ) {
        return new WorldPosition(
            world.getUID(),
            world.getKey().toString(),
            x + 0.5D,
            y,
            z + 0.5D,
            0.0F,
            0.0F
        );
    }

    /**
     * Resolves a Core position back to a Bukkit location when its world is loaded.
     *
     * @param position Core position
     * @param worldResolver loaded-world lookup by UUID
     * @return world-backed location, or empty when the world is not loaded
     */
    public static Optional<Location> toLocation(
        final WorldPosition position,
        final Function<UUID, World> worldResolver
    ) {
        final World world = worldResolver.apply(position.worldId());
        return world == null
            ? Optional.empty()
            : Optional.of(new Location(
                world,
                position.x(),
                position.y(),
                position.z(),
                position.yaw(),
                position.pitch()
            ));
    }
}
