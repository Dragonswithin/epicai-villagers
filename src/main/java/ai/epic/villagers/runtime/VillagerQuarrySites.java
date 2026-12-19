package ai.epic.villagers.runtime;

import ai.epic.villagers.mining.VillagerMineBlocks;
import ai.epic.villagers.mining.VillagerQuarryStore;
import ai.epic.villagers.wall.VillagerWallPlan;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.IntStream;
import org.bukkit.HeightMap;
import org.bukkit.World;

/**
 * Chooses where a village's quarry is dug: just outside its wall, on firm ground (
 * miners quarry outside the village's defended area).
 *
 * <p>The four compass directions are tried nearest wall first: in each, the wall's distance from
 * the village center is that of its farthest planned column within a block of the line out from the
 * center ({@link VillagerWallPlan}), or {@link #NO_WALL_RADIUS_FACTOR} times the defended radius when
 * the village has no wall plan yet. The pit's middle goes {@link #CLEARANCES} blocks beyond it, the
 * stair leading on the same way, away from the village. Replacement searches also check lines
 * shifted sideways once the original lines have been ruled out. The shifted lines measure clearance
 * from the outermost wall column across the full pit width. A site is taken only when every column of
 * the pit's top layer is read ({@link Ground}, loaded chunks only), lies within
 * {@link #MAXIMUM_STEP} blocks of the middle's height, and is topped by soil or stone, never water
 * or a building. Nothing is generated or loaded. Unread footprint columns are requested together
 * through {@link Ground#readSurface} and reported independently of unsuitable terrain. Server-thread only.</p>
 */
public final class VillagerQuarrySites {
    static final double NO_WALL_RADIUS_FACTOR = 1.5D;
    static final int[] CLEARANCES = {7, 11, 15};
    private static final int[] REPLACEMENT_OFFSETS = {-4, 4, -8, 8};
    static final int MAXIMUM_STEP = 2;
    static final int PIT_HALF = 3;
    /** The lowest feet height the stair reaches (down to about y 16). */
    static final int STAIR_BOTTOM_Y = 16;
    private static final int[][] DIRECTIONS = {{1, 0}, {0, 1}, {-1, 0}, {0, -1}};

    /** Reads the ground: in loaded chunks ({@link #paper}), or from saves too ({@code VillagerSavedGround}); replaceable in tests. */
    public interface Ground {
        /** @return the top non-leaf block's height, empty when its chunk is not loaded */
        Optional<Integer> surface(World world, int x, int z);

        /** @return the block's namespaced key, empty when its chunk is not loaded */
        Optional<String> key(World world, int x, int y, int z);

        /**
         * Reads a block a resident stands waiting on, such as a quarry's or a tunnel's next cell: as {@link #key}, but a
         * read from a save goes ahead of every other waiting read.
         *
         * @return the block's namespaced key, empty until it is read
         */
        default Optional<String> keyNow(final World world, final int x, final int y, final int z) {
            return this.key(world, x, y, z);
        }

        /** One current column result used when siting a pit. */
        sealed interface Surface permits SurfaceBlock, MissingSurface { }

        /** Native or saved top height and block key from the same observation. */
        record SurfaceBlock(int y, String key) implements Surface { }

        /** A column can still be pending or known to have no usable save. */
        enum MissingSurface implements Surface { UNREAD, UNSAVED }

        /** Reads the top block at its actual height and preserves whether an absent result can be retried. */
        default Surface readSurface(final World world, final int x, final int z) {
            final Optional<Integer> y = this.surface(world, x, z);
            if (y.isPresent()) {
                final Optional<String> block = this.key(world, x, y.orElseThrow(), z);
                if (block.isPresent()) {
                    return new SurfaceBlock(y.orElseThrow(), block.orElseThrow());
                }
            }
            return this.unsaved(world, x, z) ? MissingSurface.UNSAVED : MissingSurface.UNREAD;
        }

        /**
         * @return true when the column was read and has no ground to give, its chunk having no usable save; false for a
         *     column read, or not read yet
         */
        default boolean unsaved(final World world, final int x, final int z) {
            return false;
        }
    }

    /** Result of reading one candidate footprint on the server thread. */
    private record Footprint(Optional<Ground.SurfaceBlock> top, boolean unread) {
        private static final Footprint PENDING = new Footprint(Optional.empty(), true);
        private static final Footprint REJECTED = new Footprint(Optional.empty(), false);
    }

    private final Ground ground;

    /**
     * Creates the chooser.
     *
     * @param ground ground reads
     */
    public VillagerQuarrySites(final Ground ground) {
        this.ground = Objects.requireNonNull(ground, "ground");
    }

    /** @return the production reader over Paper blocks in loaded chunks */
    public static Ground paper() {
        return new Ground() {
            @Override
            public Optional<Integer> surface(final World world, final int x, final int z) {
                return world.isChunkLoaded(x >> 4, z >> 4)
                    ? Optional.of(world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES))
                    : Optional.empty();
            }

            @Override
            public Optional<String> key(final World world, final int x, final int y, final int z) {
                return world.isChunkLoaded(x >> 4, z >> 4)
                    ? Optional.of(world.getBlockAt(x, y, z).getType().getKey().toString())
                    : Optional.empty();
            }
        };
    }

    /** @return the ground reads, for the quarry's own checks */
    public Ground ground() {
        return this.ground;
    }

    /**
     * Chooses a site.
     *
     * @param world the village's world
     * @param centerX the village center's x
     * @param centerZ the village center's z
     * @param defendedRadius the defended area's radius
     * @param wall the village's wall plan, if it has one
     * @param allowed what else a site must pass: for a village moving its quarry, its keep-clear, height band and
     *     refused sites ({@code VillagerQuarryResiting})
     * @return a new quarry with nothing dug, or empty when no site is read, firm and allowed
     */
    public Optional<VillagerQuarryStore.Quarry> choose(
        final World world,
        final int centerX,
        final int centerZ,
        final double defendedRadius,
        final Optional<VillagerWallPlan> wall,
        final java.util.function.Predicate<VillagerQuarryStore.Quarry> allowed
    ) {
        return this.search(world, centerX, centerZ, defendedRadius, wall, allowed).site();
    }

    /** A usable site or the presence of terrain still awaiting its first usable read. */
    record Search(Optional<VillagerQuarryStore.Quarry> site, boolean unread) { }

    Search search(final World world, final int centerX, final int centerZ, final double defendedRadius,
                  final Optional<VillagerWallPlan> wall,
                  final java.util.function.Predicate<VillagerQuarryStore.Quarry> allowed) {
        return this.searchLines(world, centerX, centerZ, defendedRadius, wall, allowed, new int[] {0});
    }

    /** Looks beside exhausted centerlines for a replacement, leaving the first quarry's search unchanged. */
    Search searchReplacement(final World world, final int centerX, final int centerZ, final double defendedRadius,
                             final Optional<VillagerWallPlan> wall,
                             final java.util.function.Predicate<VillagerQuarryStore.Quarry> allowed) {
        final Search centerlines = this.search(world, centerX, centerZ, defendedRadius, wall, allowed);
        if (centerlines.site().isPresent() || centerlines.unread()) {
            return centerlines;
        }
        return this.searchLines(world, centerX, centerZ, defendedRadius, wall, allowed, REPLACEMENT_OFFSETS);
    }

    private Search searchLines(final World world, final int centerX, final int centerZ, final double defendedRadius,
                               final Optional<VillagerWallPlan> wall,
                               final java.util.function.Predicate<VillagerQuarryStore.Quarry> allowed,
                               final int[] offsets) {
        boolean unread = false;
        final List<Integer> order = IntStream.range(0, 4).boxed()
            .sorted(Comparator.comparingDouble(direction -> wallDistance(wall, centerX, centerZ, defendedRadius, direction)))
            .toList();
        for (int direction : order) {
            for (int offset : offsets) {
                final int lineX = centerX + DIRECTIONS[direction][1] * offset;
                final int lineZ = centerZ - DIRECTIONS[direction][0] * offset;
                final double distance = wallDistance(wall, lineX, lineZ, defendedRadius, direction, offset == 0 ? 1 : PIT_HALF);
                for (int clearance : CLEARANCES) {
                    final int x = lineX + (int) Math.round(DIRECTIONS[direction][0] * (distance + clearance));
                    final int z = lineZ + (int) Math.round(DIRECTIONS[direction][1] * (distance + clearance));
                    final Footprint footprint = this.firm(world, x, z);
                    unread |= footprint.unread();
                    if (footprint.top().isPresent()) {
                        final var top = footprint.top().orElseThrow();
                        final var site = new VillagerQuarryStore.Quarry(x, z, top.y(), direction, STAIR_BOTTOM_Y, 0, false);
                        if (allowed.test(site)) {
                            return new Search(Optional.of(site), unread);
                        }
                    }
                }
            }
        }
        return new Search(Optional.empty(), unread);
    }

    /** A known conflict rules out a footprint even if another column is still unread. */
    private Footprint firm(final World world, final int x, final int z) {
        final Ground.Surface middle = this.ground.readSurface(world, x, z);
        boolean unread = middle == Ground.MissingSurface.UNREAD;
        for (int dx = -PIT_HALF; dx <= PIT_HALF; dx++) {
            for (int dz = -PIT_HALF; dz <= PIT_HALF; dz++) {
                final Ground.Surface surface = dx == 0 && dz == 0 ? middle : this.ground.readSurface(world, x + dx, z + dz);
                if (surface == Ground.MissingSurface.UNSAVED) {
                    return Footprint.REJECTED;
                }
                if (surface == Ground.MissingSurface.UNREAD) {
                    unread = true;
                    continue;
                }
                final var top = (Ground.SurfaceBlock) surface;
                final var kind = VillagerMineBlocks.kind(top.key());
                if (kind != VillagerMineBlocks.Kind.SOIL && kind != VillagerMineBlocks.Kind.STONE
                    || middle instanceof Ground.SurfaceBlock center && Math.abs(top.y() - center.y()) > MAXIMUM_STEP) {
                    return Footprint.REJECTED;
                }
            }
        }
        return unread ? Footprint.PENDING : new Footprint(Optional.of((Ground.SurfaceBlock) middle), false);
    }

    /** How far out from the center the wall stands in a direction. */
    static double wallDistance(
        final Optional<VillagerWallPlan> wall,
        final int centerX,
        final int centerZ,
        final double defendedRadius,
        final int direction
    ) {
        return wallDistance(wall, centerX, centerZ, defendedRadius, direction, 1);
    }

    private static double wallDistance(final Optional<VillagerWallPlan> wall, final int centerX, final int centerZ,
                                       final double defendedRadius, final int direction, final int halfWidth) {
        final int[] ahead = DIRECTIONS[direction];
        return wall.flatMap(plan -> plan.columns().stream()
                .filter(column -> {
                    final int along = (column.x() - centerX) * ahead[0] + (column.z() - centerZ) * ahead[1];
                    final int across = Math.abs((column.x() - centerX) * ahead[1] - (column.z() - centerZ) * ahead[0]);
                    return along > 0 && across <= halfWidth;
                })
                .mapToDouble(column -> (column.x() - centerX) * ahead[0] + (column.z() - centerZ) * ahead[1])
                .max()
                .stream().boxed().findFirst())
            .orElse(defendedRadius * NO_WALL_RADIUS_FACTOR);
    }
}
