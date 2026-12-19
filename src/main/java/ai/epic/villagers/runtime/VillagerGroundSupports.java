package ai.epic.villagers.runtime;

import ai.epic.villagers.plan.VillagerPlanBlocks;
import ai.epic.villagers.plan.VillagerVillagePlan;
import ai.epic.villagers.runtime.VillagerGroundRepairLoads.Point;
import ai.epic.villagers.wall.VillagerWallPlan;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Names the ground cells of a village that carry something it builds or keeps, so {@link VillagerGroundOrder} ranks
 * them ahead of open ground when {@link VillagerRepairs} mends what a creeper or an Enderman emptied.
 *
 * <p>Live 2026-11-29 on the test server: Stonefield's sheep pen waited all day on cratered ground ("Farmer pen ... waits:
 * support_unavailable_or_changed") because those cells lay at y 82 and the queue went lowest first; no cell above
 * y 75 was mended that day.</p>
 *
 * <p>A cell carries something when it is:</p>
 * <ul>
 * <li>the ground under a planned or built animal pen: every column of its footprint and of the approach before its
 *     gate, one below its feet level, which is the ground {@link VillagerAnimalPenSites#support} asks to be soil
 *     before a fence is set or a pen counts as closed;</li>
 * <li>the ground under a planned wall column that is built on ({@link VillagerWallPlan.Kind#SKIPPED} is not): the
 *     cell under its lowest block, its fill below the wall included;</li>
 * <li>the ground under the lower half of a door that a tracked piece of the village's plan records.</li>
 * </ul>
 *
 * <p>It reads the three owners through the reads {@link VillagerConstruction} hands it
 * ({@link VillagerVillagePlans#plan}, {@link VillagerWallPlans#plan}, {@link VillagerAnimalPenPlans#plans}) and
 * changes nothing of theirs. A village's door cells are kept while its plan is the same object, since a plan is
 * immutable and replaced whole; pens and wall columns are read at each call. {@link #of} is called once for each
 * rank of a village's ground order, on the server thread; the answer it gives is a snapshot of that moment and holds
 * no owner's state.</p>
 */
final class VillagerGroundSupports {
    private final Function<String, Optional<VillagerVillagePlan>> plans;
    private final Function<String, Optional<VillagerWallPlan>> walls;
    private final Function<String, List<VillagerAnimalPenStore.Plan>> pens;
    /** The cells under each village's recorded doors, for the plan they were read from. */
    private final Map<String, Doors> doors = new HashMap<>();

    /** One village's door cells and the plan they were read from. */
    private record Doors(VillagerVillagePlan plan, Set<Point> cells) { }

    /**
     * @param plans a village's recorded plan, by village key
     * @param walls a village's wall plan, by village key
     * @param pens a village's planned and built animal pens, by village key
     */
    VillagerGroundSupports(
        final Function<String, Optional<VillagerVillagePlan>> plans,
        final Function<String, Optional<VillagerWallPlan>> walls,
        final Function<String, List<VillagerAnimalPenStore.Plan>> pens
    ) {
        this.plans = Objects.requireNonNull(plans, "plans");
        this.walls = Objects.requireNonNull(walls, "walls");
        this.pens = Objects.requireNonNull(pens, "pens");
    }

    /**
     * Reads which cells of a village carry something now.
     *
     * @param villageKey village cluster key
     * @return whether a cell of that village carries a pen, a wall column or a house door
     */
    Predicate<Point> of(final String villageKey) {
        final Set<Point> cells = new HashSet<>();
        for (VillagerAnimalPenStore.Plan pen : this.pens.apply(villageKey)) {
            final int y = pen.site().feetY() - 1;
            pen.site().footprint().forEach(column -> cells.add(new Point(column.x(), y, column.z())));
            pen.site().approaches(pen.wide()).forEach(column -> cells.add(new Point(column.x(), y, column.z())));
        }
        this.walls.apply(villageKey).ifPresent(wall -> {
            for (VillagerWallPlan.Column column : wall.columns()) {
                if (column.kind() != VillagerWallPlan.Kind.SKIPPED) {
                    cells.add(new Point(column.x(), column.baseY() - column.fillBelow() - 1, column.z()));
                }
            }
        });
        final Optional<VillagerVillagePlan> plan = this.plans.apply(villageKey);
        if (plan.isEmpty()) {
            this.doors.remove(villageKey);
        } else {
            final Doors known = this.doors.get(villageKey);
            final Doors current = known != null && known.plan() == plan.orElseThrow() ? known
                : new Doors(plan.orElseThrow(), underDoors(plan.orElseThrow()));
            this.doors.put(villageKey, current);
            cells.addAll(current.cells());
        }
        return cells::contains;
    }

    /** The cell under each lower door half a tracked piece records. */
    private static Set<Point> underDoors(final VillagerVillagePlan plan) {
        final Set<Point> cells = new HashSet<>();
        for (VillagerVillagePlan.Piece piece : plan.pieces()) {
            if (!piece.tracked() || piece.palette().stream().noneMatch(VillagerGroundSupports::lowerDoor)) {
                continue;
            }
            for (int index = 0; index < piece.size(); index++) {
                final String block = piece.blockAt(index);
                if (block != null && lowerDoor(block)) {
                    cells.add(new Point(piece.x(index), piece.y(index) - 1, piece.z(index)));
                }
            }
        }
        return Set.copyOf(cells);
    }

    private static boolean lowerDoor(final String blockData) {
        return VillagerPlanBlocks.key(blockData).endsWith("_door") && blockData.contains("half=lower");
    }
}
