package ai.epic.villagers.farm;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The village farm plots a farmer lays out, after vanilla's village farms (copy the
 * plots of the vanilla villages, matched to the village type and mixed in size, one crop each,
 * outside the wall).
 *
 * <p>A {@link Size#SMALL} plot is 9 blocks across x by 9 along z: a frame of the village's frame
 * block round its edge, inside it one water channel down the middle (x = 4) between two strips of
 * farmland three wide. A {@link Size#LARGE} plot is 13 by 9 with two channels (x = 4 and x = 8)
 * between three strips. Every cell lies on the plot's level, the frame, farmland and water all in
 * the same layer as vanilla's, with the space above them cleared. {@link #frameBlock} is the
 * village type's log (oak on the plains, spruce in the taiga and snow, acacia on the savanna) or
 * sandstone in the desert; a village that holds none and gets none frames a plot with one of {@link #FALLBACK_FRAMES}
 * instead, which the plot keeps as built. A {@link Size#ROW} is a row of sweet berry bushes 9 blocks along x on
 * plain ground (berries are seeds too, planted as a row in the farm area), every
 * cell {@link Role#BUSH}.</p>
 *
 * <p>A plot at water ({@code INLET_NORTH} and its three siblings; for villages that
 * cannot make a bucket) is 9 by 9 like the small one, laid so that the middle block of the named
 * edge has natural water right beside it at the plot's level ({@link #waterBeside}). That block is
 * left out of the frame ({@link Role#MOUTH}) and the channel runs from it straight across the plot,
 * dug and never poured ({@link Role#FLOW}): the water runs in by itself. Water runs seven blocks
 * from its source, the mouth being the first, so the channel is {@link #FLOW_CELLS} long and the
 * last block of its line is farmland; every farmland cell still lies within the four blocks at
 * which water keeps it moist. The mouth is the last cell of the build order, so the plot is whole
 * before water enters it. Pure and Bukkit-free.</p>
 */
public final class VillagerFarmLayout {
    /** A plot's size. */
    public enum Size {
        /** 9 by 9, one channel. */
        SMALL(9, 9, List.of(4)),
        /** 13 by 9, two channels. */
        LARGE(13, 9, List.of(4, 8)),
        /** 9 by 1, a row of berry bushes. */
        ROW(9, 1, List.of()),
        /** 9 by 9 at water lying off its north edge (lower z), the channel running south from the mouth. */
        INLET_NORTH(9, 9, List.of()),
        /** 9 by 9 at water lying off its south edge. */
        INLET_SOUTH(9, 9, List.of()),
        /** 9 by 9 at water lying off its west edge (lower x). */
        INLET_WEST(9, 9, List.of()),
        /** 9 by 9 at water lying off its east edge. */
        INLET_EAST(9, 9, List.of());

        private final int width;
        private final int depth;
        private final List<Integer> channels;

        Size(final int width, final int depth, final List<Integer> channels) {
            this.width = width;
            this.depth = depth;
            this.channels = List.copyOf(channels);
        }

        /** @return blocks along x */
        public int width() {
            return this.width;
        }

        /** @return blocks along z */
        public int depth() {
            return this.depth;
        }

        /** @return whether this is a plot at water, its channel fed through a mouth in its frame */
        public boolean inlet() {
            return this == INLET_NORTH || this == INLET_SOUTH || this == INLET_WEST || this == INLET_EAST;
        }
    }

    /** What one plot cell holds when built. */
    public enum Role {
        /** The frame block round the edge. */
        FRAME,
        /** A water source in a channel. */
        WATER,
        /** A channel block of a plot at water: dug and left open for the water that runs in. */
        FLOW,
        /** The block left out of the frame of a plot at water, through which the water enters. */
        MOUTH,
        /** Farmland with the plot's crop. */
        SOIL,
        /** Plain ground with a sweet berry bush on it. */
        BUSH
    }

    /**
     * One plot cell.
     *
     * @param x block x
     * @param z block z
     * @param role what it holds
     */
    public record Cell(int x, int z, Role role) {
    }

    /** How many channel blocks behind the mouth running water reaches: seven from its source, less the mouth. */
    public static final int FLOW_CELLS = 6;

    private VillagerFarmLayout() {
    }

    /**
     * Names the column a plot at water opens on: the one right outside its mouth.
     *
     * @param minX the plot's lowest x
     * @param minZ the plot's lowest z
     * @param size a plot at water
     * @return that column's x and z
     */
    public static int[] waterBeside(final int minX, final int minZ, final Size size) {
        return switch (size) {
            case INLET_NORTH -> new int[] {minX + 4, minZ - 1};
            case INLET_SOUTH -> new int[] {minX + 4, minZ + 9};
            case INLET_WEST -> new int[] {minX - 1, minZ + 4};
            case INLET_EAST -> new int[] {minX + 9, minZ + 4};
            default -> throw new IllegalArgumentException("Not a plot at water: " + size);
        };
    }

    /** How far behind the mouth a cell lies on the channel's line of a plot at water, 0 the mouth; -1 off the line. */
    private static int alongChannel(final Size size, final int dx, final int dz) {
        return switch (size) {
            case INLET_NORTH -> dx == 4 ? dz : -1;
            case INLET_SOUTH -> dx == 4 ? 8 - dz : -1;
            case INLET_WEST -> dz == 4 ? dx : -1;
            case INLET_EAST -> dz == 4 ? 8 - dx : -1;
            default -> -1;
        };
    }

    /**
     * Chooses a crop plot's size so a village's plots are mixed: the first small, then large, then by turns.
     *
     * @param plotNumber the plot's number among its village's crop plots, from 0
     * @return its size
     */
    public static Size size(final int plotNumber) {
        return plotNumber % 2 == 0 ? Size.SMALL : Size.LARGE;
    }

    /**
     * Tests one relative coordinate against the same shape used by the builder, including the
     * water inlet and berry row. Coordinates outside the recorded plot cannot be frame cells.
     */
    public static boolean isFrame(final Size size, final int dx, final int dz) {
        return dx >= 0 && dz >= 0 && dx < size.width && dz < size.depth && roleAt(size, dx, dz) == Role.FRAME;
    }

    private static Role roleAt(final Size size, final int dx, final int dz) {
        final boolean edge = dx == 0 || dz == 0 || dx == size.width - 1 || dz == size.depth - 1;
        final int along = alongChannel(size, dx, dz);
        return size == Size.ROW ? Role.BUSH
            : along == 0 ? Role.MOUTH
            : edge ? Role.FRAME
            : along > 0 && along <= FLOW_CELLS ? Role.FLOW
            : size.channels.contains(dx) ? Role.WATER : Role.SOIL;
    }

    /**
     * Lays a plot's cells out in build order: the frame, then the water or the dug channel, then the farmland or
     * bushes, and last the mouth of a plot at water.
     *
     * @param minX the plot's lowest x
     * @param minZ the plot's lowest z
     * @param size its size
     * @return every cell
     */
    public static List<Cell> cells(final int minX, final int minZ, final Size size) {
        final List<Cell> frame = new ArrayList<>();
        final List<Cell> water = new ArrayList<>();
        final List<Cell> soil = new ArrayList<>();
        final List<Cell> mouth = new ArrayList<>();
        for (int dx = 0; dx < size.width; dx++) {
            for (int dz = 0; dz < size.depth; dz++) {
                final Role role = roleAt(size, dx, dz);
                final Cell cell = new Cell(minX + dx, minZ + dz, role);
                (role == Role.FRAME ? frame : role == Role.WATER || role == Role.FLOW ? water : role == Role.MOUTH ? mouth : soil).add(cell);
            }
        }
        final List<Cell> all = new ArrayList<>(frame);
        all.addAll(water);
        all.addAll(soil);
        all.addAll(mouth);
        return List.copyOf(all);
    }

    /**
     * The plain blocks a plot is framed with when its village holds none of its own frame block and nobody brought any,
     * in the order they are chosen among those the village holds a whole frame's worth of ("Another plain block"; the list is the
     * builder's): dirt first, the pit's own yield and what shuts doors where wood is short; sand next, the desert's
     * ground, gathered by hand; then cobblestone, held from a quarry. None needs a tool to place, and none is taken from a
     * house or a path. Sand stands on what lies under it: a frame cell's ground is filled with dirt before its frame is set.
     * Last, a log of another wood than its own (live 2026-11-15: the 775 village's plot waited for acacia logs while its
     * chests stood at their log cap of other logs, so its forester felled none).
     */
    public static final List<String> FALLBACK_FRAMES = List.of(
        "minecraft:dirt", "minecraft:coarse_dirt", "minecraft:sand", "minecraft:red_sand", "minecraft:cobblestone",
        "minecraft:cobbled_deepslate", "minecraft:oak_log", "minecraft:spruce_log", "minecraft:birch_log", "minecraft:jungle_log",
        "minecraft:acacia_log", "minecraft:dark_oak_log", "minecraft:mangrove_log", "minecraft:cherry_log", "minecraft:pale_oak_log");

    /**
     * Picks the frame block of a village's plots from the biome at its center.
     *
     * @param biomeKey the namespaced biome key
     * @return the block key
     */
    public static String frameBlock(final String biomeKey) {
        final String biome = biomeKey == null ? "" : biomeKey.toLowerCase(Locale.ROOT);
        if (biome.contains("desert") || biome.contains("badlands")) {
            return "minecraft:sandstone";
        }
        if (biome.contains("savanna")) {
            return "minecraft:acacia_log";
        }
        if (biome.contains("taiga") || biome.contains("snowy") || biome.contains("ice") || biome.contains("frozen")
            || biome.contains("grove")) {
            return "minecraft:spruce_log";
        }
        return "minecraft:oak_log";
    }
}
