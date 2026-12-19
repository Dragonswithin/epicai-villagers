package ai.epic.villagers.runtime;

import java.util.Objects;
import java.util.Optional;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Where a resident cut off from home or shelter digs out to (villagers-review on cfe1334, by the Minds director's
 * order, 2026-11-15): not home itself, which may lie forty blocks off, but the nearest standable surface cell just
 * outside the trap, as the hole walk aims at a rim; the ordinary dry walk takes the body home from there.
 *
 * <p>{@link #find} reads the columns within {@link #REACH_BLOCKS} across of the body, loaded chunks only: each column's
 * top non-leaf block ({@code VillagerQuarrySites.Ground#surface}), natural ground to stand on ({@link #naturalGround}:
 * never a roof, wall top or fence) with room for a body above it, between one and {@link #RIM_BLOCKS} above the body's
 * feet: as far up as the stair from a perch reaches, so a resident sealed in a natural pocket under its village digs
 * out to the ground above (in the question dialog: "Dig out, natural ground", after Firholt's Hope
 * was sealed about twelve blocks under the surface on the test server). The rise nearest the one that brings the body level
 * with where it is going wins, the nearest cell among equals; with nowhere higher to go, that is the lowest rise
 * (live 2026-11-29 on the test server: Hope's basin held a ledge two up, which the lowest rise chose twice, and its rim twelve
 * up, which leads home). The walk there may break only natural ground, what a way out of a hole may break
 * ({@link VillagerPitExit#BROKEN_IN_A_HOLE}, which holds nothing villages are built of). Reads only. Server-thread only.</p>
 */
final class VillagerDigOutGoal {
    /** How far across from the body a surface cell is looked for, in blocks. */
    static final int REACH_BLOCKS = 4;
    /** How far above the body's feet a surface cell may stand, in blocks: the stair up from a perch's reach. */
    static final int RIM_BLOCKS = VillagerPerchExit.RISE_BLOCKS;
    private final VillagerQuarrySites.Ground ground;

    /** @param ground the ground's top and its blocks, in loaded chunks only */
    VillagerDigOutGoal(final VillagerQuarrySites.Ground ground) {
        this.ground = Objects.requireNonNull(ground, "ground");
    }

    /**
     * @param world the body's world
     * @param at where the body stands
     * @param toward where it is going, whose height the way out is to reach
     * @return the stand point on the surface cell in reach whose rise is nearest the one wanted, empty when none is read
     */
    Optional<Location> find(final World world, final Location at, final Location toward) {
        final int feet = at.getBlockY();
        final int wanted = Math.max(1, Math.min(RIM_BLOCKS, toward.getBlockY() - feet));
        Location best = null;
        int bestRise = Integer.MAX_VALUE;
        double bestDistance = Double.MAX_VALUE;
        for (int dx = -REACH_BLOCKS; dx <= REACH_BLOCKS; dx++) {
            for (int dz = -REACH_BLOCKS; dz <= REACH_BLOCKS; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                final int x = at.getBlockX() + dx;
                final int z = at.getBlockZ() + dz;
                final Optional<Integer> top = this.ground.surface(world, x, z);
                if (top.isEmpty()) {
                    continue;
                }
                final int stand = top.orElseThrow() + 1;
                final int rise = stand - feet;
                if (rise < 1 || rise > RIM_BLOCKS || !this.standable(world, x, top.orElseThrow(), z)) {
                    continue;
                }
                final double distance = Math.hypot(dx, dz);
                final int off = Math.abs(rise - wanted);
                if (off < bestRise || off == bestRise && distance < bestDistance) {
                    best = new Location(world, x + 0.5D, stand, z + 0.5D);
                    bestRise = off;
                    bestDistance = distance;
                }
            }
        }
        return Optional.ofNullable(best);
    }

    /**
     * Whether the block at {@code top} is natural ground to stand on, and there is room above it: soil, stone, sand and
     * their kin ({@link VillagerPitExit#BROKEN_IN_A_HOLE}, {@code VillagerDirtPitLayout.natural}), a path or farmland; never a roof, a wall top,
     * a fence or a gate, which the heightmap's top also reads beside a house (villagers-review on 5d6cd02: a dig out
     * aimed there would dig or build its way onto a building), nor water, a log, leaves or a plant.
     */
    static boolean naturalGround(final String block) {
        if (block.contains("water") || block.endsWith("_log") || block.endsWith("_leaves") || block.endsWith("_wood")
            || block.endsWith("_sapling") || VillagerBodyCells.passable(block)) {
            return false;
        }
        return VillagerPitExit.BROKEN_IN_A_HOLE.contains(block) || ai.epic.villagers.mining.VillagerDirtPitLayout.natural(block)
            || "minecraft:dirt_path".equals(block) || "minecraft:farmland".equals(block);
    }

    private boolean standable(final World world, final int x, final int top, final int z) {
        if (!naturalGround(this.ground.key(world, x, top, z).orElse("minecraft:water"))) {
            return false;
        }
        for (int up = 1; up <= 2; up++) {
            final String room = this.ground.key(world, x, top + up, z).orElse("minecraft:stone");
            if (!VillagerBodyCells.passable(room)) {
                return false;
            }
        }
        return true;
    }
}
