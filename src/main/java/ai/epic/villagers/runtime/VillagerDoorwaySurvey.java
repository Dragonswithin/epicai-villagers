package ai.epic.villagers.runtime;

import ai.epic.core.api.WorldPosition;
import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.core.api.world.SurveyedDoorway;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Bisected;
import org.bukkit.block.data.type.Door;
import org.bukkit.block.data.type.Snow;

/**
 * Finds what blocks the way into a house through its door, through bounded Paper reads, for
 * {@link VillagerDoorwayClearing} (snow, leaves, plants and trees can shut
 * residents out of their homes, and they clear them only on the way to the door, never into a
 * wall).
 *
 * <p>A resident's home door ({@link #homeDoorway}) is a doorway of the building Core's survey
 * ({@link VillagerGatherBuildings#surveyed}) holds the bed in, the one nearest the bed. A house the
 * survey does not report, as one whose doorway is already shut by snow may not be, falls back to
 * the wooden door nearest the bed within {@link #HOME_DOOR_RADIUS_BLOCKS} across and
 * {@link #HOME_DOOR_RISE_BLOCKS} up or down; its outside is the side away from the bed. Fallback
 * columns are visited nearest first, retaining the original x/z/y tie order. One village decision
 * may share its loaded-cell passage reads across beds until it starts checking blockers. The way in
 * ({@link #blockers}) is the corridor straight out from the door: {@link #CORRIDOR_DEPTH} cells, at
 * feet and head height. It stops at the first cell whose feet block is something else, such as a
 * wall, a fence or stairs, so nothing beyond it is read. In that corridor a blocker is snow at least
 * {@link #SNOW_LAYERS_BLOCKING} layers deep, a snow or powder-snow block, leaves, a plant in the way
 * ({@link #PLANTS} and saplings), or the trunk of a tree: one straight column of one wood on soil
 * ({@code Tag.DIRT}) with no other log beside it, at most {@link #MAXIMUM_TRUNK_LOGS} logs. Such a
 * trunk is cut whole, top log first, so no log is left hanging; a log of a building (a log wall or
 * pillar, or one not on soil) is never a blocker. Cells in unloaded chunks are not read and end the
 * corridor, so no read here loads a chunk. Server-thread only.</p>
 */
public final class VillagerDoorwaySurvey {
    static final int HOME_DOOR_RADIUS_BLOCKS = 8;
    static final int HOME_DOOR_RISE_BLOCKS = 3;
    static final int CORRIDOR_DEPTH = 2;
    static final int SNOW_LAYERS_BLOCKING = 2;
    static final int MAXIMUM_TRUNK_LOGS = 8;
    /** Plants a resident cuts from its door's way, besides saplings. */
    static final Set<Material> PLANTS = Set.of(
        Material.VINE, Material.TALL_GRASS, Material.LARGE_FERN, Material.SWEET_BERRY_BUSH,
        Material.CAVE_VINES, Material.CAVE_VINES_PLANT, Material.GLOW_LICHEN, Material.COBWEB
    );

    /** What a doorway's corridor cares about in one block. */
    public enum CellKind {
        OPEN,
        DOOR,
        SNOW,
        LEAVES,
        PLANT,
        LOG,
        SOIL,
        OTHER,
        UNREAD
    }

    /** The horizontal axis a door's passage runs along. */
    public enum Axis {
        X,
        Z
    }

    /**
     * One block read.
     *
     * @param kind its class
     * @param key its namespaced key, which a world action must name
     * @param snowLayers the layers of a snow block of layers, otherwise 0
     * @param passage for a door's lower block, the axis its passage runs along
     */
    public record Cell(CellKind kind, String key, int snowLayers, Optional<Axis> passage) {
        /** Normalizes the passage. */
        public Cell {
            passage = passage == null ? Optional.empty() : passage;
        }
    }

    /** World read boundary, replaceable in tests. */
    @FunctionalInterface
    public interface CellReader {
        /** @return one block's class and key, {@link CellKind#UNREAD} in an unloaded chunk */
        Cell cell(World world, int x, int y, int z);

        /** Reads just the passage axis of a lower wooden door in a loaded cell. */
        default Optional<Axis> passage(World world, int x, int y, int z) {
            return cell(world, x, y, z).passage();
        }
    }

    /**
     * A door to keep clear.
     *
     * @param x the door's lower block X
     * @param y the door's lower block Y, the corridor's feet height
     * @param z the door's lower block Z
     * @param stepX the X step from the door to the outside, -1, 0 or 1
     * @param stepZ the Z step from the door to the outside, -1, 0 or 1
     */
    public record Doorway(int x, int y, int z, int stepX, int stepZ) {
        /**
         * Reads a surveyed doorway.
         *
         * @param doorway a doorway Core's survey reported
         * @return the door and its step to the outside cell
         */
        static Doorway of(final SurveyedDoorway doorway) {
            final int x = floor(doorway.door().x());
            final int z = floor(doorway.door().z());
            return new Doorway(
                x, floor(doorway.door().y()), z,
                Integer.signum(floor(doorway.outside().x()) - x), Integer.signum(floor(doorway.outside().z()) - z)
            );
        }

        /** @return the door's cell as x,y,z */
        String cell() {
            return this.x + "," + this.y + "," + this.z;
        }
    }

    /**
     * One block to clear from a doorway's way.
     *
     * @param x block X
     * @param y block Y
     * @param z block Z
     * @param kind snow, leaves, plant or log
     * @param key its namespaced key when read
     */
    public record Blocker(int x, int y, int z, CellKind kind, String key) {
    }

    private final CellReader reader;

    /**
     * Creates the survey.
     *
     * @param reader world reads
     */
    public VillagerDoorwaySurvey(final CellReader reader) {
        this.reader = java.util.Objects.requireNonNull(reader, "reader");
    }

    /** @return the production reader over Paper blocks */
    public static CellReader paper() {
        return new CellReader() {
            @Override public Cell cell(World world, int x, int y, int z) {
                return readCell(world, x, y, z);
            }

            @Override public Optional<Axis> passage(World world, int x, int y, int z) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) return Optional.empty();
                var block = world.getBlockAt(x, y, z);
                if (Tag.WOODEN_DOORS.isTagged(block.getType()) && block.getBlockData() instanceof Door door
                        && door.getHalf() == Bisected.Half.BOTTOM) return Optional.of(axis(door));
                return Optional.empty();
            }
        };
    }

    private static Axis axis(Door door) {
        var facing = door.getFacing();
        return facing == BlockFace.EAST || facing == BlockFace.WEST ? Axis.X : Axis.Z;
    }

    private static Cell readCell(World world, int x, int y, int z) {
        if (!world.isChunkLoaded(x >> 4, z >> 4)) {
            return new Cell(CellKind.UNREAD, "", 0, Optional.empty());
        }
        final Block block = world.getBlockAt(x, y, z);
        final Material type = block.getType();
        final String key = type.getKey().toString();
        if (type.isAir()) {
            return new Cell(CellKind.OPEN, key, 0, Optional.empty());
        }
        if (block.getBlockData() instanceof Door door) {
            final Optional<Axis> passage = door.getHalf() == Bisected.Half.BOTTOM && Tag.WOODEN_DOORS.isTagged(type)
                ? Optional.of(axis(door))
                : Optional.empty();
            return new Cell(CellKind.DOOR, key, 0, passage);
        }
        if (block.getBlockData() instanceof Snow snow) {
            return new Cell(CellKind.SNOW, key, snow.getLayers(), Optional.empty());
        }
        final CellKind kind = type == Material.SNOW_BLOCK || type == Material.POWDER_SNOW ? CellKind.SNOW
            : Tag.LEAVES.isTagged(type) ? CellKind.LEAVES
            : PLANTS.contains(type) || Tag.SAPLINGS.isTagged(type) ? CellKind.PLANT
            : Tag.LOGS.isTagged(type) ? CellKind.LOG
            : Tag.DIRT.isTagged(type) ? CellKind.SOIL
            : block.isPassable() ? CellKind.OPEN
            : CellKind.OTHER;
        return new Cell(kind, key, kind == CellKind.SNOW ? 8 : 0, Optional.empty());
    }

    /** Horizontal search order is fixed for every home. Vertical ties keep the lowest candidate. */
    private record Offset(int x, int z) {
        int distanceSquared() { return x * x + z * z; }
    }

    private static final List<Offset> NEAREST_COLUMNS = nearestColumns();

    private static List<Offset> nearestColumns() {
        var columns = new ArrayList<Offset>();
        for (int x = -HOME_DOOR_RADIUS_BLOCKS; x <= HOME_DOOR_RADIUS_BLOCKS; x++) {
            for (int z = -HOME_DOOR_RADIUS_BLOCKS; z <= HOME_DOOR_RADIUS_BLOCKS; z++) columns.add(new Offset(x,z));
        }
        columns.sort(Comparator.comparingInt(Offset::distanceSquared).thenComparingInt(Offset::x).thenComparingInt(Offset::z));
        return List.copyOf(columns);
    }

    /** Physical fallback read; a search over several homes may reuse it only before any world action. */
    @FunctionalInterface
    interface Passages {
        Optional<Axis> at(World world, int x, int y, int z);
    }

    /** The identity of a single loaded-world 16-block section. */
    private record Section(World world, int x, int y, int z) { }

    /** Ephemeral results for overlapping homes in one village list. Four values distinguish unobserved,
     * no lower wooden door, and the two physical passage axes. One section lookup serves adjacent cells. */
    Passages sharedHomePassages() {
        return new Passages() {
            private static final byte NONE = 1, ALONG_X = 2, ALONG_Z = 3;
            private final Map<Section, byte[]> sections = new HashMap<>();
            private Section previous;
            private byte[] cells;

            @Override public Optional<Axis> at(World world, int x, int y, int z) {
                int sx = x >> 4, sy = y >> 4, sz = z >> 4;
                if (previous == null || previous.world() != world || previous.x() != sx || previous.y() != sy || previous.z() != sz) {
                    previous = new Section(world,sx,sy,sz);
                    cells = sections.computeIfAbsent(previous, unused -> new byte[16 * 16 * 16]);
                }
                int index = ((z & 15) << 8) | ((x & 15) << 4) | (y & 15);
                byte result = cells[index];
                if (result == 0) {
                    var door = reader.passage(world,x,y,z);
                    result = door.isEmpty() ? NONE : door.get() == Axis.X ? ALONG_X : ALONG_Z;
                    cells[index] = result;
                }
                return result == NONE ? Optional.empty() : Optional.of(result == ALONG_X ? Axis.X : Axis.Z);
            }
        };
    }

    /**
     * Finds a resident's home door.
     *
     * @param world the bed's world
     * @param bedX bed X
     * @param bedY bed Y
     * @param bedZ bed Z
     * @param buildings the buildings Core's latest survey of the village reported
     * @return the door nearest the bed of the building holding it, else the nearest wooden door
     */
    public Optional<Doorway> homeDoorway(
        final World world,
        final int bedX,
        final int bedY,
        final int bedZ,
        final List<SurveyedBuilding> buildings
    ) {
        return homeDoorway(world,bedX,bedY,bedZ,buildings,reader::passage);
    }

    Optional<Doorway> homeDoorway(World world, int bedX, int bedY, int bedZ,
                                  List<SurveyedBuilding> buildings, Passages passages) {
        final Comparator<Doorway> nearest = Comparator.comparingDouble(door -> square(door.x() - bedX, door.z() - bedZ));
        final Optional<Doorway> surveyed = buildings.stream()
            .filter(building -> holds(building, bedX, bedY, bedZ))
            .flatMap(building -> building.doorways().stream())
            .filter(SurveyedDoorway::handOpenable)
            .map(Doorway::of)
            .min(nearest);
        if (surveyed.isPresent()) {
            return surveyed;
        }
        for (var column : NEAREST_COLUMNS) {
            int x = bedX + column.x(), z = bedZ + column.z();
            for (int dy = -HOME_DOOR_RISE_BLOCKS; dy <= HOME_DOOR_RISE_BLOCKS; dy++) {
                int y = bedY + dy;
                var passage = passages.at(world,x,y,z);
                if (passage.isPresent()) return Optional.of(outward(x,y,z,passage.get(),bedX,bedZ));
            }
        }
        return Optional.empty();
    }

    /**
     * Lists what blocks a doorway's way in, in the order to clear it.
     *
     * @param world the door's world
     * @param doorway the door
     * @return the blockers, nearest the door first and each trunk top log first
     */
    public List<Blocker> blockers(final World world, final Doorway doorway) {
        final List<Blocker> found = new ArrayList<>();
        for (int depth = 1; depth <= CORRIDOR_DEPTH; depth++) {
            final int x = doorway.x() + doorway.stepX() * depth;
            final int z = doorway.z() + doorway.stepZ() * depth;
            final Cell feet = this.reader.cell(world, x, doorway.y(), z);
            if (feet.kind() == CellKind.UNREAD || feet.kind() == CellKind.OTHER || feet.kind() == CellKind.DOOR
                || feet.kind() == CellKind.SOIL) {
                break;
            }
            for (int y = doorway.y(); y <= doorway.y() + 1; y++) {
                final Cell cell = y == doorway.y() ? feet : this.reader.cell(world, x, y, z);
                if (cell.kind() == CellKind.LOG) {
                    this.trunk(world, x, y, z, cell.key()).stream()
                        .filter(log -> found.stream().noneMatch(known -> same(known, log)))
                        .forEach(found::add);
                } else if (blocks(cell)) {
                    found.add(new Blocker(x, y, z, cell.kind(), cell.key()));
                }
            }
        }
        return List.copyOf(found);
    }

    /**
     * Whether a read block shuts a doorway's way: deep snow, a snow block, leaves or a plant.
     * A log counts only as part of a trunk ({@link #blockers}).
     *
     * @param cell the read block
     * @return true when a resident clears it
     */
    static boolean blocks(final Cell cell) {
        return switch (cell.kind()) {
            case SNOW -> cell.snowLayers() >= SNOW_LAYERS_BLOCKING;
            case LEAVES, PLANT -> true;
            default -> false;
        };
    }

    /** The logs of a natural trunk through a cell, top first, or none when it is not one. */
    private List<Blocker> trunk(final World world, final int x, final int y, final int z, final String key) {
        int base = y;
        while (base > y - MAXIMUM_TRUNK_LOGS && this.log(world, x, base - 1, z, key)) {
            base--;
        }
        int top = y;
        while (top - base + 1 < MAXIMUM_TRUNK_LOGS && this.log(world, x, top + 1, z, key)) {
            top++;
        }
        if (this.log(world, x, top + 1, z, key) || this.reader.cell(world, x, base - 1, z).kind() != CellKind.SOIL) {
            return List.of();
        }
        for (int level = base; level <= top; level++) {
            for (int[] side : new int[][] {{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
                if (this.reader.cell(world, x + side[0], level, z + side[1]).kind() == CellKind.LOG) {
                    return List.of();
                }
            }
        }
        final List<Blocker> logs = new ArrayList<>();
        for (int level = top; level >= base; level--) {
            logs.add(new Blocker(x, level, z, CellKind.LOG, key));
        }
        return logs;
    }

    private boolean log(final World world, final int x, final int y, final int z, final String key) {
        final Cell cell = this.reader.cell(world, x, y, z);
        return cell.kind() == CellKind.LOG && cell.key().equals(key);
    }

    /** A door's step to the outside: the side of its passage away from the bed. */
    static Doorway outward(final int x, final int y, final int z, final Axis axis, final int bedX, final int bedZ) {
        final int stepX = axis == Axis.X ? 1 : 0;
        final int stepZ = axis == Axis.Z ? 1 : 0;
        final boolean forward = square(x + stepX - bedX, z + stepZ - bedZ) >= square(x - stepX - bedX, z - stepZ - bedZ);
        return forward ? new Doorway(x, y, z, stepX, stepZ) : new Doorway(x, y, z, -stepX, -stepZ);
    }

    private static boolean holds(final SurveyedBuilding building, final int x, final int y, final int z) {
        final WorldPosition low = building.minimum();
        final WorldPosition high = building.maximum();
        return x >= floor(low.x()) && x <= floor(high.x()) && y >= floor(low.y()) && y <= floor(high.y())
            && z >= floor(low.z()) && z <= floor(high.z());
    }

    private static boolean same(final Blocker first, final Blocker second) {
        return first.x() == second.x() && first.y() == second.y() && first.z() == second.z();
    }

    private static double square(final int dx, final int dz) {
        return (double) dx * dx + (double) dz * dz;
    }

    private static int floor(final double value) {
        return (int) Math.floor(value);
    }
}
