package ai.epic.villagers.population;

import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Tells which beds players have claimed, so no resident spawns for or is replaced into a player's
 * bed (a bed counts as claimed only when it is a player's respawn point).
 *
 * <p>The respawn points of every player the server knows, online or not, are read through Paper
 * ({@code org.bukkit.OfflinePlayer.getRespawnLocation(false)}: the stored point, read without loading or
 * validating its chunk) at most once every {@link #REFRESH_MILLIS}. A bed is claimed when a respawn
 * point in its world lies within {@link #CLAIM_RADIUS_BLOCKS} of its head block, which covers
 * both halves of the bed. {@link #unclaimed} filters a village's bed scan for population fill, and
 * {@link VillagerReplacementCoordinator} asks {@link #claimed} before replacing a dead resident.
 * Immediately before authorizing a replacement, it checks the current respawn points again. {@link VillagerParkedReturns} asks
 * before a resident missing since an unpark is made at its bed. Server-thread only.</p>
 */
public final class VillagerPlayerBedClaims {
    static final double CLAIM_RADIUS_BLOCKS = 2.5D;
    static final long REFRESH_MILLIS = 60_000L;

    /** Reads every known player's stored respawn point, replaceable in tests. */
    @FunctionalInterface
    interface RespawnPoints {
        List<Location> read();
    }

    private final RespawnPoints points;
    private final LongSupplier clock;
    private List<Location> cached = List.of();
    private long readAtMillis = Long.MIN_VALUE;

    VillagerPlayerBedClaims(final RespawnPoints points, final LongSupplier clock) {
        this.points = Objects.requireNonNull(points, "points");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** @return the production claims over Paper's players */
    /** @return the production reader over Paper's offline players' respawn points */
    public static VillagerPlayerBedClaims paper() {
        return new VillagerPlayerBedClaims(
            () -> java.util.Arrays.stream(Bukkit.getOfflinePlayers())
                .map(player -> player.getRespawnLocation(false))
                .filter(Objects::nonNull)
                .toList(),
            System::currentTimeMillis
        );
    }

    /**
     * Reports whether a bed is a player's respawn point.
     *
     * @param world the bed's world
     * @param x bed head X
     * @param y bed head Y
     * @param z bed head Z
     * @return true when a player's respawn point lies at the bed
     */
    public boolean claimed(final World world, final int x, final int y, final int z) {
        final long now = this.clock.getAsLong();
        if (this.readAtMillis == Long.MIN_VALUE || now - this.readAtMillis >= REFRESH_MILLIS) {
            this.cached = List.copyOf(this.points.read());
            this.readAtMillis = now;
        }
        final double limit = CLAIM_RADIUS_BLOCKS * CLAIM_RADIUS_BLOCKS;
        return this.cached.stream().anyMatch(point -> point.getWorld() != null && world != null
            && point.getWorld().getUID().equals(world.getUID())
            && square(point.getX() - (x + 0.5D), point.getY() - y, point.getZ() - (z + 0.5D)) <= limit);
    }

    /** Revalidates all current player reservations at the final, infrequent replacement admission. */
    boolean claimedNow(final World world, final int x, final int y, final int z) {
        this.readAtMillis = Long.MIN_VALUE;
        return this.claimed(world, x, y, z);
    }

    /**
     * Leaves players' beds out of a village's bed scan.
     *
     * @param beds the scan
     * @return the scan without beds a player claimed
     */
    VillagerPopulationCoordinator.BedFinder unclaimed(final VillagerPopulationCoordinator.BedFinder beds) {
        return (world, center) -> beds.find(world, center).stream()
            .filter(bed -> !this.claimed(world, bed.getBlockX(), bed.getBlockY(), bed.getBlockZ()))
            .toList();
    }

    private static double square(final double dx, final double dy, final double dz) {
        return dx * dx + dy * dy + dz * dz;
    }
}
