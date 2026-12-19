package ai.epic.villagers.runtime;

import ai.epic.villagers.plan.VillagerGroundBlocks;
import ai.epic.villagers.plan.VillagerGroundDamageStore.Cell;
import ai.epic.villagers.plan.VillagerRepairItems;
import ai.epic.villagers.runtime.VillagerGroundRepairLoads.Point;
import ai.epic.villagers.runtime.VillagerVillagePlans.Missing;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.function.Predicate;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Orders the current placeable bottom cells of a village ground journal for {@link VillagerRepairs}.
 * The raw journal, chosen fill and smelter state identify the resolved block states. A cell that carries
 * something the village builds or keeps, or the lowest hole under one, comes before open ground
 * ({@link VillagerGroundSupports}, asked once a cell when the order is ranked); within each the lowest first
 * and then the nearest the center. Journal order breaks
 * distance ties. A predicted order becomes usable only when all inputs still match on the server thread.
 * Reservations, backoff and distances to builders' current supply sites are applied on the server
 * thread for each selection. After a selection needs filtering, {@link VillagerGroundPreparations}
 * builds a coordinate index in bounded pages between duties. A partially built index is never used
 * for a decision. It belongs to this exact immutable bottom order. The owner drops the retained order on village removal and shutdown.
 */
final class VillagerGroundOrder {
    private final List<Cell> rows;
    final VillagerGroundDamage.Journal journal;
    final Optional<String> fill;
    final boolean smelts;
    private final World world;
    private final double centerX;
    private final double centerY;
    private final double centerZ;
    private final List<Missing> bottom;
    private final int unfilled;
    private boolean needsCoordinates;
    private Coordinates coordinates;

    /** A bounded unit of pure index preparation on a spare server tick. */
    static final int COORDINATES_PER_PAGE = 128;

    /** Maps exact live reservation strings and continuation positions to this order's stable ranks. */
    private static final class Coordinates {
        final String village;
        final Map<String, Integer> at = new HashMap<>();
        final Map<String, Integer> above = new HashMap<>();
        final Map<Point, Integer> points = new HashMap<>();
        int built;
        Coordinates(String village) { this.village = village; }
    }

    /** Original distance for one exposed cell and whether it is open ground, calculated once when its geometry is ranked. */
    private record Ranked(Missing block, double distance, boolean open) { }

    /**
     * @param carries whether a cell carries something the village builds or keeps, which ranks it, or the lowest hole
     *     of its column, ahead of open ground
     */
    VillagerGroundOrder(VillagerGroundDamage.Journal journal, Optional<String> fill, boolean smelts,
            World world, Location center, Predicate<Point> carries) {
        this.journal = journal;
        this.fill = fill;
        this.smelts = smelts;
        this.rows = VillagerGroundDamage.resolve(journal.rows(), smelts, fill);
        this.world = world;
        this.centerX = center.getX();
        this.centerY = center.getY();
        this.centerZ = center.getZ();
        final Set<Point> holes = new HashSet<>();
        final List<Missing> placeable = new ArrayList<>();
        final Map<String, Boolean> placeableStates = new HashMap<>();
        int unresolved = 0;
        for (Cell cell : rows) {
            final boolean needsFill = VillagerGroundBlocks.FILL.equals(cell.blockData());
            if (needsFill) unresolved++;
            if (placeableStates.computeIfAbsent(cell.blockData(), data -> VillagerRepairItems.item(data).isPresent())) {
                placeable.add(new Missing(cell.x(), cell.y(), cell.z(), cell.blockData()));
            } else if (!needsFill) {
                continue;
            }
            holes.add(new Point(cell.x(), cell.y(), cell.z()));
        }
        this.unfilled = unresolved;
        // Live 2026-11-29 on the test server: Stonefield's sheep pen waited all day on its cratered ground at y 82 ("Farmer pen
        // ... waits: support_unavailable_or_changed") while the lowest-first queue mended no cell above y 75. A column
        // is filled from the bottom, so the hole a carrying cell rests on is what comes first.
        final Set<Point> first = new HashSet<>();
        for (Point hole : holes) {
            if (carries.test(hole)) {
                Point lowest = hole;
                for (Point below = below(lowest); holes.contains(below); below = below(lowest)) lowest = below;
                first.add(lowest);
            }
        }
        this.bottom = placeable.stream()
            .filter(block -> !holes.contains(new Point(block.x(), block.y() - 1, block.z())))
            .map(block -> new Ranked(block, center.distanceSquared(new Location(world, block.x(), block.y(), block.z())),
                !first.contains(point(block))))
            .sorted(Comparator.comparing(Ranked::open).thenComparingInt(rank -> rank.block().y()).thenComparingDouble(Ranked::distance))
            .map(Ranked::block).toList();
    }

    List<Cell> rows() {
        return rows;
    }

    boolean sameCenter(World world, Location center) {
        return this.world == world && center.getWorld() == world && centerX == center.getX()
            && centerY == center.getY() && centerZ == center.getZ();
    }

    /** Number of exposed, placeable rows in the order returned to the builder, before reservations. */
    int rankedCount() {
        return bottom.size();
    }

    int unfilled() {
        return unfilled;
    }

    boolean needsAvailabilityPage() {
        return needsCoordinates && (coordinates == null || coordinates.built < bottom.size());
    }

    /** Once a real selection used this capability, a replacement order may prepare it too. */
    void inheritAvailabilityDemand(VillagerGroundOrder prior) {
        needsCoordinates = prior.needsCoordinates && !bottom.isEmpty();
    }

    /** Called only by the existing between-duty callback. Returns true while another page remains. */
    boolean prepareAvailabilityPage(String village) {
        if (coordinates == null) coordinates = new Coordinates(village);
        final int end = coordinates.built + Math.min(COORDINATES_PER_PAGE, bottom.size() - coordinates.built);
        while (coordinates.built < end) {
            final int i = coordinates.built++;
            final Missing cell = bottom.get(i);
            coordinates.at.put(village + "|" + cell.x() + "," + cell.y() + "," + cell.z(), i);
            coordinates.above.put(village + "|" + cell.x() + "," + (cell.y() - 1) + "," + cell.z(), i);
            coordinates.points.put(point(cell), i);
        }
        return coordinates.built < bottom.size();
    }

    /** Keep the original priority for an already supplied site and the insertion order on exact ties. */
    List<Missing> available(String village, Set<String> taken, Set<String> skipped, Map<Point, Double> nearby) {
        if (taken.isEmpty() && skipped.isEmpty() && nearby.isEmpty()) return bottom;
        // For a large changing exclusion set the original bottom walk can be cheaper.
        if ((long) taken.size() + skipped.size() + nearby.size() <= bottom.size()) {
            needsCoordinates = true;
            if (coordinates != null && coordinates.built == bottom.size() && coordinates.village.equals(village)) {
                return indexed(taken, skipped, nearby);
            }
        }
        final List<Missing> ordinary = new ArrayList<>();
        final List<Missing> continuing = new ArrayList<>();
        for (Missing cell : bottom) {
            if (!taken.isEmpty() || !skipped.isEmpty()) {
                final String key = village + "|" + cell.x() + "," + cell.y() + "," + cell.z();
                if (skipped.contains(key) || taken.contains(key)
                    || taken.contains(village + "|" + cell.x() + "," + (cell.y() - 1) + "," + cell.z())) continue;
            }
            if (!nearby.isEmpty() && nearby.containsKey(point(cell))) {
                continuing.add(cell);
            } else {
                ordinary.add(cell);
            }
        }
        if (continuing.isEmpty()) return ordinary;
        continuing.sort(Comparator.comparingInt(Missing::y).thenComparingDouble(cell -> nearby.get(point(cell))));
        continuing.addAll(ordinary);
        return continuing;
    }

    /** Resolves this dispatch's real exclusions, never retains holdings, skips or crew between calls. */
    private List<Missing> indexed(Set<String> taken, Set<String> skipped, Map<Point, Double> nearby) {
        final BitSet omitted = new BitSet();
        for (String key : skipped) mark(omitted, coordinates.at.get(key));
        for (String key : taken) {
            mark(omitted, coordinates.at.get(key));
            mark(omitted, coordinates.above.get(key));
        }
        final List<Integer> continuing = new ArrayList<>();
        for (Point location : nearby.keySet()) {
            final Integer i = coordinates.points.get(location);
            if (i != null && !omitted.get(i)) {
                continuing.add(i);
                omitted.set(i);
            }
        }
        if (omitted.isEmpty()) return bottom;
        continuing.sort(Comparator.comparingInt((Integer i) -> bottom.get(i).y())
            .thenComparingDouble(i -> nearby.get(point(bottom.get(i)))).thenComparingInt(Integer::intValue));
        final List<Missing> ordered = new ArrayList<>(bottom.size() - omitted.cardinality() + continuing.size());
        for (int i : continuing) ordered.add(bottom.get(i));
        // Copy contiguous ranges in the already ranked immutable list. No candidate key is rebuilt.
        for (int from = omitted.nextClearBit(0); from < bottom.size();) {
            final int next = omitted.nextSetBit(from);
            if (next < 0) {
                ordered.addAll(bottom.subList(from, bottom.size()));
                break;
            }
            ordered.addAll(bottom.subList(from, next));
            from = omitted.nextClearBit(next);
        }
        return ordered;
    }

    private static void mark(BitSet selected, Integer index) {
        if (index != null) selected.set(index);
    }

    private static Point point(Missing cell) {
        return new Point(cell.x(), cell.y(), cell.z());
    }

    private static Point below(Point cell) {
        return new Point(cell.x(), cell.y() - 1, cell.z());
    }
}
