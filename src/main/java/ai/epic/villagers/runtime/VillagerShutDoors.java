package ai.epic.villagers.runtime;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.type.Door;

/**
 * Finds barricaded doorways near a bed from the world alone, for {@link VillagerDoorBarricade} to
 * open when the house holding the bed is no longer surveyed (live 2026-10-28: a home's barricade
 * hides the house from Core's building survey, which needs an open doorway, and what was placed
 * lived in memory only, so after a restart Zara, Wyatt and Ivy stayed sealed in their houses, and
 * every walk and craft of theirs failed).
 *
 * <p>A doorway is barricaded when a door's lower half has, on either side along the way through
 * it (the door's facing), the cell at the door's height or the one above it filled with one of the
 * {@code barricade} blocks, as {@link VillagerDoorBarricade} places them; one block is enough, as a
 * standing body passes neither (live 2026-10-28: a barricade cleared only below kept Rina and Della
 * in, every walk out ending {@code no_route}). {@link #near}
 * looks within {@link #RADIUS_BLOCKS} across and {@link #HEIGHT_BLOCKS} up or down of a bed and
 * returns each such pair, the door's height first, whichever of the two holds the block. Reads only loaded chunks through {@link Cells}.
 * {@link #nearPoints} groups overlapping bed and chest boxes for one synchronous leftover check.
 * It preserves first discovery order. In that single synchronous Paper read, each candidate
 * chunk's availability is checked once. No chunk handle or state survives the call. Side cells
 * retain their own loaded check, including when they cross the door's chunk boundary. Server-thread only.</p>
 */
final class VillagerShutDoors {
    /**
     * Blocks across from a bed a barricaded door is looked for. Twelve reaches the door of a long room
     * (live 2026-11-12: at six, a door nine blocks from the two beds of a Fallowmere house was never
     * read, and its carpenter and miner stayed shut in behind two dirt blocks after a restart).
     */
    static final int RADIUS_BLOCKS = 12;
    /** Blocks above or below a bed a barricaded door is looked for. */
    static final int HEIGHT_BLOCKS = 2;
    private static final List<BlockFace> FACES = List.of(BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST);

    /** World reads, replaceable in tests. */
    interface Cells {
        /** @return the facing of a door's lower half at a cell, empty for anything else or an unloaded chunk */
        Optional<BlockFace> doorFacing(World world, int x, int y, int z);

        /** Whether this synchronous batch may read door candidates in the chunk. Adapters may retain per-cell checks. */
        default boolean surveyChunkLoaded(World world, int chunkX, int chunkZ) { return true; }

        /** Reads a candidate after this batch admitted its chunk. The default keeps the adapter's original checks. */
        default Optional<BlockFace> loadedDoorFacing(World world, int x, int y, int z) {
            return doorFacing(world, x, y, z);
        }

        /** @return the block key at a cell, empty text for an unloaded chunk */
        String key(World world, int x, int y, int z);
    }

    private final Cells cells;
    private final Set<String> barricade;

    /**
     * @param cells the world reads
     * @param barricade block keys a barricade is made of
     */
    VillagerShutDoors(final Cells cells, final Stream<String> barricade) {
        this.cells = cells;
        this.barricade = barricade.collect(Collectors.toUnmodifiableSet());
    }

    /**
     * @param world the bed's world
     * @param bedX bed x
     * @param bedY bed y
     * @param bedZ bed z
     * @return each barricaded doorway's two cells, the door's height first
     */
    List<List<int[]>> near(final World world, final int bedX, final int bedY, final int bedZ) {
        final List<List<int[]>> found = new ArrayList<>();
        for (int x = bedX - RADIUS_BLOCKS; x <= bedX + RADIUS_BLOCKS; x++) {
            for (int z = bedZ - RADIUS_BLOCKS; z <= bedZ + RADIUS_BLOCKS; z++) {
                for (int y = bedY - HEIGHT_BLOCKS; y <= bedY + HEIGHT_BLOCKS; y++) {
                    inspect(world, x, y, z, this.cells.doorFacing(world, x, y, z), found);
                }
            }
        }
        return List.copyOf(found);
    }

    /** Horizontal chunk coordinates within the one world of a batch. */
    private record Chunk(int x, int z) {}

    /** Availability and the visited heights of each column, discarded before this server-thread scan returns. */
    private record SurveyChunk(boolean loaded, Map<Integer, int[]> bands) {
        int[] columnMasks(int y) {
            return this.bands.computeIfAbsent(y >> 5, band -> new int[16 * 16]);
        }
    }

    /** Finds barricades in first-point, x, z, y and door-side order. The visited bands live for this call only. */
    List<List<int[]>> nearPoints(final World world, final List<int[]> points) {
        if (points.size() == 1) {
            final int[] point = points.getFirst();
            return near(world, point[0], point[1], point[2]);
        }
        final Map<Chunk, SurveyChunk> visited = new HashMap<>();
        final List<List<int[]>> found = new ArrayList<>();
        for (int[] point : points) {
            final int lowY = point[1] - HEIGHT_BLOCKS;
            final int highY = point[1] + HEIGHT_BLOCKS;
            final int lowerTop = Math.min(highY, lowY | 31);
            final int maxZ = point[2] + RADIUS_BLOCKS;
            for (int x = point[0] - RADIUS_BLOCKS; x <= point[0] + RADIUS_BLOCKS; x++) {
                // Look up the shared column masks once per chunk strip. A five-block column spans at most two bands.
                for (int z = point[2] - RADIUS_BLOCKS; z <= maxZ;) {
                    final int stripEnd = Math.min(maxZ, z | 15);
                    final Chunk key = new Chunk(x >> 4, z >> 4);
                    SurveyChunk chunk = visited.get(key);
                    if (chunk == null) {
                        chunk = surveyChunk(world, key);
                        visited.put(key, chunk);
                    }
                    if (!chunk.loaded()) {
                        z = stripEnd + 1;
                        continue;
                    }
                    final int[] lower = chunk.columnMasks(lowY);
                    final int[] upper = lowerTop < highY ? chunk.columnMasks(highY) : null;
                    for (; z <= stripEnd; z++) {
                        inspectNew(world, x, z, lowY, lowerTop, lower, found);
                        if (upper != null) {
                            inspectNew(world, x, z, lowerTop + 1, highY, upper, found);
                        }
                    }
                }
            }
        }
        return List.copyOf(found);
    }

    private SurveyChunk surveyChunk(final World world, final Chunk chunk) {
        return this.cells.surveyChunkLoaded(world, chunk.x(), chunk.z())
            ? new SurveyChunk(true, new HashMap<>()) : new SurveyChunk(false, Map.of());
    }

    private void inspectNew(final World world, final int x, final int z, final int lowY, final int highY,
                            final int[] masks, final List<List<int[]>> found) {
        final int column = (x & 15) * 16 + (z & 15);
        final int range = ((1 << (highY - lowY + 1)) - 1) << (lowY & 31);
        int unread = range & ~masks[column];
        masks[column] |= range;
        while (unread != 0) {
            final int y = (lowY & ~31) + Integer.numberOfTrailingZeros(unread);
            inspect(world, x, y, z, this.cells.loadedDoorFacing(world, x, y, z), found);
            unread &= unread - 1;
        }
    }

    private void inspect(final World world, final int x, final int y, final int z,
                         final Optional<BlockFace> facing, final List<List<int[]>> found) {
        if (facing.isEmpty()) {
            return;
        }
        for (int side : new int[] {1, -1}) {
            final int cx = x + side * facing.orElseThrow().getModX();
            final int cz = z + side * facing.orElseThrow().getModZ();
            if (this.barricade.contains(this.cells.key(world, cx, y, cz))
                || this.barricade.contains(this.cells.key(world, cx, y + 1, cz))) {
                found.add(List.of(new int[] {cx, y, cz}, new int[] {cx, y + 1, cz}));
            }
        }
    }

    /**
     * Lists every door's lower half near a point with what stands on either side of it, for an
     * operator's look at why a doorway is or is not taken for barricaded.
     *
     * @param world the point's world
     * @param px point x
     * @param py point y
     * @param pz point z
     * @return one line per door: its cell, its facing, and the block at the door's height and above
     *     it on each side along the way through
     */
    List<String> describe(final World world, final int px, final int py, final int pz) {
        final List<String> lines = new ArrayList<>();
        for (int x = px - RADIUS_BLOCKS; x <= px + RADIUS_BLOCKS; x++) {
            for (int z = pz - RADIUS_BLOCKS; z <= pz + RADIUS_BLOCKS; z++) {
                for (int y = py - HEIGHT_BLOCKS; y <= py + HEIGHT_BLOCKS; y++) {
                    final Optional<BlockFace> facing = this.cells.doorFacing(world, x, y, z);
                    if (facing.isEmpty()) {
                        continue;
                    }
                    final StringBuilder line = new StringBuilder("door " + x + "," + y + "," + z + " facing " + facing.orElseThrow());
                    for (int side : new int[] {1, -1}) {
                        final int cx = x + side * facing.orElseThrow().getModX();
                        final int cz = z + side * facing.orElseThrow().getModZ();
                        line.append("; ").append(cx).append(',').append(y).append(',').append(cz).append(' ')
                            .append(this.cells.key(world, cx, y, cz)).append(" under ").append(this.cells.key(world, cx, y + 1, cz));
                    }
                    lines.add(line.toString());
                }
            }
        }
        return lines;
    }

    /** @return Paper's blocks, read only in loaded chunks */
    static Cells paper() {
        return new Cells() {
            @Override
            public Optional<BlockFace> doorFacing(final World world, final int x, final int y, final int z) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                    return Optional.empty();
                }
                return loadedDoorFacing(world, x, y, z);
            }

            @Override
            public boolean surveyChunkLoaded(final World world, final int chunkX, final int chunkZ) {
                return world.isChunkLoaded(chunkX, chunkZ);
            }

            @Override
            public Optional<BlockFace> loadedDoorFacing(final World world, final int x, final int y, final int z) {
                final org.bukkit.block.Block block = world.getBlockAt(x, y, z);
                // The kind first: it is the cheap read, and nearly every cell near a bed is no door.
                return org.bukkit.Tag.DOORS.isTagged(block.getType()) && block.getBlockData() instanceof Door door
                    && door.getHalf() == Bisected.Half.BOTTOM && FACES.contains(door.getFacing())
                    ? Optional.of(door.getFacing())
                    : Optional.empty();
            }

            @Override
            public String key(final World world, final int x, final int y, final int z) {
                return world.isChunkLoaded(x >> 4, z >> 4) ? world.getBlockAt(x, y, z).getType().getKey().toString() : "";
            }
        };
    }
}
