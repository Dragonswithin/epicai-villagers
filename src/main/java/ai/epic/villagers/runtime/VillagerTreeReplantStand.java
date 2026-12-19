package ai.epic.villagers.runtime;

import ai.epic.core.api.navigation.ArrivalEnvelope;
import ai.epic.core.api.navigation.NavigationMode;
import ai.epic.core.api.navigation.NavigationPriority;
import ai.epic.core.api.navigation.NavigationRequest;
import ai.epic.core.api.navigation.NavigationRequestId;
import ai.epic.core.api.navigation.NavigationService;
import ai.epic.core.api.world.BlockCoordinate;
import ai.epic.villagers.core.VillagerWorldPositions;
import ai.epic.villagers.subject.VillagerOwnership;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Location;

/**
 * Moves an otherwise eligible forester off its planting footprint through Core navigation.
 * The server-thread coordinator owns this one short non-mutating route and cancels it on
 * suspension, replacement, alarm or deadline. Planting still checks the actual arrival stance.
 */
final class VillagerTreeReplantStand {
    private static final long ROUTE_TICKS = 120;
    private static final long RETRY_TICKS = 200;
    private final NavigationService navigation;
    private final Map<UUID, Route> routes = new HashMap<>();

    /** Exact admitted route, with a cooldown retained after terminal state until a safe retry. */
    private record Route(NavigationRequestId id, long deadline, long retry) {}

    VillagerTreeReplantStand(NavigationService navigation) {
        this.navigation = navigation;
    }

    boolean poll(VillagerTreeFellingIntent intent, long tick, boolean allowed) {
        var route = routes.get(intent.task());
        if (route == null) return false;
        if (route.id() == null) {
            if (tick >= route.retry()) routes.remove(intent.task());
            return false;
        }
        var result = allowed && tick < route.deadline() ? navigation.status(route.id())
            : navigation.cancel(VillagerOwnership.PLUGIN_KEY, intent.actor(), route.id());
        if (result.value().isEmpty()) {
            if (result.outcome() != ai.epic.core.api.ApiOutcome.NOT_FOUND) return true;
        } else {
            switch (result.value().orElseThrow().state()) {
                case ARRIVED, CANCELLED, FAILED -> { }
                default -> { return true; }
            }
        }
        routes.put(intent.task(), new Route(null, 0, route.retry()));
        return false;
    }

    boolean leave(VillagerTreeFellingIntent intent, VillagerResidentView view, long tick) {
        if (routes.containsKey(intent.task())) return false;
        var roots = intent.replant().positions();
        var world = view.world();
        var feet = view.position();
        var candidates = roots.stream().flatMap(root -> VillagerTreeBaseSurvey.cardinal(root).stream())
            .filter(cell -> !roots.contains(cell)).distinct()
            .filter(cell -> clear(world, cell))
            .map(cell -> new Location(world, cell.x() + .5, cell.y(), cell.z() + .5))
            .sorted(Comparator.comparingDouble(feet::distanceSquared)).toList();
        for (var target : candidates) {
            var request = new NavigationRequest(VillagerOwnership.PLUGIN_KEY, intent.actor(),
                VillagerWorldPositions.of(target), NavigationPriority.ROUTINE, NavigationMode.PHYSICAL,
                VillagerNavigationRequests.DRY_VILLAGE_ROUTE, new ArrivalEnvelope(.22, .45, true));
            var result = navigation.submit(request);
            if (result.value().isPresent()) {
                routes.put(intent.task(), new Route(result.value().orElseThrow(), tick + ROUTE_TICKS, tick + RETRY_TICKS));
                return true;
            }
        }
        routes.put(intent.task(), new Route(null, 0, tick + RETRY_TICKS));
        return false;
    }

    private static boolean clear(org.bukkit.World world, BlockCoordinate cell) {
        return cell.y() > world.getMinHeight() && cell.y() + 1 < world.getMaxHeight()
            && world.isChunkLoaded(cell.x() >> 4, cell.z() >> 4)
            && world.getBlockAt(cell.x(), cell.y(), cell.z()).getType().isAir()
            && world.getBlockAt(cell.x(), cell.y() + 1, cell.z()).getType().isAir()
            && world.getBlockAt(cell.x(), cell.y() - 1, cell.z()).getType().isSolid();
    }
}
