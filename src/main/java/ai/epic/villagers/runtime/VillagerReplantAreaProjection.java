package ai.epic.villagers.runtime;

import ai.epic.core.api.world.SurveyedBuilding;
import ai.epic.villagers.plan.VillagerVillagePlan;
import ai.epic.villagers.wall.VillagerWallPlan;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Assembles the current world-wide tree protection geometry for {@link VillagerKeepClear}.
 * The server thread retains one derived area. Reuse requires a fresh observation of all owning
 * villages, building/door bounds, plot and pen boxes, completed walls and ordered immutable
 * plan identities. An unreadable source discards the observation. Native growth, land decisions,
 * protection outcomes, actor ownership and receipts remain with their original readers.
 */
final class VillagerReplantAreaProjection {
    /** One village's immutable inputs in the order supplied by the original record owners. */
    record Village(String key, List<SurveyedBuilding> buildings, List<VillagerTreeReplantPolicy.Box> plots,
                   List<VillagerTreeReplantPolicy.Box> pens, Optional<VillagerWallPlan> wall) {
        Village {
            buildings = List.copyOf(buildings);
            plots = List.copyOf(plots);
            pens = List.copyOf(pens);
        }

        static List<VillagerTreeReplantPolicy.Box> boxes(List<int[]> raw) {
            if (raw.isEmpty()) return List.of();
            return raw.stream().map(b -> new VillagerTreeReplantPolicy.Box(b[0], b[1], b[2], b[3])).toList();
        }
    }

    private final VillagerReplantPlanGeometry planGeometry = new VillagerReplantPlanGeometry();
    private List<Village> villages = List.of();
    private List<VillagerVillagePlan> plans = List.of();
    private VillagerTreeReplantPolicy.Area area;

    VillagerTreeReplantPolicy.Area current(UUID world, String key, List<Village> currentVillages,
                                           List<VillagerVillagePlan> currentPlans) {
        if (area != null && area.world().equals(world) && area.worldKey().equals(key)
                && villages.equals(currentVillages) && samePlans(currentPlans)) return area;
        var boxes = new ArrayList<VillagerTreeReplantPolicy.Box>();
        var walls = new ArrayList<VillagerWallPlan>();
        for (var village : currentVillages) {
            for (var building : village.buildings()) {
                if (!building.minimum().worldId().equals(world) || !building.maximum().worldId().equals(world))
                    throw new IllegalArgumentException("Surveyed building world differs from the replant world");
                boxes.add(new VillagerTreeReplantPolicy.Box((int)Math.floor(building.minimum().x()),
                    (int)Math.floor(building.minimum().z()), (int)Math.floor(building.maximum().x()),
                    (int)Math.floor(building.maximum().z())));
                for (var door : building.doorways()) {
                    int x = (int)Math.floor(door.door().x()), z = (int)Math.floor(door.door().z());
                    int dx = Integer.signum((int)Math.floor(door.outside().x()) - x);
                    int dz = Integer.signum((int)Math.floor(door.outside().z()) - z);
                    for (int step = 0; step <= 2; step++) {
                        int atX = x + step * dx, atZ = z + step * dz;
                        boxes.add(new VillagerTreeReplantPolicy.Box(atX, atZ, atX, atZ));
                    }
                }
            }
            boxes.addAll(village.plots());
            boxes.addAll(village.pens());
            village.wall().ifPresent(walls::add);
        }
        planGeometry.append(currentPlans, world, boxes);
        area = new VillagerTreeReplantPolicy.Area(world, key, boxes, walls, true);
        villages = List.copyOf(currentVillages);
        plans = List.copyOf(currentPlans);
        return area;
    }

    /** Plan replacements can carry different cell arrays even when the enclosing sizes match. */
    private boolean samePlans(List<VillagerVillagePlan> current) {
        if (current.size() != plans.size()) return false;
        for (int i = 0; i < current.size(); i++) if (current.get(i) != plans.get(i)) return false;
        return true;
    }

    void discard() {
        area = null;
        villages = List.of();
        plans = List.of();
    }
}
