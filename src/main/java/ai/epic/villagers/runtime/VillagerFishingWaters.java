package ai.epic.villagers.runtime;

import ai.epic.core.api.world.BlockCoordinate;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Finds where a village fishes, from block reads alone (Minds, as director, 2026-11-14: fishable water is read, not
 * guessed). For {@link VillagerFishing}.
 *
 * <p>Columns are read ring by ring outward from the village's middle, out to its radius: the first whose top block
 * ({@link VillagerQuarrySites.Ground#surface}, the highest motion-blocking block, so nothing stands over it and the sky
 * is open) is water, with water under it too ({@link #DEPTH_BLOCKS} deep at least), its bank within
 * {@link #LEVEL_BLOCKS} of the village's height (Minds, as director, 2026-11-15, after the guard Georgia drowned in a lake
 * twelve below her village: banks at the village's level only, until Core's drowning escape is shown live), and with at least {@link #OPEN_CELLS} water tops in the
 * {@link #OPEN_SIDE} square round it, so a plot's single water cell or a channel is no fishing water, is the spot.
 * The water survey stops once it can distinguish a qualifying shoreline from a completely open square.
 * A qualifying water cell also needs separate dry, grounded land inside the village radius. The bank search
 * looks for a shore just outside the water survey and allows one more cell for the leisure deep-water margin. A bank set back from deep water can also be used for leisure. Core chooses the physical approach
 * to the water and checks the cast. All world reads use loaded terrain on the server thread.</p>
 */
final class VillagerFishingWaters {
    /** How far a bank, where a body stands on the water's edge, may lie above or below the village's height, in blocks. */
    static final int LEVEL_BLOCKS = VillagerLevelWay.LEVEL_BLOCKS;
    /** Water under the top cell, the top included. */
    static final int DEPTH_BLOCKS = 2;
    /** The side of the square of water tops counted round a spot. */
    static final int OPEN_SIDE = 5;
    /** Water tops in that square, the spot's own counted. */
    static final int OPEN_CELLS = 9;
    static final String WATER = "minecraft:water";

    private final VillagerQuarrySites.Ground ground;
    private final VillagerLevelWay levelWay;

    /** @param ground block and surface reads in loaded chunks */
    VillagerFishingWaters(final VillagerQuarrySites.Ground ground) {
        this.ground = Objects.requireNonNull(ground, "ground");
        this.levelWay = new VillagerLevelWay(ground);
    }

    /**
     * A spot to fish.
     *
     * @param x the water cell's x
     * @param y its y, the top water block
     * @param z its z
     * @param worldId world containing the water and the bank
     * @param bank dry, grounded feet cell near the water
     */
    record Spot(int x, int y, int z, UUID worldId, BlockCoordinate bank) {
    }

    /** Checks the previous spot first, then each outward ring's perimeter in ascending X and Z order. */
    Optional<Spot> find(final Location center, final int radius, final Spot known) {
        final var current = recheck(center, radius, known);
        if (current.isPresent()) return current;
        final Search search = new Search(center, radius);
        while (!search.finished()) search.advance(128);
        return Optional.ofNullable(search.found);
    }

    /** Reads one nominated water column and its current dry bank. No surrounding search runs on a miss. */
    Optional<Spot> recheck(Location center, int radius, Spot known) {
        if (known == null || !known.worldId().equals(center.getWorld().getUID())
            || !inside(center, radius, known.x(), known.z())) return Optional.empty();
        return spot(center, radius, known.x(), known.z());
    }

    /** Resumes original ring, X and Z order on the server thread. Only coordinates and the first hit survive a page. */
    final class Search {
        private final Location center;
        private final int radius, originX, originZ;
        private int ring, dx, dz;
        private Spot found;

        Search(Location center, int radius) {
            this.center = center;
            this.radius = radius;
            this.originX = center.getBlockX();
            this.originZ = center.getBlockZ();
        }

        boolean finished() { return found != null || ring > radius; }
        Spot found() { return found; }

        void advance(int offsets) {
            for (int i = 0; i < offsets && !finished(); i++) {
                if ((long) dx * dx + (long) dz * dz <= (long) radius * radius) {
                    found = spot(center, radius, originX + dx, originZ + dz).orElse(null);
                }
                dz += dx == -ring || dx == ring ? 1 : 2 * ring;
                if (dz > ring) {
                    dx++;
                    if (dx > ring) dx = -(++ring);
                    dz = -ring;
                }
            }
        }
    }

    /** Offers the cached dry feet cell for leisure only while the water, support and deep-water margin still hold. */
    Optional<Location> leisureBank(final World world, final Spot spot) {
        final BlockCoordinate bank = spot.bank();
        if (!spot.worldId().equals(world.getUID())
            || this.ground.surface(world, spot.x(), spot.z()).filter(y -> y == spot.y()).isEmpty()
            || !this.water(world, spot.x(), spot.y(), spot.z()) || !this.water(world, spot.x(), spot.y() - 1, spot.z())
            || this.levelWay.besideDeepWater(world, bank.x(), bank.z())) {
            return Optional.empty();
        }
        return Optional.ofNullable(dryStance(world, bank.x(), bank.y(), bank.z()));
    }

    private Optional<Spot> spot(final Location center, final int radius, final int x, final int z) {
        final World world = center.getWorld();
        final Integer top = this.ground.surface(world, x, z).orElse(null);
        if (top == null || Math.abs(top + 1 - center.getBlockY()) > LEVEL_BLOCKS || !this.water(world, x, top, z)) {
            return Optional.empty();
        }
        for (int below = 1; below < DEPTH_BLOCKS; below++) {
            if (!this.water(world, x, top - below, z)) {
                return Optional.empty();
            }
        }
        final int firstRing = this.firstBankRing(world, x, top, z);
        if (firstRing == 0) {
            return Optional.empty();
        }
        final BlockCoordinate bank = this.bankNear(center, radius, x, z, firstRing);
        return bank == null ? Optional.empty() : Optional.of(new Spot(x, top, z, world.getUID(), bank));
    }

    /** The center is already open water. A mixed square can offer a bank at ring one once enough water is known. */
    private int firstBankRing(final World world, final int x, final int top, final int z) {
        int open = 1;
        boolean allWater = true;
        final int half = OPEN_SIDE / 2;
        for (int dx = -half; dx <= half; dx++) {
            for (int dz = -half; dz <= half; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                final Optional<Integer> surface = this.ground.surface(world, x + dx, z + dz);
                if (surface.isPresent() && surface.get() == top && this.water(world, x + dx, top, z + dz)) {
                    open++;
                } else {
                    allWater = false;
                }
                if (!allWater && open >= OPEN_CELLS) {
                    return 1;
                }
            }
        }
        return allWater ? half + 1 : 0;
    }

    /** Keeps a narrow bank for fishing and prefers dry ground a sitter may reach without entering the deep-water margin. */
    private BlockCoordinate bankNear(final Location center, final int radius, final int x, final int z, final int firstRing) {
        final World world = center.getWorld();
        BlockCoordinate edge = null;
        for (int ring = firstRing; ring <= VillagerPerch.SHORE_BLOCKS; ring++) {
            // A deep pool can have all 25 open tops and its first dry edge three cells out.
            // Read one further ring for the sitter only when that edge actually exists.
            if (ring > OPEN_SIDE / 2 + 1 && edge == null) {
                break;
            }
            for (int dx = -ring; dx <= ring; dx++) {
                for (int dz = -ring; dz <= ring; dz++) {
                    final int bx = x + dx;
                    final int bz = z + dz;
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != ring || !inside(center, radius, bx, bz)) {
                        continue;
                    }
                    final Integer top = this.ground.surface(world, bx, bz).orElse(null);
                    if (top == null || Math.abs(top + 1 - center.getBlockY()) > LEVEL_BLOCKS
                        || this.water(world, bx, top, bz) || dryStance(world, bx, top + 1, bz) == null) {
                        continue;
                    }
                    final BlockCoordinate bank = new BlockCoordinate(bx, top + 1, bz);
                    if (!this.levelWay.besideDeepWater(world, bx, bz)) {
                        return bank;
                    }
                    if (edge == null) {
                        edge = bank;
                    }
                }
            }
        }
        return edge;
    }

    private static boolean inside(final Location center, final int radius, final int x, final int z) {
        final long dx = (long) x - center.getBlockX();
        final long dz = (long) z - center.getBlockZ();
        return dx * dx + dz * dz <= (long) radius * radius;
    }

    private static Location dryStance(final World world, final int x, final int y, final int z) {
        final Location stand = VillagerFeatureStandpointResolver.standable(world, x, y, z);
        if (stand == null) {
            return null;
        }
        for (int dy = -1; dy <= 1; dy++) {
            if (VillagerPerch.HAZARDS.contains(world.getBlockAt(x, y + dy, z).getType().getKey().toString())) {
                return null;
            }
        }
        return stand;
    }

    private boolean water(final World world, final int x, final int y, final int z) {
        return this.ground.key(world, x, y, z).filter(WATER::equals).isPresent();
    }
}
