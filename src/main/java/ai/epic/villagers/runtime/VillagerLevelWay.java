package ai.epic.villagers.runtime;

import java.util.Objects;
import java.util.Optional;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Whether a walk taken for a resident's free time keeps to its village's level: the rule leisure outings and the village
 * stroll share (Minds, as director, 2026-11-15: a leisure walk-out took the miner Quentin twelve below his mountain
 * village and he died of a fall; a stroll took the guard Georgia thirteen below it into the lake there and she drowned).
 *
 * <p>{@link #level} asks it of a goal and the straight way to it: the goal within {@link #LEVEL_BLOCKS} of the village
 * centre's height, and the ground every {@link #STEP_BLOCKS} along the way, read in loaded chunks only, its top within
 * {@link #LEVEL_BLOCKS} too and no water deeper than a body stands in (water on water), nor any such water beside the
 * goal, so no walk ends at the edge of a pond (Minds, as director, 2026-11-15: three escapes from drowning at Sandwall's
 * pond besides Georgia's death); herding and gleaning ask {@link #besideDeepWater} of an animal or an item for the same
 * reason. {@link #refused} answers the same with the reason, for the line an owner says once. A column not read refuses
 * the way.</p>
 *
 * <p>The ground on the way is the ground a walker would stand on, never what is over it (live 2026-11-29 on the test server: read
 * as the sky's highest block, the ground of every column under a roof or a trunk was that roof, so from inside any house
 * whose roof stood five above the village's height every way was refused; the baker Gillian was in her house 82% of her
 * waking time). At the way's first column, the walker's own, it is where the body stands; at every other column it is the
 * highest place a body can stand with its feet no more than {@link #HEADROOM_BLOCKS} above the higher end of the way,
 * read from block keys ({@link VillagerBodyCells#passable}, leaves counting as open as they do for the sky's top). A
 * column with no such place is judged by what lies under the level: open air more than {@link #LEVEL_BLOCKS} below the
 * village's height is a pit or a cliff and refuses the way; a column closed there (a wall, a trunk, a rise higher than
 * the walker) is nothing a walker falls into, and Core's route goes round it. The village's height is its centre's
 * ({@code VillagerResidentView.villageCenter}): the mean height of its residents' beds, where its homes stand, which every
 * bound of Villagers' reads (the twelve-block band, the off-level watch); a village key's own y is one bed's and no level.
 * Core's own route may differ from the straight line, so {@link #offLevel} ends such a walk once its body stands more than
 * {@link #OFF_LEVEL_BLOCKS} from the village's height, and none starts for a body already that far off. Reads blocks only.
 * Server-thread only.</p>
 */
final class VillagerLevelWay {
    /** How far above or below the village centre's height a goal and the ground on the way may lie, in blocks. */
    static final int LEVEL_BLOCKS = 4;
    /** How far apart the columns read on the way are, in blocks. */
    static final double STEP_BLOCKS = 2.0D;
    /** How far from the village's height a body on such a walk may stand before the walk ends, in blocks. */
    static final int OFF_LEVEL_BLOCKS = LEVEL_BLOCKS + 2;
    /**
     * How far above the higher end of a way a column's ground is still looked for, in blocks: a step or a low bank on the
     * way is ground, and the lowest roof over a standing body, whose block is this far above its feet, is not.
     */
    static final int HEADROOM_BLOCKS = 2;

    /** Why a way is refused, in words that follow the name of the goal. */
    enum Why {
        GOAL_OFF_LEVEL("it lies more than " + LEVEL_BLOCKS + " blocks from the village's height"),
        START_OFF_LEVEL("the walk would start more than " + LEVEL_BLOCKS + " blocks from the village's height"),
        NOT_READ("the ground on the way is not loaded"),
        GROUND_OFF_LEVEL("the ground on the way lies more than " + LEVEL_BLOCKS + " blocks from the village's height"),
        DROP("the way crosses a drop to more than " + LEVEL_BLOCKS + " blocks below the village's height"),
        DEEP_WATER("the way crosses water deeper than a body stands in"),
        WATER_AT_GOAL("it lies beside water deeper than a body stands in");

        private final String words;

        Why(final String words) {
            this.words = words;
        }

        /** @return the reason in words */
        String words() {
            return this.words;
        }
    }

    /**
     * A refused way.
     *
     * @param why the reason
     * @param x the block x of the column that refused it
     * @param z the block z of that column
     */
    record Refused(Why why, int x, int z) {
    }

    private final VillagerQuarrySites.Ground ground;

    /** @param ground the ground's top and its blocks, in loaded chunks only */
    VillagerLevelWay(final VillagerQuarrySites.Ground ground) {
        this.ground = Objects.requireNonNull(ground, "ground");
    }

    /**
     * @param world the village's world
     * @param villageY the village centre's height
     * @param from where the walk starts
     * @param goal where it goes
     * @return whether the goal and the straight way to it keep to the village's level, dry enough to wade
     */
    boolean level(final World world, final double villageY, final Location from, final Location goal) {
        return this.refused(world, villageY, from, goal).isEmpty();
    }

    /**
     * @param world the village's world
     * @param villageY the village centre's height
     * @param from where the walk starts: a place a body stands, the walker's own or the stop before
     * @param goal where it goes
     * @return why the goal or the straight way to it does not keep to the village's level, or empty when both do
     */
    Optional<Refused> refused(final World world, final double villageY, final Location from, final Location goal) {
        if (Math.abs(goal.getY() - villageY) > LEVEL_BLOCKS) {
            return Optional.of(new Refused(Why.GOAL_OFF_LEVEL, goal.getBlockX(), goal.getBlockZ()));
        }
        final double length = Math.hypot(goal.getX() - from.getX(), goal.getZ() - from.getZ());
        final int steps = Math.max(1, (int) Math.ceil(length / STEP_BLOCKS));
        // No ground is looked for above this feet height, so a roof or a crown over the way is none.
        final int ceiling = (int) Math.floor(Math.max(from.getY(), goal.getY())) + HEADROOM_BLOCKS;
        // The first feet height wholly under the level: ground there refuses the way, and open air there is a drop.
        final int lowest = (int) Math.floor(villageY - LEVEL_BLOCKS) - 1;
        for (int step = 0; step <= steps; step++) {
            final double share = step / (double) steps;
            final int x = (int) Math.floor(from.getX() + (goal.getX() - from.getX()) * share);
            final int z = (int) Math.floor(from.getZ() + (goal.getZ() - from.getZ()) * share);
            final Optional<Why> why = step == 0 ? this.start(world, villageY, from) : this.column(world, villageY, x, z, ceiling, lowest);
            if (why.isPresent()) {
                return Optional.of(new Refused(why.orElseThrow(), x, z));
            }
        }
        // Nor does it end beside water a body cannot stand in.
        return this.besideDeepWater(world, goal.getBlockX(), goal.getBlockZ())
            ? Optional.of(new Refused(Why.WATER_AT_GOAL, goal.getBlockX(), goal.getBlockZ())) : Optional.empty();
    }

    /** The way's first column: the body's own standing height, whatever stands over it, and no deep water it is in. */
    private Optional<Why> start(final World world, final double villageY, final Location from) {
        if (Math.abs(from.getY() - villageY) > LEVEL_BLOCKS) {
            return Optional.of(Why.START_OFF_LEVEL);
        }
        final Optional<String> feet = this.ground.key(world, from.getBlockX(), from.getBlockY(), from.getBlockZ());
        if (feet.isEmpty()) {
            return Optional.of(Why.NOT_READ);
        }
        return this.deepWater(world, from.getBlockX(), from.getBlockY(), from.getBlockZ()) ? Optional.of(Why.DEEP_WATER) : Optional.empty();
    }

    /**
     * One further column on the way: the highest place a body stands with its feet at or below {@code ceiling}, which must
     * lie at the village's level and be no deep water. With no such place down to {@code lowest}, open air there is a drop.
     */
    private Optional<Why> column(final World world, final double villageY, final int x, final int z, final int ceiling, final int lowest) {
        Optional<String> head = this.ground.key(world, x, ceiling + 1, z);
        Optional<String> feet = this.ground.key(world, x, ceiling, z);
        for (int y = ceiling; y >= lowest; y--) {
            final Optional<String> support = this.ground.key(world, x, y - 1, z);
            if (head.isEmpty() || feet.isEmpty() || support.isEmpty()) {
                return Optional.of(Why.NOT_READ);
            }
            if (!open(support.orElseThrow()) && open(feet.orElseThrow()) && open(head.orElseThrow())) {
                // The ground's top is the block a body stands on: its feet are one above.
                if (Math.abs(y - villageY) > LEVEL_BLOCKS) {
                    return Optional.of(Why.GROUND_OFF_LEVEL);
                }
                return this.deepWater(world, x, y - 1, z) ? Optional.of(Why.DEEP_WATER) : Optional.empty();
            }
            head = feet;
            feet = support;
        }
        // Nowhere to stand down to under the level: open air there is a pit or a cliff's foot; a column closed there is a
        // wall, a trunk or a rise, which a walker goes round and cannot fall into.
        return open(feet.orElseThrow()) ? Optional.of(Why.DROP) : Optional.empty();
    }

    /** Whether a body's feet or head pass a block on the way: {@link VillagerBodyCells#passable}, and leaves, as for the sky's top. */
    private static boolean open(final String key) {
        return VillagerBodyCells.passable(key) || key.endsWith("_leaves");
    }

    /**
     * Whether a goal lies in or beside water deeper than a body stands in: the nine columns at and round it, a column not
     * read counting as such water. Herding and gleaning ask it of an animal or an item, so no keeper or gleaner is sent to
     * a lake's edge (Minds, as director, 2026-11-15).
     *
     * @param world the goal's world
     * @param x the goal's block x
     * @param z the goal's block z
     * @return whether any of the nine columns holds deep water or was not read
     */
    boolean besideDeepWater(final World world, final int x, final int z) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                final Optional<Integer> top = this.ground.surface(world, x + dx, z + dz);
                if (top.isEmpty() || this.deepWater(world, x + dx, top.orElseThrow(), z + dz)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether a column's top is water over water, deeper than a body stands in; a column not read counts as deep. */
    private boolean deepWater(final World world, final int x, final int top, final int z) {
        final Optional<String> surface = this.ground.key(world, x, top, z);
        if (surface.isEmpty()) {
            return true;
        }
        if (!water(surface.orElseThrow())) {
            return false;
        }
        return this.ground.key(world, x, top - 1, z).map(VillagerLevelWay::water).orElse(true);
    }

    private static boolean water(final String key) {
        return "minecraft:water".equals(key) || "minecraft:bubble_column".equals(key);
    }

    /** @return whether a resident stands more than {@link #OFF_LEVEL_BLOCKS} from its village's height, or is not placed */
    static boolean offLevel(final VillagerResidentView view) {
        return view.position() == null || Math.abs(view.position().getY() - view.villageCenter().getY()) > OFF_LEVEL_BLOCKS;
    }
}
