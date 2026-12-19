package ai.epic.villagers.runtime;

import ai.epic.core.api.world.SurveyedBuilding;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.bukkit.World;

/** Bounded loaded indoor floor search preserving every doorway and every bed's floor approach. */
final class VillagerPersonalStorageSites {
    record Cell(int x, int y, int z) {
        Cell offset(int dx, int dz) { return new Cell(x + dx, y, z + dz); }
        List<Cell> neighbours() { return List.of(offset(1, 0), offset(-1, 0), offset(0, 1), offset(0, -1)); }
    }
    interface Cells {
        Optional<String> key(World world, Cell cell);
        boolean support(World world, Cell cell);
        boolean roof(World world, Cell cell);
    }
    private final Cells cells;
    VillagerPersonalStorageSites(Cells cells) { this.cells = cells; }

    Optional<Cell> choose(World world, SurveyedBuilding house, Cell bed, Set<Cell> reserved, Set<Cell> beds) {
        int minX = (int) Math.floor(house.minimum().x()), maxX = (int) Math.floor(house.maximum().x());
        int minZ = (int) Math.floor(house.minimum().z()), maxZ = (int) Math.floor(house.maximum().z());
        if (!world.getUID().equals(house.minimum().worldId()) || maxX < minX || maxZ < minZ
            || (long) (maxX - minX + 1) * (maxZ - minZ + 1) > 256) return Optional.empty();
        Set<Cell> floor = new HashSet<>();
        Set<Cell> protectedBeds = new HashSet<>(beds);
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                Cell at = new Cell(x, bed.y(), z);
                var key = cells.key(world, at);
                if (key.filter(value -> value.endsWith("_bed")).isPresent()) protectedBeds.add(at);
                if (key.filter("minecraft:air"::equals).isPresent()
                    && cells.key(world, new Cell(x, bed.y() + 1, z)).filter("minecraft:air"::equals).isPresent()
                    && cells.support(world, new Cell(x, bed.y() - 1, z))) floor.add(at);
            }
        }
        floor.removeAll(reserved);
        List<Cell> doors = house.doorways().stream().map(door -> new Cell((int) Math.floor(door.inside().x()),
            (int) Math.floor(door.inside().y()), (int) Math.floor(door.inside().z()))).distinct().toList();
        if (doors.isEmpty() || !floor.containsAll(doors)) return Optional.empty();
        List<Cell> choices = new ArrayList<>(floor);
        choices.sort(Comparator.comparingInt((Cell cell) -> Math.abs(cell.x() - bed.x()) + Math.abs(cell.z() - bed.z()))
            .thenComparingInt(Cell::x).thenComparingInt(Cell::z));
        for (Cell choice : choices) {
            if (doors.contains(choice) || protectedBeds.contains(choice) || !cells.roof(world, choice)
                || choice.neighbours().stream().anyMatch(next -> cells.key(world, next)
                    .map(key -> key.equals("minecraft:chest") || key.equals("minecraft:trapped_chest")).orElse(true))) continue;
            Set<Cell> remaining = new HashSet<>(floor);
            remaining.remove(choice);
            Set<Cell> reached = connected(doors.getFirst(), remaining);
            if (reached.containsAll(doors) && protectedBeds.stream().allMatch(other -> other.neighbours().stream().anyMatch(reached::contains))
                && choice.neighbours().stream().anyMatch(reached::contains)) return Optional.of(choice);
        }
        return Optional.empty();
    }

    static Set<Cell> connected(Cell start, Set<Cell> floor) {
        Set<Cell> visited = new HashSet<>();
        ArrayDeque<Cell> queue = new ArrayDeque<>();
        if (floor.contains(start)) { visited.add(start); queue.add(start); }
        while (!queue.isEmpty()) {
            for (Cell next : queue.removeFirst().neighbours()) if (floor.contains(next) && visited.add(next)) queue.add(next);
        }
        return visited;
    }

    static Cells paper() {
        return new Cells() {
            private Optional<org.bukkit.block.Block> block(World world, Cell cell) {
                return cell.y() >= world.getMinHeight() && cell.y() < world.getMaxHeight()
                    && world.isChunkLoaded(cell.x() >> 4, cell.z() >> 4)
                    ? Optional.of(world.getBlockAt(cell.x(), cell.y(), cell.z())) : Optional.empty();
            }
            public Optional<String> key(World world, Cell cell) { return block(world, cell).map(block -> block.getType().getKey().toString()); }
            public boolean support(World world, Cell cell) {
                return block(world, cell).map(block -> block.getCollisionShape().getBoundingBoxes().stream().anyMatch(box ->
                    box.getMinX() <= 0 && box.getMaxX() >= 1 && box.getMinZ() <= 0 && box.getMaxZ() >= 1 && box.getMaxY() == 1)).orElse(false);
            }
            public boolean roof(World world, Cell cell) {
                for (int y = cell.y() + 2; y <= cell.y() + 6; y++) {
                    var roof = block(world, new Cell(cell.x(), y, cell.z()));
                    if (roof.isEmpty()) return false;
                    if (!roof.get().isPassable()) return true;
                }
                return false;
            }
        };
    }
}
